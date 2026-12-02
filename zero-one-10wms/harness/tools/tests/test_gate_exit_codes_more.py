"""进程级验证（续）：写端点护栏、聚合门禁、渠道门禁的退出码同样要能红。

`test_gate_exit_codes.py` 覆盖了 config parity / advice coverage / shadow coverage 三条；
这里补余下的三条。共同点：函数级用例证明"判定正确"，本文件证明"命令行跑完真的非零退出"。

Windows 控制台默认 GBK：子进程必须显式 `PYTHONIOENCODING=utf-8`，否则中文输出在捕获时
变成乱码，断言 `[缺注解]` 这类字符串会失败——而退出码其实是对的。
"""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
WRITE_GUARD = TOOLS / "s1_write_guard.py"
S1_GATES = TOOLS / "s1_gates.py"
CHANNEL_GATE = TOOLS / "channel_mapping_gate.py"


def _run(*args: str, cwd: Path | None = None, timeout: int = 180) -> subprocess.CompletedProcess[str]:
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    return subprocess.run(
        [sys.executable, *args],
        cwd=str(cwd) if cwd else None,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=env,
        timeout=timeout,
    )


def _write(path: Path, text: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="")
    return path


# ---------------------------------------------------------------- write guard

GUARDED_CONTROLLER = (
    "package com.demo.s1;\n\n"
    "@RestController\n@RequestMapping(\"/demo/s1\")\n"
    "public class DemoS1Controller {\n"
    "    @S1HardAuthorize(roles = {\"s1_sup\"})\n"
    "    @PostMapping(\"/do\")\n"
    "    public String doIt() { return \"ok\"; }\n"
    "}\n"
)

UNGUARDED_CONTROLLER = (
    "package com.demo.s1;\n\n"
    "@RestController\n@RequestMapping(\"/demo/s1\")\n"
    "public class DemoS1Controller {\n"
    "    @PostMapping(\"/do\")\n"
    "    public String doIt() { return \"ok\"; }\n"
    "}\n"
)


def _module_tree(tmp_path: Path, body: str, *, application_scan: str | None) -> Path:
    root = tmp_path / "wms-java"
    _write(root / "m1/src/main/java/com/demo/s1/DemoS1Controller.java", body)
    if application_scan is not None:
        _write(
            root / "m1/src/main/java/com/demo/DemoApplication.java",
            "package com.demo;\n\n"
            "@SpringBootApplication\n"
            "@ComponentScan(basePackages = {%s})\n"
            "public class DemoApplication {\n"
            "}\n" % application_scan,
        )
    return root


def test_write_guard_flags_an_endpoint_without_the_guard_annotation(tmp_path: Path) -> None:
    root = _module_tree(tmp_path, UNGUARDED_CONTROLLER, application_scan=None)

    result = _run(str(WRITE_GUARD), "--root", str(root))

    assert result.returncode == 1, result.stdout + result.stderr
    assert "[缺注解]" in result.stdout


def test_write_guard_passes_a_guarded_endpoint(tmp_path: Path) -> None:
    root = _module_tree(tmp_path, GUARDED_CONTROLLER, application_scan=None)

    result = _run(str(WRITE_GUARD), "--root", str(root))

    assert result.returncode == 0, result.stdout + result.stderr
    assert "结论: OK" in result.stdout


def test_write_guard_flags_a_module_that_never_scans_the_aspect_package(tmp_path: Path) -> None:
    # 端点有注解，但切面没进容器 —— 注解等于注释，必须一起红。
    root = _module_tree(tmp_path, GUARDED_CONTROLLER, application_scan='"com.demo"')

    result = _run(str(WRITE_GUARD), "--root", str(root))

    assert result.returncode == 1, result.stdout + result.stderr
    assert "[切面未装配]" in result.stdout


def test_write_guard_accepts_a_module_that_scans_the_aspect_package(tmp_path: Path) -> None:
    root = _module_tree(
        tmp_path, GUARDED_CONTROLLER, application_scan='"com.demo", "com.zeroone.star.project.s1"'
    )

    result = _run(str(WRITE_GUARD), "--root", str(root))

    assert result.returncode == 0, result.stdout + result.stderr
    assert "切面装配依据" in result.stdout


def test_write_guard_separates_no_root_from_no_endpoints(tmp_path: Path) -> None:
    missing = _run(str(WRITE_GUARD), "--root", str(tmp_path / "nope"))
    empty_root = tmp_path / "empty"
    empty_root.mkdir()
    empty = _run(str(WRITE_GUARD), "--root", str(empty_root))

    assert missing.returncode == 3, missing.stdout + missing.stderr
    assert empty.returncode == 2, empty.stdout + empty.stderr


# ---------------------------------------------------------------- s1_gates


def test_s1_gates_rejects_an_unknown_gate_id() -> None:
    result = _run(str(S1_GATES), "--only", "does-not-exist")

    # argparse 之后显式 SystemExit(字符串) → 退出码 1，并且要说明可选值。
    assert result.returncode != 0, result.stdout + result.stderr
    assert "未知门禁" in (result.stdout + result.stderr)


def test_s1_gates_runs_the_config_gate_alone() -> None:
    result = _run(str(S1_GATES), "--only", "config", "--json")

    assert result.returncode == 0, result.stdout + result.stderr
    assert "config" in result.stdout


# ---------------------------------------------------------------- channel gate


def test_channel_gate_does_not_pass_when_the_database_is_unreachable() -> None:
    # 连不上库时必须非零退出：把"查不到"当成"没违规"是这类门禁最典型的假绿。
    # pymysql 把连接失败打成 traceback（走 stderr），所以断言合并后的输出。
    result = _run(
        str(CHANNEL_GATE),
        "--host",
        "127.0.0.1",
        "--port",
        "1",
        "--user",
        "no_such_user",
        "--password",
        "no_such_password",
        timeout=240,
    )

    combined = (result.stdout + result.stderr).upper()
    assert result.returncode != 0, result.stdout + result.stderr
    assert "BLOCKED" in combined or "FAIL" in combined or "CAN'T CONNECT" in combined
