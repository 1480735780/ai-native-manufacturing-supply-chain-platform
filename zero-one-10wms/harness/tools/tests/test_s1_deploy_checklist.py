"""S1 部署清单的用例（F-084）。"""

from __future__ import annotations

import importlib.util
import io
import json
import sys
from contextlib import redirect_stdout
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "s1_deploy_checklist.py"
MODULE_NAME = "s1_deploy_checklist"
spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
module = importlib.util.module_from_spec(spec)
sys.modules[MODULE_NAME] = module
spec.loader.exec_module(module)


class FakeRunner:
    def __init__(self, rows=None, exc=None):
        self._rows = rows or []
        self._exc = exc
        self.calls = []

    def query(self, sql, args=()):
        self.calls.append((sql, tuple(args)))
        if self._exc is not None:
            raise self._exc
        return list(self._rows)


def test_discover_mysql_migrations_reads_real_directory():
    names = {item.filename: item for item in module.discover_mysql_migrations(module.MYSQL_MIGRATIONS)}

    assert len(names) >= 7
    lot = names["migrate_s1_stock_lot_balance.sql"]
    assert "s1_stock_lot_balance" in lot.tables
    # 迁移件里"上线前先建 *_backup 表"的建议写在 -- 注释里，注释不是迁移目标
    assert "s1_stock_lot_balance_backup" not in lot.tables
    assert all("_backup" not in table for item in names.values() for table in item.tables)
    assert "s1_notice_outbox" in names["migrate_s1_m3_exec_safety.sql"].tables
    assert all(item.kind == "mysql" for item in names.values())


def test_discover_mysql_ignores_commented_out_ddl(tmp_path):
    (tmp_path / "migrate_s1_commented.sql").write_text(
        "-- CREATE TABLE IF NOT EXISTS `s1_ghost_backup` AS SELECT 1;\n"
        "/* CREATE TABLE IF NOT EXISTS s1_block_ghost (id INT); */\n"
        "CREATE TABLE IF NOT EXISTS `s1_real` (`id` BIGINT);\n",
        encoding="utf-8",
    )

    migrations = module.discover_mysql_migrations(tmp_path)

    assert migrations[0].tables == ("s1_real",)


def test_discover_pg_migrations_include_alter_only_files():
    migrations = module.discover_pg_migrations(module.PG_MIGRATIONS)
    by_name = {item.filename: item for item in migrations}

    assert len(migrations) >= 7
    for item in migrations:
        assert item.tables, item.filename
        assert all(table.startswith("agent_s1") for table in item.tables), item.filename
    # V020~V022 只做 ALTER ADD COLUMN，清单必须包含它们，否则「没跑的加列」会被漏掉
    alter = by_name["V020__s1_card_event_request_hash.up.sql"]
    assert alter.columns == (("agent_s1_card_events", "request_hash"),)


def test_discover_mysql_handles_rename_into(tmp_path):
    (tmp_path / "migrate_s1_x.sql").write_text(
        "CREATE TABLE IF NOT EXISTS `s1_new` (`id` BIGINT);\n"
        "CREATE TABLE IF NOT EXISTS s1_old (id BIGINT);\n"
        "ALTER TABLE s1_old RENAME TO s1_old_backup;\n",
        encoding="utf-8",
    )
    migrations = module.discover_mysql_migrations(tmp_path)

    assert migrations[0].tables == ("s1_new", "s1_old", "s1_old_backup")


def test_evaluate_marks_applied_only_when_all_tables_exist():
    migration = module.Migration("m.sql", ("t1", "t2"), "mysql")
    partial = module.evaluate("mysql", "db", [migration], {"t1"}, set())

    assert partial.items[0].state == "PENDING"
    assert partial.items[0].missing == ("t2",)
    assert module.exit_code([partial]) == module.EXIT_PENDING

    full = module.evaluate("mysql", "db", [migration], {"t1", "t2"}, set())
    assert full.verdict == "APPLIED"
    assert module.exit_code([full]) == module.EXIT_OK


def test_evaluate_checks_alter_columns():
    migration = module.Migration(
        "V020__s1.up.sql", ("agent_s1_card_events",), "pg",
        (("agent_s1_card_events", "request_hash"),),
    )
    without = module.evaluate("pg", "wms_agent", [migration], {"agent_s1_card_events"}, set())
    with_column = module.evaluate(
        "pg", "wms_agent", [migration],
        {"agent_s1_card_events"}, {("agent_s1_card_events", "request_hash")},
    )

    assert without.items[0].missing == ("agent_s1_card_events.request_hash",)
    assert with_column.items[0].applied


def test_run_mysql_converts_connection_error():
    report = module.run_mysql(
        FakeRunner(exc=RuntimeError("Access denied")),
        "zo_wms",
        [module.Migration("m.sql", ("t1",), "mysql")],
    )

    assert report.verdict == "UNREACHABLE"
    assert "Access denied" in report.error
    assert module.exit_code([report]) == module.EXIT_CONNECTION


def test_run_pg_queries_schema_wms_agent():
    runner = FakeRunner(rows=[("agent_s1_cards", "id")])
    module.run_pg(runner, "wms_agent", [module.Migration("v.sql", ("agent_s1_cards",), "pg")])

    sql, args = runner.calls[0]
    assert "information_schema.columns" in sql
    assert args == ("wms_agent",)


def test_render_lists_pending_files():
    report = module.evaluate(
        "mysql", "zo_wms", [module.Migration("migrate_s1_x.sql", ("t1",), "mysql")], set(), set()
    )
    text = module.render([report])

    assert "待执行" in text
    assert "migrate_s1_x.sql" in text
    assert "还有 1 个迁移件待执行" in text


def test_main_json_outputs_both_sides(monkeypatch, tmp_path):
    mysql_dir = tmp_path / "mysql"
    mysql_dir.mkdir()
    (mysql_dir / "migrate_s1_a.sql").write_text(
        "CREATE TABLE IF NOT EXISTS t1 (id BIGINT);", encoding="utf-8"
    )
    pg_dir = tmp_path / "pg"
    pg_dir.mkdir()
    (pg_dir / "V001__s1.up.sql").write_text(
        "CREATE TABLE IF NOT EXISTS agent_s1_cards (id TEXT);", encoding="utf-8"
    )

    class OkMySql:
        def __init__(self, *args, **kwargs):
            pass

        def query(self, sql, args=()):
            return [("t1", "id")]

        def close(self):
            pass

    class OkPg:
        def __init__(self, dsn):
            pass

        def query(self, sql, args=()):
            return [("agent_s1_cards", "id")]

        def close(self):
            pass

    monkeypatch.setattr(module, "MySqlRunner", OkMySql)
    monkeypatch.setattr(module, "PgRunner", OkPg)

    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = module.main(
            ["--mysql-dir", str(mysql_dir), "--pg-dir", str(pg_dir), "--json"]
        )

    payload = json.loads(buffer.getvalue())
    assert code == module.EXIT_OK
    assert payload["pending"] == 0
    assert [side["verdict"] for side in payload["sides"]] == ["APPLIED", "APPLIED"]


def test_main_reports_dependency_exit_code(monkeypatch, tmp_path):
    mysql_dir = tmp_path / "mysql"
    mysql_dir.mkdir()

    class NoPyMySQL:
        def __init__(self, *args, **kwargs):
            raise ImportError("no pymysql")

    monkeypatch.setattr(module, "MySqlRunner", NoPyMySQL)
    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = module.main(["--mysql-dir", str(mysql_dir), "--skip-pg"])

    assert code == module.EXIT_DEPENDENCY
    assert "pymysql" in buffer.getvalue()
