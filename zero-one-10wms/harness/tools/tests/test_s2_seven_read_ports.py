"""``s2_seven_read_ports`` 的用例（F-124）。

最后一条是真仓库断言：登记表、Redis 键常量与设计文档口径不能在下一次改动里悄悄改散。
"""

from __future__ import annotations

import importlib.util
import subprocess
import sys
from pathlib import Path

MODULE_NAME = "s2_seven_read_ports"
MODULE_PATH = Path(__file__).resolve().parents[1] / "s2_seven_read_ports.py"
REPO_ROOT = Path(__file__).resolve().parents[3]

REDIS = """\
public class GoodsRedisKeyConstant {
    public static final String GOODS_AWAITING_RECEIPT = "DASHBOARD:AWAITING_RECEIPT";
    public static final String GOODS_AWAITING_UP = "DASHBOARD:AWAITING_UP";
    public static final String GOODS_AWAITING_PICKING = "DASHBOARD:AWAITING_PICKING";
    public static final String GOODS_PICKING_IN_PROGRESS = "DASHBOARD:PICKING_IN_PROGRESS";
    public static final String TOTAL_GOODS_UP = "DASHBOARD:TOTAL_UP";
    public static final String TOTAL_GOODS_DOWN = "DASHBOARD:TOTAL_DOWN";
    public static final String GOODS_UP_IN_RECENT_DAYS = "DASHBOARD:UP_7D";
    public static final String GOODS_DOWN_IN_RECENT_DAYS = "DASHBOARD:DOWN_7D";
    public static final String ONE_DAY_TOTAL_COST = "DASHBOARD:COST";
}
"""

PORTS = """\
public enum S2DashboardReadPort {
    AWAITING_RECEIPT("AWAITING_RECEIPT", "/dashboard/query-pend-receipt",
            GoodsRedisKeyConstant.GOODS_AWAITING_RECEIPT, Kind.PENDING_TODO, false),
    AWAITING_UP("AWAITING_UP", "/dashboard/query-pend-to-up",
            GoodsRedisKeyConstant.GOODS_AWAITING_UP, Kind.PENDING_TODO, false),
    AWAITING_PICKING("AWAITING_PICKING", "/dashboard/query-pend-pick",
            GoodsRedisKeyConstant.GOODS_AWAITING_PICKING, Kind.PENDING_TODO, false),
    PICKING_IN_PROGRESS("PICKING_IN_PROGRESS", "/dashboard/query-cur-pick",
            GoodsRedisKeyConstant.GOODS_PICKING_IN_PROGRESS, Kind.PENDING_TODO, false),
    TOTAL_UP("TOTAL_UP", "/dashboard/query-goods-to-up",
            GoodsRedisKeyConstant.TOTAL_GOODS_UP, Kind.GOODS_STAT, true),
    TOTAL_DOWN("TOTAL_DOWN", "/dashboard/query-goods-to-down",
            GoodsRedisKeyConstant.TOTAL_GOODS_DOWN, Kind.GOODS_STAT, true),
    UP_IN_RECENT_DAYS("UP_IN_RECENT_DAYS", "/dashboard/query-goods-to-up-in-recent-days",
            GoodsRedisKeyConstant.GOODS_UP_IN_RECENT_DAYS, Kind.GOODS_STAT, true),
    DOWN_IN_RECENT_DAYS("DOWN_IN_RECENT_DAYS", "/dashboard/query-goods-to-down-in-recent-days",
            GoodsRedisKeyConstant.GOODS_DOWN_IN_RECENT_DAYS, Kind.GOODS_STAT, true),
    ONE_DAY_COST("ONE_DAY_COST", "/dashboard/query-one-day-total-cost-statistics",
            GoodsRedisKeyConstant.ONE_DAY_TOTAL_COST, Kind.COST_STAT, true);

    public enum Kind {
        PENDING_TODO,
        GOODS_STAT,
        COST_STAT
    }
}
"""

DOC_OK = "v2.2 起口径刷新为 8 读口 / 9 键（v2.1 原写 7 读口，已更正）。\n"


def _load():
    module = sys.modules.get(MODULE_NAME)
    if module is not None:
        return module
    spec = importlib.util.spec_from_file_location(MODULE_NAME, MODULE_PATH)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[MODULE_NAME] = module
    spec.loader.exec_module(module)
    return module


def test_consistent_fixture_passes():
    report = _load().audit(PORTS, REDIS, DOC_OK)
    assert report.passed, report.problems


def test_missing_port_is_reported():
    ports = PORTS.replace(
        '    TOTAL_DOWN("TOTAL_DOWN", "/dashboard/query-goods-to-down",\n'
        '            GoodsRedisKeyConstant.TOTAL_GOODS_DOWN, Kind.GOODS_STAT, true),\n',
        "", 1)
    report = _load().audit(ports, REDIS, DOC_OK)
    assert any("读口枚举应为 9 个" in p for p in report.problems)
    assert any("没有对应读口" in p for p in report.problems)


def test_undefined_constant_reference_is_reported():
    ports = PORTS.replace("GoodsRedisKeyConstant.TOTAL_GOODS_DOWN",
                          "GoodsRedisKeyConstant.TOTAL_GOODS_DOWN_X", 1)
    report = _load().audit(ports, REDIS, DOC_OK)
    assert any("未定义常量" in p for p in report.problems)


def test_unused_constant_is_reported():
    redis = REDIS.replace('    public static final String ONE_DAY_TOTAL_COST = "DASHBOARD:COST";',
                          '    public static final String ONE_DAY_TOTAL_COST = "DASHBOARD:COST";\n'
                          '    public static final String ORPHAN = "DASHBOARD:ORPHAN";')
    report = _load().audit(PORTS, redis, DOC_OK)
    assert any("没有对应读口" in p for p in report.problems)


def test_duplicate_constant_is_reported():
    ports = PORTS.replace("GoodsRedisKeyConstant.TOTAL_GOODS_DOWN",
                          "GoodsRedisKeyConstant.TOTAL_GOODS_UP", 1)
    report = _load().audit(ports, REDIS, DOC_OK)
    assert any("复用" in p for p in report.problems)


def test_stale_seven_port_mention_is_reported():
    report = _load().audit(PORTS, REDIS, "本方案覆盖 7 读口。\n")
    assert any("未加说明的「7 读口」" in p for p in report.problems)


def test_missing_pending_code_is_reported():
    ports = PORTS.replace('PICKING_IN_PROGRESS("PICKING_IN_PROGRESS"', 'PICKING("PICKING"', 1)
    report = _load().audit(ports, REDIS, DOC_OK)
    assert any("待办口缺少 PICKING_IN_PROGRESS" in p for p in report.problems)


def test_missing_file_returns_exit_3(tmp_path):
    m = _load()
    code = m.main(["--read-port", str(tmp_path / "a.java"),
                   "--redis-keys", str(tmp_path / "b.java"),
                   "--doc", str(tmp_path / "c.md")])
    assert code == m.EXIT_MISSING


def test_real_repository_is_consistent():
    m = _load()
    code = m.main([])
    if code != m.EXIT_OK:
        out = subprocess.run([sys.executable, str(MODULE_PATH)], cwd=str(REPO_ROOT),
                             capture_output=True, text=True, encoding="utf-8")
        raise AssertionError(out.stdout + out.stderr)
