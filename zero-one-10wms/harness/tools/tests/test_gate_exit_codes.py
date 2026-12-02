"""进程级验证：三条门禁在坏输入下真的会红，而不是只在函数级单测里正确。

函数级单测（`test_s1_config_parity.py` 等）直接调用 `evaluate()`，绕过了三件东西：
命令行参数拼装、stdout 输出、以及**退出码**。门禁真正被 `init.sh` 使用的是退出码，
所以这里用子进程把工具当黑盒跑一遍。
"""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
CONFIG_PARITY = TOOLS / "s1_config_parity.py"
ADVICE_COVERAGE = TOOLS / "s1_advice_coverage.py"
SHADOW_COVERAGE = TOOLS / "shadow_coverage.py"


def _run(*args: str, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, *args],
        cwd=str(cwd) if cwd else None,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=120,
    )


def _write(path: Path, text: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="")
    return path


# ---------------------------------------------------------------- config parity


def _parity_tree(tmp_path: Path, yaml_text: str) -> tuple[Path, Path]:
    java_root = tmp_path / "wms-java"
    _write(
        java_root / "src/main/java/demo/DemoProps.java",
        'package demo;\n\n'
        '@ConfigurationProperties(prefix = "s1.demo")\n'
        "public class DemoProps {\n"
        '    private String fooBar = "";\n'
        "}\n",
    )
    yaml = _write(tmp_path / "system.yaml", yaml_text)
    return java_root, yaml


def test_config_parity_exits_nonzero_when_a_binding_is_missing(tmp_path: Path) -> None:
    java_root, yaml = _parity_tree(tmp_path, "s1:\n  other:\n    x: 1\n")

    result = _run(str(CONFIG_PARITY), "--java-root", str(java_root), "--yaml", str(yaml))

    assert result.returncode == 1, result.stdout + result.stderr
    assert "MISSING" in result.stdout
    assert "s1.demo.foo-bar" in result.stdout


def test_config_parity_exits_zero_when_the_yaml_covers_the_binding(tmp_path: Path) -> None:
    java_root, yaml = _parity_tree(tmp_path, "s1:\n  demo:\n    foo-bar: \"\"\n")

    result = _run(str(CONFIG_PARITY), "--java-root", str(java_root), "--yaml", str(yaml))

    assert result.returncode == 0, result.stdout + result.stderr


def test_config_parity_rejects_non_ascii_yaml(tmp_path: Path) -> None:
    # Nacos 客户端在 Windows 会按 GBK 解码，非 ASCII 会让整个配置源静默变空。
    java_root, yaml = _parity_tree(
        tmp_path, "s1:\n  demo:\n    foo-bar: \"\"\n# 中文注释\n"
    )

    result = _run(str(CONFIG_PARITY), "--java-root", str(java_root), "--yaml", str(yaml))

    assert result.returncode == 3, result.stdout + result.stderr
    assert "ASCII" in result.stdout.upper()


# --------------------------------------------------------------- advice coverage


def _advice_tree(tmp_path: Path, with_advice: bool) -> Path:
    java_root = tmp_path / "wms-java"
    _write(
        java_root / "src/main/java/demo/s1/DemoS1Controller.java",
        "package demo.s1;\n\n"
        '@RestController\n@RequestMapping("/demo/s1/ping")\n'
        "public class DemoS1Controller {\n"
        '    @GetMapping("/x")\n'
        "    public String x() { return \"ok\"; }\n"
        "}\n",
    )
    if with_advice:
        _write(
            java_root / "src/main/java/demo/s1/DemoS1Advice.java",
            "package demo.s1;\n\n"
            "@RestControllerAdvice(assignableTypes = {DemoS1Controller.class})\n"
            "public class DemoS1Advice {\n"
            "    @ExceptionHandler(IllegalArgumentException.class)\n"
            "    public Object bad(Exception e) { return null; }\n"
            "}\n",
        )
    return java_root


def test_advice_coverage_is_strict_only_when_asked(tmp_path: Path) -> None:
    java_root = _advice_tree(tmp_path, with_advice=False)

    strict = _run(str(ADVICE_COVERAGE), "--java-root", str(java_root), "--strict")
    loose = _run(str(ADVICE_COVERAGE), "--java-root", str(java_root))

    assert strict.returncode == 1, strict.stdout + strict.stderr
    assert "MISSING" in strict.stdout
    # 默认模式只报告不判死，否则存量缺口会让门禁永远红。
    assert loose.returncode == 0, loose.stdout + loose.stderr


def test_advice_coverage_passes_when_the_controller_has_an_advice(tmp_path: Path) -> None:
    java_root = _advice_tree(tmp_path, with_advice=True)

    result = _run(str(ADVICE_COVERAGE), "--java-root", str(java_root), "--strict")

    assert result.returncode == 0, result.stdout + result.stderr


def test_advice_coverage_reports_missing_java_root(tmp_path: Path) -> None:
    result = _run(str(ADVICE_COVERAGE), "--java-root", str(tmp_path / "nope"))

    assert result.returncode == 2, result.stdout + result.stderr


# --------------------------------------------------------------- shadow coverage


def _shadow_tree(tmp_path: Path, days: list[str], *, usable: bool = True) -> Path:
    root = tmp_path / "shadow-observations"
    entries = []
    for day in days:
        path = _write(root / f"{day}.json", json.dumps({"date": day}, ensure_ascii=False))
        entries.append(
            {
                "date": day,
                "file": path.name,
                "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "usable": usable,
                "degraded": False,
                "shadow_status": "OK",
            }
        )
    return _write(
        root / "index.json",
        json.dumps({"observations": entries}, ensure_ascii=False, indent=2),
    )


def test_shadow_coverage_exits_nonzero_when_days_are_missing(tmp_path: Path) -> None:
    # 只攒到 2 天时，退出码必须是「缺天」（1），不能是 0。
    index = _shadow_tree(tmp_path, ["2026-11-30", "2026-12-01"])

    result = _run(str(SHADOW_COVERAGE), "--index", str(index), "--today", "2026-12-01")

    assert result.returncode == 1, result.stdout + result.stderr
    assert "INCOMPLETE" in result.stdout


def test_shadow_coverage_counts_unusable_days_as_missing(tmp_path: Path) -> None:
    # 不可用的天不算证据：7 天文件都在但都标了 usable=false 时，结论是「缺天」（1），
    # 不能因为文件齐全就当成攒够了窗口。
    days = [f"2026-12-0{i}" for i in range(1, 8)]
    index = _shadow_tree(tmp_path, days, usable=False)

    result = _run(str(SHADOW_COVERAGE), "--index", str(index), "--today", "2026-12-07")

    assert result.returncode == 1, result.stdout + result.stderr
    assert "INCOMPLETE" in result.stdout


def test_shadow_coverage_exits_nonzero_when_index_is_absent(tmp_path: Path) -> None:
    result = _run(str(SHADOW_COVERAGE), "--index", str(tmp_path / "missing.json"))

    assert result.returncode == 1, result.stdout + result.stderr
