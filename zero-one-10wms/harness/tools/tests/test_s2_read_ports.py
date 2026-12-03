"""`s2_read_ports.py` 的用例。

重点不是覆盖函数，而是锁住两类会真正伤害失效集合的漂移：
代码引用了没登记的键（漏失效），登记表写了不存在的键（登记表撒谎）。
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

MODULE_PATH = Path(__file__).resolve().parents[1] / "s2_read_ports.py"
MODULE_NAME = "s2_read_ports_under_test"

if MODULE_NAME in sys.modules:
    module = sys.modules[MODULE_NAME]
else:
    spec = importlib.util.spec_from_file_location(MODULE_NAME, MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    # dataclass 解析 from __future__ import annotations 时需要先登记进 sys.modules
    sys.modules[MODULE_NAME] = module
    spec.loader.exec_module(module)

CONSTANT_SOURCE = """
public interface GoodsRedisKeyConstant {
    String GOODS_AWAITING_UP = "DASHBOARD:GOODS_AWAITING_UP";
    String TOTAL_GOODS_UP = "DASHBOARD:TOTAL_GOODS_UP";
}
"""

PORT_SOURCE = """
public enum S2DashboardReadPort {
    AWAITING_UP("/dashboard/query-pend-to-up", GoodsRedisKeyConstant.GOODS_AWAITING_UP),
    TOTAL_UP("/dashboard/query-goods-to-up", GoodsRedisKeyConstant.TOTAL_GOODS_UP);
}
"""


def _write(path: Path, text: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


def test_parse_constants_extracts_literals(tmp_path: Path) -> None:
    constants = module.parse_constants(_write(tmp_path / "GoodsRedisKeyConstant.java", CONSTANT_SOURCE))

    assert constants == {
        "GOODS_AWAITING_UP": "DASHBOARD:GOODS_AWAITING_UP",
        "TOTAL_GOODS_UP": "DASHBOARD:TOTAL_GOODS_UP",
    }


def test_parse_declared_dedupes_and_keeps_order(tmp_path: Path) -> None:
    declared = module.parse_declared(_write(tmp_path / "S2DashboardReadPort.java", PORT_SOURCE))

    assert declared == ["GOODS_AWAITING_UP", "TOTAL_GOODS_UP"]


def test_scan_references_reports_path_and_line(tmp_path: Path) -> None:
    root = tmp_path / "wms-java/wms-j1-dashboard/src/main/java"
    _write(
        root / "demo/Service.java",
        "class Service {\n"
        "    void a() { cache.delete(GoodsRedisKeyConstant.TOTAL_GOODS_UP); }\n"
        "}\n",
    )

    references = module.scan_references([root])

    assert list(references) == ["TOTAL_GOODS_UP"]
    assert references["TOTAL_GOODS_UP"][0].endswith("demo/Service.java:2")


def test_audit_flags_reference_missing_from_registry() -> None:
    constants = {"GOODS_AWAITING_UP": "DASHBOARD:GOODS_AWAITING_UP", "TOTAL_GOODS_UP": "DASHBOARD:TOTAL_GOODS_UP"}
    declared = ["GOODS_AWAITING_UP"]
    references = {"GOODS_AWAITING_UP": ["a.java:1"], "TOTAL_GOODS_UP": ["b.java:2"]}

    drift = module.audit(constants, declared, references)

    assert drift.undeclared == ["TOTAL_GOODS_UP"]
    assert not drift.passed


def test_audit_flags_registry_entry_missing_from_constants() -> None:
    constants = {"GOODS_AWAITING_UP": "DASHBOARD:GOODS_AWAITING_UP"}
    declared = ["GOODS_AWAITING_UP", "GHOST_KEY"]
    references = {"GOODS_AWAITING_UP": ["a.java:1"]}

    drift = module.audit(constants, declared, references)

    assert drift.unknown_constant == ["GHOST_KEY"]
    assert not drift.passed


def test_audit_marks_registered_but_unreferenced_as_warning_only() -> None:
    constants = {
        "GOODS_AWAITING_UP": "DASHBOARD:GOODS_AWAITING_UP",
        "ONE_DAY_TOTAL_COST": "DASHBOARD:ONE_DAY_TOTAL_COST",
    }
    declared = ["GOODS_AWAITING_UP", "ONE_DAY_TOTAL_COST"]
    references = {"GOODS_AWAITING_UP": ["a.java:1"]}

    drift = module.audit(constants, declared, references)

    assert drift.unreferenced == ["ONE_DAY_TOTAL_COST"]
    assert drift.passed, "无人引用只是过时告警，不应让审计失败"


def test_render_has_conclusion_line() -> None:
    text = module.render({}, [], {}, module.Drift())

    assert "[5] 结论" in text
    assert "PASS" in text


def test_real_repository_registry_matches_code() -> None:
    """真实仓库必须通过：新增读口却忘了登记时，这条用例会先红。"""

    exit_code = module.main([])

    assert exit_code == 0
