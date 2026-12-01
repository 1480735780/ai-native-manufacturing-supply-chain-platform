"""降级总闸（§4.1 滞回）纯函数用例。"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from app.s1 import guard

BASE = datetime(2026, 11, 30, 3, 0, tzinfo=timezone.utc)


def _series(values: list[tuple[int, int]], *, start: datetime = BASE):
    """values = [(alerts, backlog), …]，按分钟连续排列。"""

    return [
        guard.MinuteSample(minute=start + timedelta(minutes=index), alerts=alerts, backlog=backlog)
        for index, (alerts, backlog) in enumerate(values)
    ]


def test_single_over_limit_minute_does_not_trip() -> None:
    samples = _series([(5, 10), (31, 10)])
    decision = guard.evaluate_guard(samples, current_degraded=False)
    assert decision.degraded is False
    assert decision.tripped is False
    assert decision.trip_run == 1


def test_two_consecutive_over_limit_minutes_trip() -> None:
    samples = _series([(5, 10), (31, 10), (40, 10)])
    decision = guard.evaluate_guard(samples, current_degraded=False)
    assert decision.degraded is True
    assert decision.tripped is True
    assert "连续 2 分钟越限" in (decision.reason or "")


def test_backlog_alone_can_trip_the_guard() -> None:
    samples = _series([(1, 101), (1, 150)])
    decision = guard.evaluate_guard(samples, current_degraded=False)
    assert decision.degraded is True
    assert "队列" in (decision.reason or "")


def test_gap_in_samples_breaks_the_run() -> None:
    samples = [
        guard.MinuteSample(minute=BASE, alerts=40, backlog=10),
        # 缺 BASE+1，直接跳到 +2：断档前的越限不能算作「连续」。
        guard.MinuteSample(minute=BASE + timedelta(minutes=2), alerts=40, backlog=10),
    ]
    decision = guard.evaluate_guard(samples, current_degraded=False)
    assert decision.degraded is False
    assert decision.trip_run == 1


def test_degraded_needs_ten_consecutive_recover_minutes() -> None:
    nine = _series([(1, 5)] * 9)
    decision = guard.evaluate_guard(nine, current_degraded=True, current_reason="过载")
    assert decision.degraded is True
    assert decision.recovered is False
    assert "已连续 9/10 分钟回落" in (decision.reason or "")

    ten = _series([(1, 5)] * 10)
    recovered = guard.evaluate_guard(ten, current_degraded=True, current_reason="过载")
    assert recovered.degraded is False
    assert recovered.recovered is True
    assert recovered.reason is None


def test_degraded_with_high_alerts_does_not_recover() -> None:
    samples = _series([(1, 5)] * 8 + [(31, 5)] * 2)
    decision = guard.evaluate_guard(samples, current_degraded=True, current_reason="过载")
    assert decision.degraded is True
    assert decision.recovered is False
    assert decision.recover_run == 0


def test_thresholds_must_point_in_the_hysteresis_direction() -> None:
    with pytest.raises(guard.GuardError, match="滞回方向反了"):
        guard.GuardThresholds(alert_rate_per_minute=10, recover_rate_per_minute=30)
    with pytest.raises(guard.GuardError, match="恢复队列阈值"):
        guard.GuardThresholds(queue_backlog=50, recover_queue_backlog=100)


def test_thresholds_read_from_guard_row() -> None:
    thresholds = guard.GuardThresholds.from_guard_row(
        {
            "alert_rate_threshold": 5,
            "queue_backlog_threshold": 6,
            "recover_rate_threshold": 2,
            "recover_backlog_threshold": 3,
            "recover_hold_minutes": 4,
        }
    )
    assert thresholds.as_dict() == {
        "alertRatePerMinute": 5,
        "queueBacklog": 6,
        "recoverRatePerMinute": 2,
        "recoverQueueBacklog": 3,
        "tripMinutes": 2,
        "recoverHoldMinutes": 4,
    }
    assert guard.GuardThresholds.from_guard_row(None).alert_rate_per_minute == 30


def test_build_samples_fills_missing_minutes_with_zero() -> None:
    floor = BASE + timedelta(minutes=4)
    samples = guard.build_samples(
        now=floor + timedelta(seconds=42),
        minutes=5,
        alert_rows={floor: 3, BASE: 7},
        backlog=12,
    )
    assert [item.minute for item in samples] == [
        BASE + timedelta(minutes=offset) for offset in range(5)
    ]
    assert [item.alerts for item in samples] == [7, 0, 0, 0, 3]
    assert {item.backlog for item in samples} == {12}


def test_minute_sample_rejects_naive_and_negative() -> None:
    with pytest.raises(guard.GuardError, match="必须带时区"):
        guard.MinuteSample(minute=datetime(2026, 11, 30), alerts=0, backlog=0)
    with pytest.raises(guard.GuardError, match="不能为负"):
        guard.MinuteSample(minute=BASE, alerts=-1, backlog=0)


def test_empty_samples_keep_current_state() -> None:
    decision = guard.evaluate_guard([], current_degraded=True, current_reason="过载")
    assert decision.degraded is True
    assert decision.samples == 0

    fresh = guard.evaluate_guard([], current_degraded=False)
    assert fresh.degraded is False


def test_recover_progress_reason_does_not_accumulate() -> None:
    now = datetime(2026, 11, 30, 3, 30, tzinfo=timezone.utc)
    samples = tuple(
        guard.MinuteSample(minute=now - timedelta(minutes=offset), alerts=0, backlog=0)
        for offset in (2, 1, 0)
    )

    first = guard.evaluate_guard(samples, current_degraded=True, current_reason="过载")
    second = guard.evaluate_guard(samples, current_degraded=True, current_reason=first.reason)

    assert first.reason == "过载；已连续 3/10 分钟回落"
    assert second.reason == first.reason  # 进度尾巴每拍重算，不许叠加
