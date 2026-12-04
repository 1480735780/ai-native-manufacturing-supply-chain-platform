# -*- coding: utf-8 -*-
"""s2_todo_ports 的单元用例：不吃真库，用假 Runner 喂行。

另外两条用例直接对真实仓库断言：
- 登记表里每个 source 的文件存在、且该行确实是那条谓词（防「代码改了、登记表没改」）；
- 真实文件里 bin_sta 的字面值没变（防有人把 N/I 对调后工具仍报 OK）。
"""
from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

import pytest

MODULE_NAME = "s2_todo_ports_under_test"
MODULE_PATH = Path(__file__).resolve().parents[1] / "s2_todo_ports.py"


def _load():
    """先登记进 sys.modules 再 exec_module：dataclass 解析注解时要按模块名回查。"""
    module = sys.modules.get(MODULE_NAME)
    if module is not None:
        return module
    spec = importlib.util.spec_from_file_location(MODULE_NAME, MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules[MODULE_NAME] = module
    spec.loader.exec_module(module)
    return module


mod = _load()


class FakeRunner:
    def __init__(self, rows):
        self._rows = rows
        self.sqls = []

    def query(self, sql, args=()):
        self.sqls.append(sql)
        return self._rows


def _rows(**overrides):
    """按 SQL_PORT_SNAPSHOT 的列序造一行；未给的列填 0。"""
    values = [0] * len(mod.SNAPSHOT_KEYS)
    for key, value in overrides.items():
        values[mod.SNAPSHOT_KEYS.index(key)] = value
    return [tuple(values)]


def test_snapshot_maps_columns_by_position():
    report = mod.collect(FakeRunner(_rows(awaiting_receipt_qty=7, ledger_alloc_rows=3)))
    assert report.values["awaiting_receipt_qty"] == 7
    assert report.values["awaiting_up_qty"] == 0
    assert report.ledger_rows == 3


def test_empty_result_degrades_to_zeros():
    report = mod.collect(FakeRunner([]))
    assert report.dashboard_outbound_qty == 0
    assert report.ledger_qty == 0
    assert not report.diverged()


def test_dashboard_outbound_sums_two_ports():
    report = mod.collect(FakeRunner(_rows(awaiting_picking_qty=4, picking_qty=6)))
    assert report.dashboard_outbound_qty == 10


def test_qty_gap_marks_diverged():
    report = mod.collect(FakeRunner(_rows(awaiting_picking_qty=10, ledger_alloc_qty=7)))
    assert report.qty_gap == 3
    assert report.diverged()


def test_same_rows_but_different_rows_count_diverges():
    # 件数相同、行数不同：说明两处取的不是同一批行，仍然要报漂移。
    report = mod.collect(FakeRunner(_rows(
        awaiting_picking_qty=5, awaiting_picking_rows=2, ledger_alloc_qty=5, ledger_alloc_rows=3)))
    assert report.qty_gap == 0
    assert report.row_gap == -1
    assert report.diverged()


def test_float_noise_within_tolerance_is_not_diverged():
    report = mod.collect(FakeRunner(_rows(ledger_alloc_qty=0.0004, awaiting_picking_rows=1,
                                          ledger_alloc_rows=1)))
    assert not report.diverged()


def test_run_issues_single_select():
    runner = FakeRunner(_rows(awaiting_picking_rows=1, ledger_alloc_rows=1))
    code, _ = mod.run(runner)
    assert code == mod.EXIT_OK
    assert len(runner.sqls) == 1
    assert "SELECT" in runner.sqls[0].upper()


def test_read_only_guard_rejects_dml():
    runner = mod.MySqlRunner("127.0.0.1", 3306, "root", "x", "zo_wms")
    with pytest.raises(ValueError):
        runner.query("UPDATE wm_om_qm_i SET bin_sta = 'Y'")


def test_rows_filtered_by_md_bin_join_are_visible_to_report():
    """账本视图按 bin_id 联接 md_bin；bin_id 空的行会被整行滤掉，这件事必须看得见。"""
    report = mod.collect(FakeRunner(_rows(
        awaiting_picking_rows=2, ledger_alloc_rows=4, ledger_joined_rows=0, ledger_joined_qty=0)))
    assert report.ledger_rows == 4
    assert report.ledger_view_rows == 0
    assert report.hidden_from_view == 4


def test_declared_sources_point_at_real_predicates():
    """无漂移的口：source 行必须含该列与谓词字母。有漂移的口：source 行必须是**相反**字母。"""
    root = mod.REPO_ROOT
    for port in mod.PORTS:
        path_text, line_text = port["source"].rsplit(":", 1)
        path = root / path_text
        assert path.is_file(), "登记表指向不存在的文件: %s" % path_text
        target = path.read_text(encoding="utf-8").splitlines()[int(line_text) - 1]
        assert port["column"] in target, "第 %s 行不含列名 %s: %s" % (line_text, port["column"], target)
        head = port["predicate"].split("=")[0].strip()
        assert head in target, "第 %s 行不含谓词列 %s: %s" % (line_text, head, target)
        letter = port["predicate"].rsplit("'", 2)[1]
        if port.get("drift"):
            opposite = "N" if letter == "I" else "I"
            assert opposite in target, (
                "漂移口 %s 的代码行应当仍是旧字母 %s，但该行是: %s" % (port["code"], opposite, target))
        else:
            assert letter in target, "第 %s 行不含状态值 %s: %s" % (line_text, letter, target)


def test_picking_semantics_follow_prd_and_java_matches_it():
    """PRD B-2 是权威：登记按 PRD，且 Java 首页两处 SQL 已与登记一致（drift 必须为空）。"""
    ports = {p["code"]: p for p in mod.PORTS}
    assert ports["PICKING"]["predicate"] == "bin_sta = 'I'"
    assert ports["AWAITING_PICKING"]["predicate"] == "bin_sta = 'N'"

    policy_path, policy_line = ports["PICKING"]["policy"].rsplit(":", 1)
    line = (mod.REPO_ROOT / policy_path).read_text(encoding="utf-8").splitlines()[int(policy_line) - 1]
    assert "拣货中" in line and "bin_sta='I'" in line, "PRD 口径行已漂移: %s" % line

    # 2026-12-04 已把 WmOmQmIServiceImpl 两处 SQL 改成与 PRD 一致；若哪天代码又漂回去，这条先红。
    assert not ports["AWAITING_PICKING"].get("drift"), "待拣货仍登记着代码漂移，说明 Java 未修"
    assert not ports["PICKING"].get("drift"), "拣货中仍登记着代码漂移，说明 Java 未修"

    def source_line(code):
        path_text, line_text = ports[code]["source"].rsplit(":", 1)
        return (mod.REPO_ROOT / path_text).read_text(encoding="utf-8").splitlines()[int(line_text) - 1]

    assert 'eq("bin_sta","N")' in source_line("AWAITING_PICKING").replace(" ", "")
    assert 'eq("bin_sta","I")' in source_line("PICKING").replace(" ", "")


def test_declared_ledger_source_points_at_row_count():
    root = mod.REPO_ROOT
    path_text, line_text = mod.LEDGER["source"].rsplit(":", 1)
    target = (root / path_text).read_text(encoding="utf-8").splitlines()[int(line_text) - 1]
    assert "COUNT(*)" in target, "账本侧登记的应是行数口径: %s" % target
    assert "bin_sta IN ('N', 'I')" in target or "bin_sta IN ('N','I')" in target


def test_cross_table_status_collision_is_documented():
    """wm_in_qm_i 的 N 是待上架；wm_om_qm_i 的 N 是待拣货、I 是拣货中（且 Java 首页写反了）。"""
    text = mod.REPO_ROOT.joinpath("harness", "tools", "s2_todo_ports.py").read_text(encoding="utf-8")
    assert "wm_in_qm_i : N=待上架" in text
    assert "PRD B-2 / §10.4 → N=有单未拣（待拣货）、I=拣货中" in text
    assert "与 PRD 相反" in text
