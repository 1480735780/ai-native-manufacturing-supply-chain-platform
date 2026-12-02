"""S1 PostgreSQL 建表体检的用例（F-083）。"""

from __future__ import annotations

import importlib.util
import io
import json
import sys
from contextlib import redirect_stdout
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "s1_pg_schema_preflight.py"
MODULE_NAME = "s1_pg_schema_preflight"
spec = importlib.util.spec_from_file_location(MODULE_NAME, TOOL)
module = importlib.util.module_from_spec(spec)
sys.modules[MODULE_NAME] = module
spec.loader.exec_module(module)

REPO_ROOT = Path(__file__).resolve().parents[3]
MIGRATIONS = REPO_ROOT / "wms-agent" / "app" / "scan" / "migrations"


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


def test_parse_migrations_reads_real_ddl():
    expected = module.parse_migrations(MIGRATIONS)

    assert len(expected) >= 10
    columns = expected["agent_s1_capability_switches"]
    assert "execution_mode" in columns
    assert "maturity_stage" in columns
    assert all(" " not in name for name in columns)
    assert not any(name.lower().startswith("constraint") for name in columns)
    assert "execution_id" in expected["agent_s1_executions"]


def test_parse_migrations_handles_constraints_and_multiple_tables(tmp_path):
    (tmp_path / "V001__x.up.sql").write_text(
        "-- 注释\n"
        "CREATE TABLE IF NOT EXISTS wms_agent.t_one (\n"
        "    id TEXT PRIMARY KEY,\n"
        "    amount NUMERIC NOT NULL,\n"
        "    CONSTRAINT chk_amount CHECK (amount > 0)\n"
        ");\n"
        "CREATE TABLE IF NOT EXISTS wms_agent.t_two (\n"
        "    ref TEXT REFERENCES wms_agent.t_one (id)\n"
        ");\n",
        encoding="utf-8",
    )
    expected = module.parse_migrations(tmp_path)

    assert expected == {"t_one": ("id", "amount"), "t_two": ("ref",)}


def test_evaluate_ready():
    expected = {"t_one": ("id", "amount")}
    report = module.evaluate(expected, {"t_one": {"id", "amount"}}, "wms_agent")

    assert report.verdict() == "READY"
    assert report.ready_count == 1
    assert module.exit_code(report) == module.EXIT_OK


def test_evaluate_missing_table():
    report = module.evaluate({"t_one": ("id",)}, {}, "wms_agent")

    assert report.verdict() == "BLOCKED"
    assert report.tables[0].state == "MISSING"
    assert module.exit_code(report) == module.EXIT_MISSING


def test_evaluate_partial_table_lists_columns():
    report = module.evaluate({"t_one": ("id", "amount")}, {"t_one": {"id"}}, "wms_agent")

    assert report.tables[0].state == "PARTIAL"
    assert report.tables[0].missing_columns == ("amount",)
    assert "[PARTIAL]" in module.render(report)


def test_evaluate_reports_extra_tables():
    report = module.evaluate(
        {"agent_s1_one": ("id",)},
        {"agent_s1_one": {"id"}, "agent_s1_old": {"id"}, "agent_scan_runs": {"id"}},
        "wms_agent",
    )

    # 只报 S1 名下的多余表：scan 的 agent_* 不是本工具的判断对象
    assert report.extra_tables == ["agent_s1_old"]
    assert "[EXTRA]" in module.render(report)


def test_run_converts_connection_error_into_report():
    runner = FakeRunner(exc=RuntimeError('database "wms_agent" does not exist'))
    report = module.run(runner, {"t_one": ("id",)}, "wms_agent")

    assert report.verdict() == "CONNECTION_FAILED"
    assert "does not exist" in report.error
    assert module.exit_code(report) == module.EXIT_CONNECTION


def test_run_queries_information_schema_with_schema_arg():
    runner = FakeRunner(rows=[("wms_agent", "t_one", "id")])
    module.run(runner, {"t_one": ("id",)}, "wms_agent")

    sql, args = runner.calls[0]
    assert "information_schema.columns" in sql
    assert args == ("wms_agent",)


def test_main_json_output(monkeypatch, tmp_path):
    (tmp_path / "V001__x.up.sql").write_text(
        "CREATE TABLE IF NOT EXISTS wms_agent.t_one (\n    id TEXT\n);\n", encoding="utf-8"
    )

    class OkRunner:
        def __init__(self, dsn, *, timeout=8):
            self.dsn = dsn

        def query(self, sql, args=()):
            return [("wms_agent", "t_one", "id")]

        def close(self):
            pass

    monkeypatch.setattr(module, "PgRunner", OkRunner)
    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = module.main(["--migrations", str(tmp_path), "--json"])

    payload = json.loads(buffer.getvalue())
    assert code == module.EXIT_OK
    assert payload["verdict"] == "READY"
    assert payload["total"] == 1


def test_main_reports_dependency_exit_code(monkeypatch, tmp_path):
    (tmp_path / "V001__x.up.sql").write_text(
        "CREATE TABLE IF NOT EXISTS wms_agent.t_one (\n    id TEXT\n);\n", encoding="utf-8"
    )

    class NoPsycopg:
        def __init__(self, dsn, *, timeout=8):
            raise ImportError("no psycopg")

    monkeypatch.setattr(module, "PgRunner", NoPsycopg)
    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = module.main(["--migrations", str(tmp_path)])

    assert code == module.EXIT_DEPENDENCY
    assert "psycopg" in buffer.getvalue()
