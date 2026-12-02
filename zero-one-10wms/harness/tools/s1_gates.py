#!/usr/bin/env python
"""S1 证据门禁的总入口：把三条各自独立的门禁收成一个结论。

为什么要再包一层
----------------
``channel_mapping_gate`` / ``s1_config_parity`` / ``shadow_coverage`` 各自能跑，
但它们回答的是不同的问题，退出码也不在同一个坐标系里。想让人在一条命令里拿到
「现在能不能往下走」，就必须有一个地方规定：

* 哪些是**必须通过**的（配置契约错了，代码和线上就会脱节，必须挡住）；
* 哪些是**只报告**的（渠道映射依赖 DBA 建表、影子窗口依赖等七天自然时间，
  它们当前注定是 BLOCKED / INCOMPLETE，卡在提交门禁里只会逼人绕过门禁）。

判定规则
--------
1. 必过门禁非零 ⇒ 退出 1（这是真失败）。
2. 只报告门禁非零 ⇒ 退出 0，但逐条打印 [WARN]；加 ``--strict`` 时升级为退出 1
   （发版前的总验收应该用 ``--strict``）。
3. 门禁脚本自己崩了（非预期退出码或输出不是 JSON）⇒ 一律按失败处理，
   不管是必过还是只报告——「跑不起来」和「跑起来不达标」不是一回事，
   但都不能算通过。

用法::

    python harness/tools/s1_gates.py                # 全部门禁，只报告项不阻断
    python harness/tools/s1_gates.py --only config  # 只跑配置一致性（无需数据库）
    python harness/tools/s1_gates.py --strict       # 发版前总验收
    python harness/tools/s1_gates.py --json
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Iterable, Mapping, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS_DIR = REPO_ROOT / "harness" / "tools"

EXIT_OK = 0
EXIT_REQUIRED_FAILED = 1
EXIT_STRICT_FAILED = 1

# 门禁脚本崩掉的判定：不在各脚本自己定义的退出码集合里就算崩。
STATUS_PASS = "PASS"
STATUS_WARN = "WARN"
STATUS_FAIL = "FAIL"
STATUS_CRASH = "CRASH"
STATUS_SKIP = "SKIP"


@dataclass(frozen=True)
class Gate:
    """一条门禁的元数据。

    ``known_exits`` 是这个脚本「有意为之」的退出码集合，用来区分
    「跑出了结论」和「自己崩了」。
    """

    gate_id: str
    script: str
    title: str
    required: bool
    needs_db: bool
    known_exits: frozenset[int]
    summary_key: str


GATES: tuple[Gate, ...] = (
    Gate(
        gate_id="config",
        script="s1_config_parity.py",
        title="S1 配置绑定与 nacos-config/system.yaml 一致性",
        required=True,
        needs_db=False,
        known_exits=frozenset({0, 1, 2, 3}),
        summary_key="exit_code",
    ),
    Gate(
        gate_id="channel",
        script="channel_mapping_gate.py",
        title="渠道映射初版导入门禁（需要 MySQL）",
        required=False,
        needs_db=True,
        known_exits=frozenset({0, 1, 2}),
        summary_key="exit_code",
    ),
    Gate(
        gate_id="shadow",
        script="shadow_coverage.py",
        title="影子观察窗口覆盖（连续 7 天 + 抽样充分性）",
        required=False,
        needs_db=False,
        known_exits=frozenset({0, 1, 2, 3}),
        summary_key="exitCode",
    ),
)


@dataclass
class GateResult:
    gate: Gate
    status: str
    exit_code: int
    detail: str
    payload: Mapping[str, object] = field(default_factory=dict)

    @property
    def blocks(self) -> bool:
        """这条门禁的失败是否让总判定失败（不考虑 --strict）。"""
        return self.gate.required and self.status != STATUS_PASS

    def line(self) -> str:
        return f"[{self.status}] {self.gate.gate_id} — {self.gate.title}：{self.detail}（exit={self.exit_code}）"


def _summarize_config(payload: Mapping[str, object]) -> str:
    missing = payload.get("missing") or []
    extra = payload.get("extra") or []
    others = payload.get("others") or []
    return f"缺绑定 {len(missing)} 项、多余键 {len(extra)} 项、其它问题 {len(others)} 项"


def _summarize_channel(payload: Mapping[str, object]) -> str:
    checks = payload.get("checks") or []
    counts: dict[str, int] = {}
    for check in checks:
        if isinstance(check, Mapping):
            # 渠道门禁的输出用的是 ``level``（PASS/FAIL/BLOCKED），不是 ``status``
            level = str(check.get("level") or check.get("status") or "?")
        else:
            level = "?"
        counts[level] = counts.get(level, 0) + 1
    parts = [f"{name} {counts[name]}" for name in sorted(counts)]
    verdict = payload.get("verdict", "?")
    reason = str(payload.get("reason") or "").strip()
    if not parts and reason:
        # 前置条件不满足时没有 checks，只有一行原因，照原样说出原因比打印 "(空)" 有用
        return f"{verdict}（{reason}）"
    # 只报计数等于让人再去跑一遍工具：BLOCKED / FAIL 时把第一条非 PASS 的
    # 「哪项、为什么」直接带出来（例如「table.s1_channel_mapping：不存在，先执行迁移」）。
    if str(verdict) in {"BLOCKED", "FAIL"}:
        for check in checks:
            if not isinstance(check, Mapping):
                continue
            level = str(check.get("level") or check.get("status") or "")
            message = str(check.get("message") or check.get("detail") or "").strip()
            if level and level != "PASS" and message:
                check_id = str(check.get("id") or "")
                return f"{verdict}（{check_id}：{message}）" if check_id else f"{verdict}（{message}）"
    return f"{verdict}" + ("（" + "、".join(parts) + "）" if parts else "")


def _summarize_shadow(payload: Mapping[str, object]) -> str:
    observed = payload.get("observedDates") or []
    missing = payload.get("missingDates") or []
    required = payload.get("requiredDays", "?")
    age = payload.get("latestAgeDays", "?")
    verdict = payload.get("verdict", "?")
    return f"{verdict}；已观察 {len(observed)}/{required} 天，缺 {len(missing)} 天，最新一天距今 {age} 天"


SUMMARIZERS: dict[str, Callable[[Mapping[str, object]], str]] = {
    "config": _summarize_config,
    "channel": _summarize_channel,
    "shadow": _summarize_shadow,
}


def parse_output(stdout: str) -> Mapping[str, object] | None:
    """从脚本输出里取出 JSON 对象。

    门禁脚本的 ``--json`` 输出是 ``indent=2`` 的**多行**对象，按「逐行取最后一个
    ``{`` 开头的行」解析必然失败（第一版就是这么挂的）；真出意外时还可能夹着别的东西
    （比如 Windows 上的编码警告），所以先整体解析，再退回「从第一个 ``{`` 开始
    ``raw_decode``」。
    """
    text = (stdout or "").strip()
    if not text:
        return None

    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        data = None
    if isinstance(data, Mapping):
        return data

    decoder = json.JSONDecoder()
    index = text.find("{")
    while index >= 0:
        try:
            candidate, _ = decoder.raw_decode(text[index:])
        except json.JSONDecodeError:
            index = text.find("{", index + 1)
            continue
        if isinstance(candidate, Mapping):
            return candidate
        index = text.find("{", index + 1)
    return None


def child_env(base: Mapping[str, str] | None = None) -> dict[str, str]:
    """跑门禁脚本时用的环境变量。

    门禁脚本会打印中文；Windows 控制台默认代码页是 GBK，子进程若按 GBK 编码，
    父进程按 UTF-8 解码就会得到一片 ``\ufffd``，再打印回去还会抛
    ``UnicodeEncodeError: 'gbk' codec can't encode character '\ufffd'``
    （第一版就是这么崩的）。所以显式把子进程的 stdout 钉成 UTF-8。
    """
    env = dict(os.environ if base is None else base)
    env["PYTHONIOENCODING"] = "utf-8"
    return env


def run_gate(
    gate: Gate,
    *,
    python_exe: Sequence[str],
    tools_dir: Path = TOOLS_DIR,
    runner: Callable[[Sequence[str]], tuple[int, str, str]] | None = None,
) -> GateResult:
    """跑一条门禁并归一成 GateResult。

    ``runner`` 只给测试用：真实调用是 ``subprocess.run``。
    """
    script = tools_dir / gate.script
    if not script.is_file():
        return GateResult(gate, STATUS_CRASH, -1, f"脚本不存在：{script}", {})

    command = [*python_exe, str(script), "--json"]

    def _default_runner(cmd: Sequence[str]) -> tuple[int, str, str]:
        completed = subprocess.run(
            list(cmd),
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=child_env(),
        )
        return completed.returncode, completed.stdout or "", completed.stderr or ""

    execute = runner or _default_runner
    try:
        code, stdout, stderr = execute(command)
    except OSError as exc:  # 解释器都起不来
        return GateResult(gate, STATUS_CRASH, -1, f"无法执行：{exc}", {})

    payload = parse_output(stdout)

    if code not in gate.known_exits:
        tail = (stderr or stdout).strip().splitlines()
        reason = tail[-1] if tail else "无输出"
        return GateResult(gate, STATUS_CRASH, code, f"门禁自身崩溃：{reason}", payload or {})

    if payload is None:
        return GateResult(gate, STATUS_CRASH, code, "退出码正常但没有可解析的 JSON", {})

    summarize = SUMMARIZERS.get(gate.gate_id)
    detail = summarize(payload) if summarize else f"exit={code}"
    status = STATUS_PASS if code == 0 else (STATUS_FAIL if gate.required else STATUS_WARN)
    return GateResult(gate, status, code, detail, payload)


def select_gates(only: str | None) -> list[Gate]:
    if not only:
        return list(GATES)
    wanted = [item.strip() for item in only.split(",") if item.strip()]
    by_id = {gate.gate_id: gate for gate in GATES}
    unknown = [item for item in wanted if item not in by_id]
    if unknown:
        raise SystemExit(f"未知门禁：{', '.join(unknown)}（可选：{', '.join(by_id)}）")
    return [by_id[item] for item in wanted]


def exit_code(results: Iterable[GateResult], *, strict: bool) -> int:
    results = list(results)
    if any(result.blocks or result.status == STATUS_CRASH for result in results):
        return EXIT_REQUIRED_FAILED
    if strict and any(result.status != STATUS_PASS for result in results):
        return EXIT_STRICT_FAILED
    return EXIT_OK


def verdict(results: Sequence[GateResult], *, strict: bool) -> str:
    if exit_code(results, strict=strict) != EXIT_OK:
        return "FAIL"
    if any(result.status != STATUS_PASS for result in results):
        return "PASS_WITH_WARNINGS"
    return "PASS"


def main(argv: Sequence[str] | None = None) -> int:
    # 自己也要能安全打印中文：Git Bash / GBK 控制台下 sys.stdout 可能不是 UTF-8，
    # 一旦把子进程的乱码或其替换字符打印回去就会抛 UnicodeEncodeError。
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(
        description="S1 证据门禁总入口：必过项失败即失败，只报告项默认只告警",
    )
    parser.add_argument("--only", help="只跑指定门禁，逗号分隔：config,channel,shadow")
    parser.add_argument("--strict", action="store_true", help="只报告项非通过也判失败（发版前总验收）")
    parser.add_argument("--json", action="store_true", help="以 JSON 输出")
    parser.add_argument("--python", default=sys.executable, help="跑门禁脚本用的解释器")
    args = parser.parse_args(argv)

    try:
        gates = select_gates(args.only)
    except SystemExit as exc:
        print(exc, file=sys.stderr)
        return 2

    results = [run_gate(gate, python_exe=(args.python,)) for gate in gates]
    code = exit_code(results, strict=args.strict)
    overall = verdict(results, strict=args.strict)

    if args.json:
        print(
            json.dumps(
                {
                    "verdict": overall,
                    "exit_code": code,
                    "strict": args.strict,
                    "gates": [
                        {
                            "gate": item.gate.gate_id,
                            "title": item.gate.title,
                            "status": item.status,
                            "exit_code": item.exit_code,
                            "required": item.gate.required,
                            "detail": item.detail,
                        }
                        for item in results
                    ],
                },
                ensure_ascii=False,
            )
        )
    else:
        print("S1 证据门禁\n")
        for item in results:
            print(item.line())
        advisory = [
            item
            for item in results
            if not item.gate.required and item.status != STATUS_PASS
        ]
        if advisory and not args.strict:
            print(
                "\n以上 [WARN] 项当前注定不达标（渠道映射缺表、影子窗口缺天或抽样不足），"
                "只报告不阻断；发版前请用 --strict 复核。"
            )
        print(f"\n结论: {overall}（exit={code}）")

    return code


if __name__ == "__main__":
    sys.exit(main())
