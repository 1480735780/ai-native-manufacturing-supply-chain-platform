"""s2_pending_balance 的离线用例（不连库）。"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

MODULE_NAME = "s2_pending_balance"
MODULE_PATH = Path(__file__).resolve().parents[1] / "s2_pending_balance.py"


def _load():
    spec = importlib.util.spec_from_file_location(MODULE_NAME, MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules[MODULE_NAME] = module
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


balance = _load()


class FakeRunner:
    def __init__(self, row):
        self.row = row
        self.sql: list[str] = []

    def query(self, sql, args=None):
        self.sql.append(sql)
        return [self.row] if self.row is not None else []


def test_build_report_maps_columns():
    report = balance.build_report((10.5, 12.0, 9.0, 7, 1, 2))
    assert report.a_home == 10.5
    assert report.b_list == 12.0
    assert report.c_ledger == 9.0
    assert report.total_rows == 7
    assert report.null_sta_rows == 1
    assert report.in_progress_rows == 2


def test_build_report_handles_empty_result():
    report = balance.build_report(None)
    assert report.total_rows == 0
    assert not report.diverged


def test_equal_values_are_not_diverged():
    report = balance.build_report((5, 5, 5, 3, 0, 0))
    assert not report.diverged
    assert "[OK]" in balance.render(report)


def test_null_bin_sta_causes_divergence():
    # bin_sta 为空的行进 B 不进 A：这是历史上最常出现的一种漂移
    report = balance.build_report((5, 8, 5, 4, 1, 0))
    assert report.diverged
    text = balance.render(report)
    assert "[DIVERGED]" in text
    assert "A-B=-3.00" in text


def test_in_progress_rows_cause_divergence():
    report = balance.build_report((5, 5, 7, 6, 0, 1))
    assert report.diverged
    assert "A-C=-2.00" in balance.render(report)


def test_tiny_float_noise_is_tolerated():
    report = balance.build_report((5.0001, 5.0, 5.0, 1, 0, 0))
    assert not report.diverged


def test_run_executes_single_readonly_query():
    runner = FakeRunner((0, 0, 0, 0, 0, 0))
    report = balance.run(runner)
    assert report.total_rows == 0
    assert len(runner.sql) == 1
    assert runner.sql[0].lstrip().upper().startswith("SELECT")


def test_readonly_guard_rejects_dml():
    runner = balance.MySqlRunner()
    try:
        runner.query("UPDATE wm_in_qm_i SET bin_sta='Y'")
    except ValueError as exc:
        assert "只读访问器拒绝非 SELECT" in str(exc)
    else:  # pragma: no cover - 守卫失效时必须显式失败
        raise AssertionError("只读守卫没有拦住 UPDATE")


def test_definitions_keep_file_line_origins():
    origins = [item[3] for item in balance.DEFINITIONS]
    assert origins == [
        "WmInQmIServiceImpl.java:41",
        "ToShelvesServiceImpl.java:92",
        "S1ReconcileMapper.java:75",
    ]
