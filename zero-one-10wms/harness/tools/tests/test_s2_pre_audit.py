"""harness/tools/s2_pre_audit.py 的单元测试（假库，不连真 MySQL）。"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

import pytest

MODULE_NAME = "s2_pre_audit"
TOOL = Path(__file__).resolve().parents[1] / "s2_pre_audit.py"
spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
mod = importlib.util.module_from_spec(spec)
sys.modules[MODULE_NAME] = mod
assert spec.loader is not None
spec.loader.exec_module(mod)


class FakeRunner:
    def __init__(self, shape=(), ba_shape=(), mapping=()):
        self.data = {
            "FROM wm_plat_io\n": shape,
            "FROM ba_platform\n": ba_shape,
        }
        self.mapping = mapping
        self.calls: list[str] = []

    def query(self, sql, args=()):
        self.calls.append(sql)
        if "GROUP BY plat_id" in sql:
            return list(self.mapping)
        for key, val in self.data.items():
            if sql.rstrip().endswith(key.strip()):
                return list(val)
        return []


def test_backtick_defect_is_detected(tmp_path):
    # 复刻 F-111 登记的历史缺陷行（`bin_id_from=? 缺闭合反引号），审计必须报出来而不是放行。
    # 用夹具而不是真实仓文件：真实缺陷已在 F-126 修复，若断言「仓库里必须还有缺陷」，
    # 修好之后用例会反过来失败，逼人删断言。
    f = tmp_path / "DownGoods.cpp"
    f.write_text(
        'UPDATE `wm_to_down_goods` SET `goods_qua`=?, `bin_sta`=?, `bin_id_from=?, `bin_id_to`=?;\n',
        encoding="utf-8",
    )
    a = mod.scan_backtick(f)
    assert a.passed is False
    assert a.line_no == 1
    assert a.backtick_count % 2 == 1


def test_real_write_port_is_clean_since_f126():
    # 真实文件必须通过：防止有人把反引号改回去或被别的补丁覆盖。
    a = mod.scan_backtick()
    assert a.passed is True, a.detail
    assert a.backtick_count % 2 == 0


def test_backtick_scan_passes_on_clean_file(tmp_path):
    f = tmp_path / "Clean.cpp"
    f.write_text("UPDATE `wm_to_down_goods` SET `a`=? WHERE `id`=?;\n", encoding="utf-8")
    a = mod.scan_backtick(f)
    assert a.passed is True and a.line_no == 0


def test_backtick_scan_reports_missing_file(tmp_path):
    a = mod.scan_backtick(tmp_path / "nope.cpp")
    assert a.passed is False and "不存在" in a.detail


def test_write_port_regex_matches_insert_update_delete():
    line = "UPDATE `wm_to_up_goods` SET `a`=1"
    m = mod.WRITE_PORT_RE.search(line)
    assert m and m.group(1) == "wm_to_up_goods"
    assert mod.WRITE_PORT_RE.search("INSERT INTO wm_to_down_goods (id) VALUES (?)")
    assert mod.WRITE_PORT_RE.search("DELETE FROM `wm_to_down_goods` WHERE id=?")
    assert not mod.WRITE_PORT_RE.search("SELECT * FROM wm_to_up_goods")


def test_scan_write_ports_finds_declared_ports():
    ports = mod.scan_write_ports()
    by_path = {(p.path, p.line_no): p for p in ports}
    assert ("wms-java/wms-j6-stockln/src/test/java/com/zeroone/star/stockln/s1/backfill/S1BackfillMySqlIT.java", 366) in by_path
    assert ("wms-java/wms-j7-outgoodsmanage/src/main/resources/mapper/WmToDownGoodsMapper.xml", 7) in by_path
    assert ("wms-cpp/wms-c4-icmanagement/dao/batch-modify-goods/DownGoodsDAO.cpp", 49) in by_path
    # ToShelvesServiceImpl 走 MyBatis-Plus BaseMapper.insert，正则不扫，属于已知盲区
    assert not any("ToShelvesServiceImpl" in p.path for p in ports)


def test_read_only_guard_rejects_dml():
    r = mod.ReadOnlyMySql.__new__(mod.ReadOnlyMySql)
    with pytest.raises(ValueError):
        r.query("UPDATE wm_plat_io SET x=1")
    with pytest.raises(ValueError):
        r.query("/* x */ DELETE FROM ba_platform")
    assert mod._is_read_only("  SELECT 1")
    assert mod._is_read_only("-- c\nWITH t AS (SELECT 1) SELECT * FROM t")


def test_audit_dock_keys_parses_shape():
    runner = FakeRunner(shape=[(10, 1, 7, 2)], ba_shape=[(3, 0, 0, 0)], mapping=[["P01", 5]])
    d = mod.audit_dock_keys(runner)
    assert d.total_rows == 10 and d.blank_plat_id == 1
    assert d.hit_ba_platform == 7 and d.hit_ba_platform_code == 2
    assert d.miss_ba_platform == 1
    assert d.mapping_samples == [["P01", "5"]]


def test_report_pass_requires_backtick_and_dock_keys():
    ok_b = mod.BacktickAudit("p", 0, 0, True, "")
    bad_b = mod.BacktickAudit("p", 49, 15, False, "缺闭合")
    good_d = mod.DockKeyAudit(total_rows=5, hit_ba_platform=5, mapping_samples=[])
    assert mod.AuditReport(ok_b, [], good_d).passed
    assert not mod.AuditReport(bad_b, [], good_d).passed
    assert not mod.AuditReport(ok_b, [], mod.DockKeyAudit(total_rows=5, hit_ba_platform=3, mapping_samples=[])).passed
    assert not mod.AuditReport(ok_b, [], mod.DockKeyAudit(mapping_samples=[], error="查询失败")).passed
    # --skip-db 时 dock_keys 为 None，只看静态项
    assert mod.AuditReport(ok_b, [], None).passed


def test_main_exit_codes(tmp_path, monkeypatch):
    monkeypatch.setattr(mod, "run", lambda skip_db=False, db=None: mod.AuditReport(
        mod.BacktickAudit("p", 0, 0, True, ""), [], None, True))
    assert mod.main(["--skip-db"]) == mod.EXIT_OK
    monkeypatch.setattr(mod, "run", lambda skip_db=False, db=None: mod.AuditReport(
        mod.BacktickAudit("p", 49, 15, False, "缺闭合"), [], None, True))
    assert mod.main(["--skip-db"]) == mod.EXIT_AUDIT_FAIL
    monkeypatch.setattr(mod, "run", lambda skip_db=False, db=None: mod.AuditReport(
        mod.BacktickAudit("p", 0, 0, True, ""), [], mod.DockKeyAudit(mapping_samples=[], error="数据库连接失败: x")))
    assert mod.main([]) == mod.EXIT_CONNECTION
