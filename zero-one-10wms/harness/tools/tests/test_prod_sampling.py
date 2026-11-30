import csv
import importlib.util
import json
import sys
import tempfile
import types
import unittest
from datetime import date, datetime
from pathlib import Path
from unittest import mock


TOOL = Path(__file__).resolve().parents[1] / "prod_sampling.py"
SPEC = importlib.util.spec_from_file_location("prod_sampling", TOOL)
prod_sampling = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = prod_sampling
SPEC.loader.exec_module(prod_sampling)


class FakeCursor:
    def __init__(self, responses):
        self.responses = iter(responses)
        self.current = None
        self.executions = []

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False

    def execute(self, sql, params=None):
        self.executions.append((sql, params))
        self.current = next(self.responses)

    def fetchone(self):
        return self.current

    def fetchall(self):
        return self.current


class FakeStreamCursor:
    def __init__(self, rows):
        self.rows = rows
        self.executions = []

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False

    def execute(self, sql, params=None):
        self.executions.append((sql, params))

    def __iter__(self):
        return iter(self.rows)


class FakeConnection:
    def __init__(self, cursor):
        self._cursor = cursor
        self.closed = False

    def cursor(self, *args, **kwargs):
        return self._cursor

    def close(self):
        self.closed = True


def grants_connection(grants):
    cursor = FakeCursor([
        {"ro": 0, "sro": 0, "host": "dev"},
        [{"grants": grant} for grant in grants],
    ])
    return FakeConnection(cursor)


def sample_row(entity_id="OM-1", warehouse="W01"):
    return {
        "warehouse_code": warehouse,
        "entity_type": "WM_OM_NOTICE",
        "entity_id": entity_id,
        "stage": "TASK_CONFIRM",
        "attempt_seq": 1,
        "complexity_bucket": "NORMAL",
        "is_peak_day": 1,
        "start_source": "EXPLICIT_SCAN",
        "occurred_at": datetime(2026, 11, 1, 10, 0),
        "shift_code": "DAY",
        "team_code": "TEAM-1",
    }


class ReadOnlyGateTest(unittest.TestCase):
    def test_accepts_direct_select(self):
        conn = grants_connection([
            "GRANT USAGE ON *.* TO 'wms_ro'@'%'",
            "GRANT SELECT ON zo_wms.* TO 'wms_ro'@'%'",
        ])
        notes = prod_sampling.assert_read_only(conn)
        self.assertTrue(any("直接授权=['SELECT', 'USAGE']" == note for note in notes))

    def test_rejects_usage_only(self):
        conn = grants_connection([
            "GRANT USAGE ON *.* TO 'wms_ro'@'%'",
        ])
        with self.assertRaisesRegex(prod_sampling.SamplingError, "没有 SELECT"):
            prod_sampling.assert_read_only(conn)

    def test_rejects_table_level_write(self):
        conn = grants_connection([
            "GRANT USAGE ON *.* TO 'wms_ro'@'%'",
            "GRANT SELECT, UPDATE ON zo_wms.wm_ops_state_event TO 'wms_ro'@'%'",
        ])
        with self.assertRaisesRegex(prod_sampling.SamplingError, "UPDATE"):
            prod_sampling.assert_read_only(conn)

    def test_rejects_role_grant(self):
        conn = grants_connection([
            "GRANT USAGE ON *.* TO 'wms_ro'@'%'",
            "GRANT 'wms_reader'@'%' TO 'wms_ro'@'%'",
        ])
        with self.assertRaisesRegex(prod_sampling.SamplingError, "角色或特殊授权"):
            prod_sampling.assert_read_only(conn)

    def test_rejects_grant_option(self):
        conn = grants_connection([
            "GRANT SELECT ON zo_wms.* TO 'wms_ro'@'%' WITH GRANT OPTION",
        ])
        with self.assertRaisesRegex(prod_sampling.SamplingError, "GRANT OPTION"):
            prod_sampling.assert_read_only(conn)


class WindowReportTest(unittest.TestCase):
    def test_uses_calendar_span_and_warehouse_filter(self):
        cursor = FakeCursor([[
            {"d": date(2026, 11, 1), "rows_cnt": 3, "peak_rows": 1, "explicit_rows": 2, "buckets": 1},
            {"d": date(2026, 11, 14), "rows_cnt": 2, "peak_rows": 1, "explicit_rows": 2, "buckets": 1},
        ]])
        report = prod_sampling.window_report(FakeConnection(cursor), "W01", "2026-11-01", "2026-11-15")
        self.assertEqual(report["spanDays"], 14)
        self.assertEqual(report["rows"], 5)
        self.assertEqual(report["peakDays"], 2)
        self.assertEqual(cursor.executions[0][1], ("W01", "2026-11-01", "2026-11-15"))
        self.assertIn("warehouse_code = %s", cursor.executions[0][0])


class ExtractTest(unittest.TestCase):
    def setUp(self):
        self.cfg = prod_sampling.Config(
            host="db.example", port=3306, database="zo_wms", user="wms_ro",
            password="secret", warehouse="W01", window_start="2026-11-01", window_end="2026-11-15",
        )
        self.go_report = {"spanDays": 14, "peakDays": 2, "explicitRatio": 0.8, "rows": 300}
        self.fake_pymysql = types.SimpleNamespace(cursors=types.SimpleNamespace(SSDictCursor=object))

    def test_refuses_no_go_window_before_creating_batch(self):
        conn = FakeConnection(FakeCursor([]))
        with tempfile.TemporaryDirectory() as tmp:
            batch = Path(tmp) / "batch"
            with mock.patch.object(prod_sampling, "connect", return_value=conn), \
                    mock.patch.object(prod_sampling, "assert_read_only", return_value=[]), \
                    mock.patch.object(prod_sampling, "window_report", return_value={"spanDays": 1, "peakDays": 0, "explicitRatio": 0.5}):
                with self.assertRaisesRegex(prod_sampling.SamplingError, "未通过预检"):
                    prod_sampling.extract(self.cfg, batch)
            self.assertFalse(batch.exists())
        self.assertTrue(conn.closed)

    def test_refuses_existing_batch_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            batch = Path(tmp) / "batch"
            batch.mkdir()
            with mock.patch.object(prod_sampling, "connect") as connect:
                with self.assertRaisesRegex(prod_sampling.SamplingError, "拒绝覆盖"):
                    prod_sampling.extract(self.cfg, batch)
                connect.assert_not_called()

    def test_successful_extract_filters_warehouse_and_writes_manifest(self):
        cursor = FakeStreamCursor([sample_row()])
        conn = FakeConnection(cursor)
        with tempfile.TemporaryDirectory() as tmp:
            batch = Path(tmp) / "batch"
            with mock.patch.object(prod_sampling, "connect", return_value=conn), \
                    mock.patch.object(prod_sampling, "assert_read_only", return_value=[]), \
                    mock.patch.object(prod_sampling, "window_report", return_value=self.go_report), \
                    mock.patch.dict(sys.modules, {"pymysql": self.fake_pymysql}):
                self.assertEqual(prod_sampling.extract(self.cfg, batch), 0)
            with (batch / "raw.csv").open(encoding="utf-8", newline="") as handle:
                rows = list(csv.DictReader(handle))
            manifest = json.loads((batch / "manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(rows[0]["warehouse"], "W01")
            self.assertNotEqual(rows[0]["entity_id"], "OM-1")
            self.assertEqual(manifest["rowCount"], 1)
            self.assertEqual(manifest["warehouse"], "W01")
            self.assertEqual(cursor.executions[0][1], ("W01", "2026-11-01", "2026-11-15"))
            self.assertIn("warehouse_code = %s", cursor.executions[0][0])

    def test_contaminated_row_removes_partial_batch(self):
        cursor = FakeStreamCursor([sample_row(), sample_row(entity_id="PROBE-1")])
        conn = FakeConnection(cursor)
        with tempfile.TemporaryDirectory() as tmp:
            batch = Path(tmp) / "batch"
            with mock.patch.object(prod_sampling, "connect", return_value=conn), \
                    mock.patch.object(prod_sampling, "assert_read_only", return_value=[]), \
                    mock.patch.object(prod_sampling, "window_report", return_value=self.go_report), \
                    mock.patch.dict(sys.modules, {"pymysql": self.fake_pymysql}):
                with self.assertRaisesRegex(prod_sampling.SamplingError, "探针行"):
                    prod_sampling.extract(self.cfg, batch)
            self.assertFalse(batch.exists())


if __name__ == "__main__":
    unittest.main()
