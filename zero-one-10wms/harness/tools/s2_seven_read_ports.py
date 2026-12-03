"""S2 读口登记一致性检查（F-124 验收支撑，只读）。

口径来源：v2.2 §1 把 v2.1 的「7 读口」刷新为「8 读口 / 9 键」。本工具把三件事钉在同一份
可执行检查里，任何一处漂移都会失败：

  1. ``S2DashboardReadPort`` 的 9 个枚举项与 ``GoodsRedisKeyConstant`` 的 9 个 ``DASHBOARD:`` 键一一对应；
  2. 其中 8 个属于上架域（``goodsPorts()`` 集合），1 个费用键不进失效集合；
  3. 待办四口的 code 必须齐备；
  4. 实施设计文档出现「8 读口」，且未加说明的「7 读口」不得复活。

退出码：0 一致 / 2 漂移 / 3 前置文件缺失。
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
READ_PORT = (REPO_ROOT / "wms-java" / "wms-common" / "src" / "main" / "java" / "com" / "zeroone"
             / "star" / "project" / "s2" / "read" / "S2DashboardReadPort.java")
REDIS_KEYS = (REPO_ROOT / "wms-java" / "wms-common" / "src" / "main" / "java" / "com" / "zeroone"
              / "star" / "project" / "constant" / "j1" / "dashboard" / "GoodsRedisKeyConstant.java")
DOC = (REPO_ROOT / "wms-agent" / "docs" / "implement"
       / "S2_入库预约与智能上架Agent_代码实施设计文档_v2.2.md")

EXIT_OK, EXIT_DRIFT, EXIT_MISSING = 0, 2, 3

PENDING_CODES = ("AWAITING_RECEIPT", "AWAITING_UP", "AWAITING_PICKING", "PICKING_IN_PROGRESS")
EXPECTED_PORTS, EXPECTED_KEYS, EXPECTED_GOODS = 9, 9, 8

ENTRY = re.compile(
    r'^\s{4}([A-Z][A-Z0-9_]*)\(\s*"[^"]*",\s*"[^"]*",\s*'
    r'GoodsRedisKeyConstant\.([A-Z][A-Z0-9_]*)',
    re.MULTILINE,
)


@dataclass
class Report:
    keys: list[str] = field(default_factory=list)
    entries: list[tuple[str, str]] = field(default_factory=list)
    problems: list[str] = field(default_factory=list)

    @property
    def passed(self) -> bool:
        return not self.problems

    @property
    def codes(self) -> list[str]:
        return [code for code, _ in self.entries]


def parse_constants(text: str) -> list[str]:
    return re.findall(r'String\s+([A-Z][A-Z0-9_]*)\s*=\s*"DASHBOARD:', text)


def parse_entries(text: str) -> list[tuple[str, str]]:
    """只扫枚举体：截到内部 ``Kind`` 声明之前，避免把 Kind 常量当成读口。"""
    body = text.split("public enum S2DashboardReadPort {", 1)[-1]
    body = body.split("public enum Kind", 1)[0]
    return ENTRY.findall(body)


def audit(read_port_text: str, redis_text: str, doc_text: str) -> Report:
    report = Report()
    report.keys = parse_constants(redis_text)
    report.entries = parse_entries(read_port_text)
    used = [key for _, key in report.entries]

    if len(report.keys) != EXPECTED_KEYS:
        report.problems.append(f"Redis 键常量应为 {EXPECTED_KEYS} 个，实际 {len(report.keys)}")
    if len(report.entries) != EXPECTED_PORTS:
        report.problems.append(f"读口枚举应为 {EXPECTED_PORTS} 个，实际 {len(report.entries)}")
    if len(report.entries) - 1 != EXPECTED_GOODS:
        report.problems.append(f"上架域读口应为 {EXPECTED_GOODS} 个，实际 {len(report.entries) - 1}")

    undefined = [k for k in used if k not in report.keys]
    if undefined:
        report.problems.append(f"枚举引用了未定义常量: {undefined}")
    unused = [k for k in report.keys if k not in used]
    if unused:
        report.problems.append(f"常量没有对应读口: {unused}")
    dupes = sorted({k for k in used if used.count(k) > 1})
    if dupes:
        report.problems.append(f"常量被多个读口复用: {dupes}")

    for code in PENDING_CODES:
        if code not in report.codes:
            report.problems.append(f"待办口缺少 {code}")

    for m in re.finditer("7 读口", doc_text):
        context = doc_text[max(0, m.start() - 240):m.start()]
        if not any(word in context for word in ("v2.1", "刷新", "原写")):
            report.problems.append("设计文档仍存在未加说明的「7 读口」")
            break
    if "8 读口" not in doc_text:
        report.problems.append("设计文档未出现「8 读口」口径")
    return report


def render(report: Report) -> str:
    lines = [
        f"Redis 键常量: {len(report.keys)} 个",
        f"读口枚举:   {len(report.entries)} 个（上架域 {max(len(report.entries) - 1, 0)}）",
        "待办四口:   " + "/".join(c for c in PENDING_CODES if c in report.codes),
    ]
    if report.passed:
        lines.append("[PASS] 读口登记与 Redis 键一致")
    else:
        lines.extend(f"[DRIFT] {p}" for p in report.problems)
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2 读口登记一致性检查")
    parser.add_argument("--read-port", default=str(READ_PORT))
    parser.add_argument("--redis-keys", default=str(REDIS_KEYS))
    parser.add_argument("--doc", default=str(DOC))
    args = parser.parse_args(argv)

    paths = [Path(args.read_port), Path(args.redis_keys), Path(args.doc)]
    missing = [str(p) for p in paths if not p.is_file()]
    if missing:
        print("[MISSING] " + "; ".join(missing))
        return EXIT_MISSING

    report = audit(*[p.read_text(encoding="utf-8") for p in paths])
    print(render(report))
    return EXIT_OK if report.passed else EXIT_DRIFT


if __name__ == "__main__":
    sys.exit(main())
