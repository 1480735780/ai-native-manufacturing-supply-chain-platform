"""TBD-1 退出证据评估器（纯函数）用例。"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from decimal import Decimal

import pytest

from app.s1 import backtest

BASE = datetime(2026, 11, 1, 8, 0, tzinfo=timezone.utc)


def row(
    *,
    bucket: str = "NORMAL",
    predicted: float | None = 100.0,
    actual: float | None = 110.0,
    day: int = 0,
    peak: bool = False,
    source: str = "EXPLICIT_SCAN",
) -> dict:
    return {
        "complexity_bucket": bucket,
        "predicted_duration_sec": predicted,
        "actual_duration_sec": actual,
        "is_peak_day": peak,
        "start_source": source,
        "occurred_at": BASE + timedelta(days=day),
    }


def healthy_rows(per_bucket: int = 120) -> list[dict]:
    """15 天跨度、3 桶各 120 条、80% 显式扫描、2 个峰值日、MAPE≈0.1。"""
    rows: list[dict] = []
    for bucket in backtest.BUCKETS:
        for i in range(per_bucket):
            rows.append(
                row(
                    bucket=bucket,
                    actual=100.0 + i,
                    predicted=(100.0 + i) * 1.1,
                    day=i % 15,
                    peak=i < 5,
                    source="EXPLICIT_SCAN" if i % 5 else "MANUAL",
                )
            )
    return rows


def test_empty_samples_promises_nothing() -> None:
    evidence = backtest.evaluate_exit_evidence([], warehouse="W01")
    assert evidence.status == backtest.STATUS_INSUFFICIENT
    assert evidence.samples == 0
    assert evidence.explicit_scan_ratio is None
    assert any("没有带预测与实际时长的样本" in reason for reason in evidence.reasons)
    assert {check.name for check in evidence.checks} >= {
        "explicit_scan_ratio",
        "observation_span",
        "peak_days",
        "bucket_samples:SIMPLE",
        "bucket_samples:NORMAL",
        "bucket_samples:COMPLEX",
    }


def test_healthy_sample_set_passes() -> None:
    evidence = backtest.evaluate_exit_evidence(healthy_rows(), warehouse="W01")
    assert evidence.status == backtest.STATUS_OK, evidence.reasons
    assert evidence.samples == 360
    assert evidence.span_days == 15
    assert evidence.peak_days == 5  # i < 5 命中 day 0..4，共 5 个峰值日
    assert evidence.explicit_scan_ratio == Decimal("0.8")
    assert all(stat.samples == 120 for stat in evidence.buckets)
    assert all(stat.mape is not None and stat.mape < backtest.MAX_MAPE for stat in evidence.buckets)


def test_mape_over_threshold_fails() -> None:
    rows = [row(actual=100.0, predicted=300.0, day=i % 15) for i in range(360)]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.status == backtest.STATUS_FAIL
    assert any("MAPE" in reason for reason in evidence.reasons)


def test_short_span_is_insufficient() -> None:
    rows = [row(day=i % 3) for i in range(400)]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.status == backtest.STATUS_INSUFFICIENT
    assert any("观测跨度" in reason for reason in evidence.reasons)


def test_single_peak_day_is_insufficient() -> None:
    rows = [row(day=i % 15, peak=(i % 15) == 0) for i in range(400)]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.status == backtest.STATUS_INSUFFICIENT
    assert any("峰值日" in reason for reason in evidence.reasons)


def test_low_explicit_scan_ratio_fails() -> None:
    rows = [row(day=i % 15, source="MANUAL") for i in range(400)]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.status == backtest.STATUS_FAIL
    assert any("显式扫描占比" in reason for reason in evidence.reasons)


def test_bucket_samples_below_floor_is_insufficient() -> None:
    rows = [row(bucket="SIMPLE", day=i % 15) for i in range(120)]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.status == backtest.STATUS_INSUFFICIENT
    assert any("NORMAL 桶样本 0 < 100" in reason for reason in evidence.reasons)
    simple = next(stat for stat in evidence.buckets if stat.bucket == "SIMPLE")
    assert simple.samples == 120


def test_rows_without_measurement_are_ignored() -> None:
    rows = [row(actual=None), row(predicted=None), row(actual=0.0), row()]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    normal = next(stat for stat in evidence.buckets if stat.bucket == "NORMAL")
    assert normal.samples == 1
    assert evidence.explicit_scan_ratio == Decimal("1")


def test_unknown_bucket_is_ignored() -> None:
    rows = [row(bucket="SUPER-COMPLEX"), row(bucket="normal")]
    evidence = backtest.evaluate_exit_evidence(rows, warehouse="W01")
    assert evidence.samples == 2
    assert {stat.samples for stat in evidence.buckets} == {0, 1}


def test_invalid_inputs_are_rejected() -> None:
    with pytest.raises(backtest.BacktestError, match="warehouse 不能为空"):
        backtest.evaluate_exit_evidence([], warehouse="")
    with pytest.raises(backtest.BacktestError, match="阈值必须为正整数"):
        backtest.evaluate_exit_evidence([], warehouse="W01", min_bucket_samples=0)
    with pytest.raises(backtest.BacktestError, match="explicit_scan_ratio 阈值必须在 0~1 之间"):
        backtest.evaluate_exit_evidence([], warehouse="W01", min_explicit_ratio=Decimal("1.5"))
    with pytest.raises(backtest.BacktestError, match="MAPE 阈值必须为正"):
        backtest.evaluate_exit_evidence([], warehouse="W01", max_mape=Decimal("0"))


def test_row_without_occurred_at_is_rejected() -> None:
    broken = row()
    broken.pop("occurred_at")
    with pytest.raises(backtest.BacktestError, match="回测样本缺少 occurred_at"):
        backtest.evaluate_exit_evidence([broken], warehouse="W01")


def test_payload_is_camel_case() -> None:
    payload = backtest.evaluate_exit_evidence(healthy_rows(5), warehouse="W01").as_dict()
    assert set(payload) == {
        "warehouse",
        "status",
        "samples",
        "spanDays",
        "peakDays",
        "explicitScanRatio",
        "buckets",
        "checks",
        "reasons",
    }
    assert set(payload["buckets"][0]) == {"bucket", "samples", "mape"}
    assert set(payload["checks"][0]) == {"name", "status", "actual", "threshold", "detail"}
