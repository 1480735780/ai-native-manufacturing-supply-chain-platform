"""s2_s0_ddl 的语句拆分与形态核对单测（不连库）。

拆语句这件事看着 trivial，出错方式却很致命：把 ``--`` 注释连同下一行一起吞掉，
或者把 ``;`` 之后的 SELECT 丢掉，迁移就会「执行成功但少建一张表」。
所以这里对真实迁移文件做断言，而不是只测人造字符串。
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "s2_s0_ddl.py"
MODULE_NAME = "s2_s0_ddl_under_test"

_spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
module = importlib.util.module_from_spec(_spec)
sys.modules[MODULE_NAME] = module
_spec.loader.exec_module(module)


class FakeRunner:
    """按 SQL 关键字返回预设结果，用来驱动 check_schema 而不连库。"""

    def __init__(self, tables, columns, primary_keys):
        self.tables = tables
        self.columns = columns
        self.primary_keys = primary_keys
        self.executed = []

    def query(self, sql, args=()):
        if "information_schema.tables" in sql:
            return [(name,) for name in self.tables]
        if "information_schema.columns" in sql:
            return [(table, column) for table, cols in self.columns.items() for column in cols]
        if "key_column_usage" in sql:
            return [(column,) for column in self.primary_keys.get(args[0], ())]
        raise AssertionError(f"未预期的查询: {sql}")

    def execute(self, sql, args=()):
        self.executed.append(sql)


def test_split_statements_strips_comment_lines():
    sql = "-- 注释\n\nCREATE TABLE a (id INT);\n-- 还有注释\nSELECT 1;\n"
    assert module.split_statements(sql) == ["CREATE TABLE a (id INT)", "SELECT 1"]


def test_split_statements_covers_real_migration_file():
    statements = module.split_statements(module.DDL_FILE.read_text(encoding="utf-8"))
    assert len(statements) >= 5, "迁移件至少含 4 张表 + 1 条落地核对"
    assert not any("--" in statement for statement in statements), "注释不得混进语句"
    create_count = sum(1 for s in statements if s.upper().startswith("CREATE TABLE"))
    assert create_count == 5, f"应建 5 张表（含 2 张归档表），实际 {create_count}"
    assert any("information_schema.tables" in s for s in statements), "落地核对 SELECT 应保留"


def test_check_schema_reports_missing_tables():
    report = module.check_schema(FakeRunner(tables=[], columns={}, primary_keys={}))
    assert not report.passed
    assert "agent_idempotency_record" in report.missing_tables


def test_check_schema_passes_with_full_shape():
    columns = {table: list(cols) for table, cols in module.EXPECTED.items()}
    runner = FakeRunner(
        tables=list(module.EXPECTED),
        columns=columns,
        primary_keys={table: list(pk) for table, pk in module.EXPECTED_PRIMARY_KEYS.items()},
    )
    report = module.check_schema(runner)
    assert report.passed, (report.missing_tables, report.missing_columns, report.bad_primary_keys)


def test_check_schema_flags_wrong_primary_key():
    columns = {table: list(cols) for table, cols in module.EXPECTED.items()}
    runner = FakeRunner(
        tables=list(module.EXPECTED),
        columns=columns,
        primary_keys={"agent_idempotency_record": ["idempotency_key"], "agent_exec_grant_used": ["jti"]},
    )
    report = module.check_schema(runner)
    assert not report.passed
    assert any("agent_idempotency_record" in bad for bad in report.bad_primary_keys)


def test_apply_ddl_executes_every_statement():
    runner = FakeRunner(tables=[], columns={}, primary_keys={})
    count = module.apply_ddl(runner, ["CREATE TABLE a (id INT)", "SELECT 1"])
    assert count == 2
    assert len(runner.executed) == 2
