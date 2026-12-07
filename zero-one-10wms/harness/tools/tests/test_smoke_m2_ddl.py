"""smoke_m2_ddl 的表清单守卫用例（不连库）。

为什么值得单独测：
    「冒烟不触碰 zo_wms」这条安全性质只靠冒烟前后的表清单比对来证明。2026-12-05 之前
    工具把「冒烟前 zo_wms 不存在账本表」当前置断言——账本表落库后这条必然 FAIL
    （G2-3 判据因此恒为 33 PASS / 1 FAIL），而真正的守卫只比对 ``s1_stock*`` 两张表。
    这里把比对的判定单独测一遍：清单不变放行，多表、少表都要被点名；并留一条绊线，
    防止旧前置断言被改回来。
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "smoke_m2_ddl.py"
MODULE_NAME = "smoke_m2_ddl_under_test"

_spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
module = importlib.util.module_from_spec(_spec)
sys.modules[MODULE_NAME] = module
_spec.loader.exec_module(module)


class FakeCursor:
    def __init__(self, rows):
        self._rows = rows
        self.calls = []

    def execute(self, sql, args=()):
        self.calls.append((sql, tuple(args)))

    def fetchall(self):
        return list(self._rows)


def test_unchanged_table_list_has_no_diff():
    before = {"s1_stock_lot_balance", "s1_stock_reservation_ledger", "wm_om_notice_h"}

    assert module.table_list_diff(before, set(before)) == ([], [])


def test_created_and_dropped_tables_are_both_named():
    before = {"a", "b", "c"}
    after = {"a", "d"}  # b、c 消失，d 新增

    added, removed = module.table_list_diff(before, after)

    assert added == ["d"]
    assert removed == ["b", "c"]


def test_list_tables_covers_the_whole_schema_not_only_s1_stock():
    cur = FakeCursor([("s1_stock_lot_balance",), ("s1_channel_mapping",), ("md_goods",)])

    tables = module.list_tables(cur, "zo_wms")

    assert tables == {"s1_stock_lot_balance", "s1_channel_mapping", "md_goods"}
    sql, args = cur.calls[0]
    assert args == ("zo_wms",)
    assert "LIKE" not in sql  # 带参数执行时 SQL 里的 % 会被当成格式占位符


def test_pre_landed_ledger_tables_are_reported_not_asserted():
    """账本表落库后再跑冒烟是常态：守卫看的是「前后一致」，不是「事前不存在」。"""
    source = TOOL.read_text(encoding="utf-8")

    assert "冒烟前 zo_wms 中不存在" not in source
    assert "snapshot_s1_tables" not in source
    assert "冒烟前后 zo_wms 表清单一致" in source
