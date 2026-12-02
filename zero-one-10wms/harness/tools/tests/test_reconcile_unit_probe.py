from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

import pytest

TOOL = Path(__file__).resolve().parents[2] / "tools" / "reconcile_unit_probe.py"


def _load():
    spec = importlib.util.spec_from_file_location("reconcile_unit_probe", TOOL)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules["reconcile_unit_probe"] = module
    spec.loader.exec_module(module)
    return module


mod = _load()


class FakeRunner:
    """按 SQL 语义顶替：只区分三种查询，其余一律报错。"""

    def __init__(self, rows=None, total=0, suspect=0):
        self.rows = rows or []
        self.total = total
        self.suspect = suspect
        self.calls = []

    def __call__(self, sql, params):
        self.calls.append((sql.strip().splitlines()[-1][:40], tuple(params)))
        if "COUNT(*)" in sql and "TRIM" in sql:
            return [(self.suspect,)]
        if "COUNT(*)" in sql:
            return [(self.total,)]
        return self.rows


def test_evaluate_without_mismatch():
    runner = FakeRunner(rows=[], total=0, suspect=0)
    report = mod.evaluate(runner)
    assert report.mismatch_total == 0
    assert report.reason == "当前没有不一致行"
    assert report.suspect_ratio == 0.0


def test_evaluate_marks_suspect_rows():
    raw = ("RL001", "A-01", "P-1", "150", "150", "50", "瓶")
    report = mod.evaluate(FakeRunner(rows=[raw], total=4, suspect=4))
    assert report.mismatch_total == 4
    assert report.suspect_total == 4
    assert report.suspect_ratio == 1.0
    assert "疑似口径误报" in report.reason
    assert report.mismatch_rows[0].goods_id == "RL001"
    assert report.mismatch_rows[0].chl_shl == "50"


def test_evaluate_without_suspect_rows():
    report = mod.evaluate(FakeRunner(rows=[], total=2, suspect=0))
    assert "都不属于" in report.reason


def test_row_handles_null_columns():
    row = mod._row_from((None, None, None, None, None, None, None))
    assert row.goods_id == ""
    assert row.chl_shl == ""
    assert row.as_dict()["baseUnit"] == ""


def test_row_tolerates_short_tuple():
    row = mod._row_from(("RL001",))
    assert row.goods_id == "RL001"
    assert row.pallet_id == ""


def test_render_includes_counts_and_samples():
    raw = ("RL001", "A-01", "P-1", "150", "150", "50", "瓶")
    text = mod.render(mod.evaluate(FakeRunner(rows=[raw], total=4, suspect=4)))
    assert "不一致行总数: 4" in text
    assert "疑似口径误报: 4" in text
    assert "RL001 @ A-01/P-1" in text


def test_main_reports_connection_failure(monkeypatch, capsys):
    class Boom(PymysqlStub):
        def connect(self, **kwargs):
            raise OSError("refused")

    monkeypatch.setitem(sys.modules, "pymysql", Boom())
    assert mod.main(["--host", "1.2.3.4"]) == 1
    assert "连接失败" in capsys.readouterr().err


class PymysqlStub:
    pass


def test_main_json_output(monkeypatch, capsys):
    class Conn:
        def cursor(self):
            class Cur:
                def __enter__(self_inner):
                    return self_inner

                def __exit__(self_inner, *args):
                    return False

                def execute(self_inner, sql, params):
                    self_inner.sql = sql

                def fetchall(self_inner):
                    if "TRIM" in self_inner.sql:
                        return [(4,)]
                    if "COUNT(*)" in self_inner.sql:
                        return [(4,)]
                    return [("RL001", "A-01", "P-1", "150", "150", "50", "瓶")]

            return Cur()

        def close(self):
            return None

    class Py(Conn):
        @staticmethod
        def connect(**kwargs):
            return Conn()

    monkeypatch.setitem(sys.modules, "pymysql", Py())
    assert mod.main(["--json"]) == 0
    payload = capsys.readouterr().out
    assert '"mismatchTotal": 4' in payload
    assert '"suspectRatio": 1.0' in payload
