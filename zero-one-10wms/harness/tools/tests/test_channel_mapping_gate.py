import importlib.util
import sys
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "channel_mapping_gate.py"
SPEC = importlib.util.spec_from_file_location("channel_mapping_gate", TOOL)
gate = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = gate
SPEC.loader.exec_module(gate)

ALL_COLUMNS = (
    "mapping_id",
    "warehouse_code",
    "priority",
    "match_key",
    "channel_code",
    "is_high_gate",
    "effective_from",
    "effective_to",
    "remark",
    "created_at",
)


class FakeRunner:
    """按 SQL 语义顶替 MySQL：单测不连库，也不 mock pymysql 内部。"""

    def __init__(
        self,
        table_exists=1,
        columns=ALL_COLUMNS,
        upstream=("id", "cus_code", "channel_code"),
        mapping_count=12,
        dupes=(),
        high_gate=2,
        p2=(100, 3),
        p4=(4, 0),
        p4_error=None,
    ):
        self.table_exists = table_exists
        self.columns = columns
        self.upstream = upstream
        self.mapping_count = mapping_count
        self.dupes = list(dupes)
        self.high_gate = high_gate
        self.p2 = p2
        self.p4 = p4
        self.p4_error = p4_error
        self.seen = []

    def query(self, sql, args=()):
        flat = " ".join(sql.split())
        self.seen.append((flat, tuple(args)))
        if "information_schema.TABLES" in flat:
            return [(self.table_exists,)]
        if "information_schema.COLUMNS" in flat:
            table = args[1]
            return [(c,) for c in (self.upstream if table == "wm_om_notice_h" else self.columns)]
        if "is_high_gate = 1" in flat:
            return [(self.high_gate,)]
        if flat == "SELECT COUNT(*) FROM s1_channel_mapping":
            return [(self.mapping_count,)]
        if "GROUP BY priority" in flat:
            return self.dupes
        if "wm_om_notice_h" in flat:
            return [self.p2] if self.p2 is not None else []
        if "s1_stock_lot_balance" in flat:
            if self.p4_error:
                raise self.p4_error
            return [self.p4] if self.p4 is not None else []
        raise AssertionError("未预期的 SQL: " + flat)


def levels(checks):
    return {c.id: c.level for c in checks}


class VerdictTest(unittest.TestCase):
    def test_happy_path_passes(self):
        checks = gate.evaluate(FakeRunner())
        self.assertEqual(levels(checks)["coverage.p2_owner"], gate.PASS)
        self.assertEqual(gate.exit_code(checks), 0)
        self.assertEqual(gate.verdict(checks), "PASS")

    def test_fail_beats_blocked(self):
        runner = FakeRunner(p4=None, dupes=[("P2", "", "C001", 2)])
        checks = gate.evaluate(runner)
        self.assertEqual(gate.exit_code(checks), 1)

    def test_blocked_when_only_blocked(self):
        runner = FakeRunner(p4=None)
        checks = gate.evaluate(runner)
        self.assertEqual(gate.exit_code(checks), 2)


class TableGateTest(unittest.TestCase):
    def test_missing_table_blocks_and_stops_early(self):
        runner = FakeRunner(table_exists=0)
        checks = gate.evaluate(runner)
        self.assertEqual(len(checks), 1)
        self.assertEqual(checks[0].id, "table.s1_channel_mapping")
        self.assertEqual(checks[0].level, gate.BLOCKED)
        self.assertIn("migrate_s1_channel_mapping.sql", checks[0].detail)

    def test_missing_column_blocks(self):
        cols = tuple(c for c in ALL_COLUMNS if c != "require_qty_src" and c != "effective_to")
        checks = gate.evaluate(FakeRunner(columns=cols))
        self.assertEqual(checks[-1].id, "columns.required")
        self.assertEqual(checks[-1].level, gate.BLOCKED)
        self.assertIn("effective_to", checks[-1].detail)

    def test_empty_table_blocks_before_ratios(self):
        checks = gate.evaluate(FakeRunner(mapping_count=0))
        self.assertEqual(checks[-1].id, "mapping.loaded")
        self.assertEqual(checks[-1].level, gate.BLOCKED)
        self.assertFalse([c for c in checks if c.id.startswith("coverage.")])


class UpstreamR4Test(unittest.TestCase):
    def test_missing_channel_code_blocks_hard_reservation(self):
        checks = gate.evaluate(FakeRunner(upstream=("id", "cus_code", "create_date")))
        self.assertEqual(levels(checks)["upstream.r4.channel_code"], gate.BLOCKED)
        self.assertEqual(gate.exit_code(checks), 2)

    def test_present_channel_code_passes(self):
        checks = gate.evaluate(FakeRunner(upstream=("id", "cus_code", "channel_code")))
        self.assertEqual(levels(checks)["upstream.r4.channel_code"], gate.PASS)


class RatioTest(unittest.TestCase):
    def test_unmapped_over_threshold_fails(self):
        checks = gate.evaluate(FakeRunner(p2=(100, 11)))
        self.assertEqual(levels(checks)["coverage.p2_owner"], gate.FAIL)
        self.assertEqual(gate.exit_code(checks), 1)

    def test_unmapped_exactly_at_threshold_passes(self):
        checks = gate.evaluate(FakeRunner(p2=(100, 10)))
        self.assertEqual(levels(checks)["coverage.p2_owner"], gate.PASS)

    def test_zero_denominator_is_blocked_not_pass(self):
        checks = gate.evaluate(FakeRunner(p2=(0, 0)))
        self.assertEqual(levels(checks)["coverage.p2_owner"], gate.BLOCKED)
        self.assertEqual(gate.exit_code(checks), 2)

    def test_custom_threshold_is_honoured(self):
        checks = gate.evaluate(FakeRunner(p2=(100, 6)), unmapped_max_pct=5.0)
        self.assertEqual(levels(checks)["coverage.p2_owner"], gate.FAIL)

    def test_p4_zero_denominator_is_blocked(self):
        checks = gate.evaluate(FakeRunner(p4=(0, 0)))
        self.assertEqual(levels(checks)["coverage.p4_warehouse"], gate.BLOCKED)


class DuplicateAndHighGateTest(unittest.TestCase):
    def test_duplicate_versions_fail(self):
        runner = FakeRunner(dupes=[("P2", "", "C001", 2), ("P3", "W01", "X", 3)])
        checks = gate.evaluate(runner)
        self.assertEqual(levels(checks)["rules.duplicate_versions"], gate.FAIL)
        detail = [c.detail for c in checks if c.id == "rules.duplicate_versions"][0]
        self.assertIn("P2/<global>/C001 ×2", detail)

    def test_high_gate_zero_is_warn_by_default(self):
        checks = gate.evaluate(FakeRunner(high_gate=0))
        self.assertEqual(levels(checks)["rules.high_gate"], gate.WARN)
        self.assertEqual(gate.exit_code(checks), 0)

    def test_high_gate_zero_fails_in_strict_mode(self):
        checks = gate.evaluate(FakeRunner(high_gate=0), require_high_gate=True)
        self.assertEqual(levels(checks)["rules.high_gate"], gate.FAIL)
        self.assertEqual(gate.exit_code(checks), 1)


class HelperTest(unittest.TestCase):
    def test_to_int_handles_none_and_strings(self):
        self.assertEqual(gate.to_int(None), 0)
        self.assertEqual(gate.to_int("7"), 7)
        self.assertEqual(gate.to_int(object()), 0)

    def test_pct_rounds_and_guards_zero(self):
        self.assertEqual(gate.pct(1, 3), 33.33)
        self.assertEqual(gate.pct(0, 0), 0.0)

    def test_warehouse_is_passed_to_ratio_sql(self):
        runner = FakeRunner()
        gate.evaluate(runner, warehouse="W01")
        ratio_args = [args for sql, args in runner.seen if "wm_om_notice_h" in sql]
        self.assertTrue(ratio_args)
        self.assertEqual(ratio_args[0], ("W01",))


class MainTest(unittest.TestCase):
    def test_main_returns_blocked_when_connection_fails(self):
        import pymysql

        original = pymysql.connect

        def boom(**kwargs):
            raise RuntimeError("connect refused")

        pymysql.connect = boom
        try:
            code = gate.main(["--host", "127.0.0.1", "--port", "1"])
        finally:
            pymysql.connect = original
        self.assertEqual(code, 2)

    def test_main_json_uses_injected_connection(self):
        import pymysql

        runner = FakeRunner(p2=(100, 50))
        original = pymysql.connect
        pymysql.connect = lambda **kwargs: _FakeConn(runner)
        try:
            code = gate.main(["--json", "--schema", "zo_wms_test"])
        finally:
            pymysql.connect = original
        self.assertEqual(code, 1)
        self.assertEqual(runner.p2, (100, 50))


class _FakeCursor:
    def __init__(self, runner):
        self.runner = runner
        self.rows = []

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def execute(self, sql, args=()):
        self.rows = self.runner.query(sql, args)

    def fetchall(self):
        return self.rows


class _FakeConn:
    def __init__(self, runner):
        self.runner = runner

    def cursor(self, *args, **kwargs):
        return _FakeCursor(self.runner)

    def close(self):
        pass


class EmitBlockedTest(unittest.TestCase):
    """BLOCKED 是一种结论，``--json`` 模式下必须能被机器读到。

    以前这两条前置失败路径只往 stderr 打一行中文就 return 2，汇总器
    ``s1_gates.py`` 拿到的 stdout 是空的，只能判成「崩溃」——一个正常的
    「缺依赖/连不上库」被报成了「工具坏了」。
    """

    def test_json_mode_emits_parsable_object(self) -> None:
        import io
        import json
        from contextlib import redirect_stdout, redirect_stderr

        out, err = io.StringIO(), io.StringIO()
        args = type("Args", (), {"json": True})()
        with redirect_stdout(out), redirect_stderr(err):
            code = gate.emit_blocked(args, "pymysql 未安装")

        self.assertEqual(code, 2)
        payload = json.loads(out.getvalue())
        self.assertEqual(payload["verdict"], "BLOCKED")
        self.assertEqual(payload["exit_code"], 2)
        self.assertEqual(payload["checks"], [])
        self.assertIn("pymysql", payload["reason"])
        self.assertIn("pymysql", err.getvalue())

    def test_text_mode_keeps_stdout_clean(self) -> None:
        import io
        from contextlib import redirect_stdout, redirect_stderr

        out, err = io.StringIO(), io.StringIO()
        args = type("Args", (), {"json": False})()
        with redirect_stdout(out), redirect_stderr(err):
            code = gate.emit_blocked(args, "连不上 MySQL")

        self.assertEqual(code, 2)
        self.assertEqual(out.getvalue(), "")
        self.assertIn("[BLOCKED]", err.getvalue())

    def test_missing_pymysql_hint_points_at_interpreter_choice(self):
        hint = gate.PYMYSQL_MISSING_HINT
        self.assertIn("S1_GATES_PYTHON", hint)
        self.assertIn("pip install", hint)


if __name__ == "__main__":
    unittest.main()
