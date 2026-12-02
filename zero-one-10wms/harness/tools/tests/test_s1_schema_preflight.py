import importlib.util
import sys
from pathlib import Path

TOOL = Path(__file__).resolve().parents[2] / "tools" / "s1_schema_preflight.py"


def _load():
    spec = importlib.util.spec_from_file_location("s1_schema_preflight", TOOL)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules["s1_schema_preflight"] = module
    spec.loader.exec_module(module)
    return module


mod = _load()


def _full_tables():
    return {name: set(cols) for name, cols in mod.EXPECTED}


def test_all_present_is_ok():
    checks = mod.evaluate(_full_tables())
    assert all(c.passed for c in checks)
    assert mod.exit_code(checks) == 0
    assert "OK" in mod.render(checks)


def test_missing_table_is_reported():
    tables = _full_tables()
    del tables["s1_stock_lot_balance"]
    checks = mod.evaluate(tables)
    failed = [c for c in checks if not c.passed]
    assert [c.table for c in failed] == ["s1_stock_lot_balance"]
    assert failed[0].status == "missing_table"
    assert mod.exit_code(checks) == mod.EXIT_MISSING


def test_missing_columns_are_listed():
    tables = _full_tables()
    tables["s1_stock_lot_balance"].discard("reconcile_status")
    checks = mod.evaluate(tables)
    failed = [c for c in checks if not c.passed]
    assert failed[0].status == "missing_columns"
    assert failed[0].missing_columns == ("reconcile_status",)
    assert "reconcile_status" in mod.render(checks)


def test_empty_schema_reports_every_table():
    checks = mod.evaluate({})
    assert len(checks) == len(mod.EXPECTED)
    assert all(c.status == "missing_table" for c in checks)
    assert mod.exit_code(checks) == mod.EXIT_MISSING


def test_partial_beats_missing_table_in_render():
    tables = _full_tables()
    tables["s1_channel_mapping"].discard("priority")
    text = mod.render(mod.evaluate(tables))
    assert "[PARTIAL] s1_channel_mapping" in text
    assert "BLOCKED" in text


def test_load_columns_groups_rows():
    rows = [("t1", "a"), ("t1", "b"), ("t2", "c")]

    def runner(sql, params):
        assert "information_schema.COLUMNS" in sql
        assert params == ("zo_wms",)
        return rows

    tables = mod.load_columns(runner, "zo_wms")
    assert tables == {"t1": {"a", "b"}, "t2": {"c"}}


def test_json_output_marks_ready(monkeypatch, capsys):
    class Py:
        @staticmethod
        def connect(**kwargs):
            class Cur:
                def __enter__(self_inner):
                    return self_inner

                def __exit__(self_inner, *args):
                    return False

                def execute(self_inner, sql, params):
                    self_inner.sql = sql

                def fetchall(self_inner):
                    rows = []
                    for name, cols in mod.EXPECTED:
                        rows.extend((name, c) for c in cols)
                    return rows

            class Conn:
                def cursor(self_inner):
                    return Cur()

                def close(self_inner):
                    return None

            return Conn()

    monkeypatch.setitem(sys.modules, "pymysql", Py())
    assert mod.main(["--json"]) == 0
    out = capsys.readouterr().out
    assert '"ready": true' in out


def test_connection_failure_returns_code_1(monkeypatch, capsys):
    class Boom:
        @staticmethod
        def connect(**kwargs):
            raise OSError("refused")

    monkeypatch.setitem(sys.modules, "pymysql", Boom())
    assert mod.main([]) == mod.EXIT_CONNECTION
    assert "连接或查询失败" in capsys.readouterr().err


def test_missing_pymysql_returns_code_3(monkeypatch, capsys):
    monkeypatch.setitem(sys.modules, "pymysql", None)
    assert mod.main([]) == mod.EXIT_DEPENDENCY
    assert "pymysql" in capsys.readouterr().err
