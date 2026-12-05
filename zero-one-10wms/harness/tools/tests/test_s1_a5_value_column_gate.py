"""`s1_a5_value_column_gate.py` 的离线用例（不连库）。"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

import pytest

MODULE_NAME = "s1_a5_value_column_gate"
MODULE_PATH = Path(__file__).resolve().parents[1] / "s1_a5_value_column_gate.py"


def _load() -> object:
    spec = importlib.util.spec_from_file_location(MODULE_NAME, MODULE_PATH)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[MODULE_NAME] = module
    spec.loader.exec_module(module)
    return module


gate = _load()


class FakeRunner:
    def __init__(self, column_type: str | None, total: int = 3, nulls: int = 0, boom: bool = False):
        self._type = column_type
        self._total = total
        self._nulls = nulls
        self._boom = boom
        self.calls: list[str] = []

    def column_type(self, table: str, column: str) -> str | None:
        self.calls.append("column_type")
        if self._boom:
            raise RuntimeError("boom")
        return self._type

    def count_rows(self, table: str, column: str) -> tuple[int, int]:
        self.calls.append("count_rows")
        return self._total, self._nulls


def test_missing_column_is_blocked_not_failed() -> None:
    findings = gate.evaluate(column_type=None, total_rows=0, null_rows=0)

    assert gate.verdict(findings) == gate.BLOCKED
    assert gate.exit_code(findings) == gate.EXIT_BLOCKED
    assert any("仍不存在" in item.detail for item in findings)


def test_numeric_column_fully_filled_passes() -> None:
    findings = gate.evaluate(column_type="decimal(18,6)", total_rows=3, null_rows=0)

    assert gate.verdict(findings) == gate.PASS
    assert gate.exit_code(findings) == gate.EXIT_OK


def test_non_numeric_column_fails() -> None:
    findings = gate.evaluate(column_type="varchar(32)", total_rows=3, null_rows=0)

    assert gate.verdict(findings) == gate.FAIL
    assert gate.exit_code(findings) == gate.EXIT_FAIL
    assert any("DECIMAL" in item.detail for item in findings)


def test_nulls_fail_because_ledger_would_read_zero() -> None:
    findings = gate.evaluate(column_type="decimal(18,6)", total_rows=4, null_rows=1)

    assert gate.verdict(findings) == gate.FAIL
    assert gate.exit_code(findings) == gate.EXIT_FAIL
    assert any("低于门限" in item.detail for item in findings)


def test_zero_rows_is_blocked_because_no_denominator() -> None:
    findings = gate.evaluate(column_type="decimal(18,6)", total_rows=0, null_rows=0)

    assert gate.verdict(findings) == gate.BLOCKED
    assert any(item.code == "a5.data.denominator" for item in findings)


def test_run_short_circuits_row_count_when_column_missing() -> None:
    runner = FakeRunner(column_type=None)
    code = gate.run(runner, min_fill=1.0)

    assert code == gate.EXIT_BLOCKED
    assert runner.calls == ["column_type"]


def test_run_returns_connection_code_on_error(capsys: pytest.CaptureFixture[str]) -> None:
    code = gate.run(FakeRunner(column_type="decimal(18,6)", boom=True), min_fill=1.0)

    assert code == gate.EXIT_CONNECTION
    assert "连接/查询失败" in capsys.readouterr().err


def test_min_fill_is_configurable() -> None:
    runner = FakeRunner(column_type="decimal(18,6)", total=4, nulls=1)
    code = gate.run(runner, min_fill=0.75)

    assert code == gate.EXIT_OK
