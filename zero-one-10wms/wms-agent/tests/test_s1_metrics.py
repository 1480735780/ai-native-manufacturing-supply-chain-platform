"""每日 12 项 KPI 纯函数口径测试（§4.3）。"""

from __future__ import annotations

from datetime import date

import pytest

from app.s1 import metrics

DAY = date(2026, 11, 30)


def _kpis(**kwargs) -> dict[str, metrics.Kpi]:
    return metrics.evaluate_day(
        DAY, "W01", counts=metrics.DayCounts(**kwargs)
    ).kpis


def test_all_twelve_keys_are_present_and_ordered() -> None:
    daily = metrics.evaluate_day(DAY, "W01", counts=metrics.DayCounts())
    assert tuple(daily.kpis) == metrics.KPI_KEYS
    assert len(daily.kpis) == 12
    payload = daily.metrics_payload()
    assert set(payload) == set(metrics.KPI_KEYS)
    for key, item in payload.items():
        assert item["status"] in {
            metrics.STATUS_OK,
            metrics.STATUS_INSUFFICIENT,
            metrics.STATUS_INSUFFICIENT_CONTROL,
            metrics.STATUS_UNMEASURED,
        }, key
        assert item["target"] == metrics.TARGETS[key]


def test_soft_heartbeat_is_unmeasured_without_false_positive_marks() -> None:
    kpi = _kpis(red_light_cards=40)["soft_heartbeat_fp_rate"]
    assert kpi.status == metrics.STATUS_UNMEASURED
    assert "误报核销" in (kpi.reason or "")


def test_soft_heartbeat_needs_monthly_sample() -> None:
    kpi = _kpis(red_light_cards=12, false_positive_marks=1)["soft_heartbeat_fp_rate"]
    assert kpi.status == metrics.STATUS_INSUFFICIENT
    assert kpi.value == pytest.approx(1 / 12, abs=1e-6)


def test_soft_heartbeat_ok_when_enough_cards() -> None:
    kpi = _kpis(red_light_cards=40, false_positive_marks=2)["soft_heartbeat_fp_rate"]
    assert kpi.status == metrics.STATUS_OK
    assert kpi.value == pytest.approx(0.05)


def test_decision_adoption_rate_and_empty_day() -> None:
    ok = _kpis(approve_events=7, reject_events=3)["decision_adoption_rate"]
    assert ok.status == metrics.STATUS_OK
    assert ok.value == pytest.approx(0.7)
    empty = _kpis(approve_events=0, reject_events=0)["decision_adoption_rate"]
    assert empty.status == metrics.STATUS_INSUFFICIENT
    assert empty.value is None


def test_cooldown_repeat_rate() -> None:
    ok = _kpis(cooldown_windows=10, cooldown_repeats=0)["cooldown_repeat_rate"]
    assert ok.status == metrics.STATUS_OK
    assert ok.value == 0
    none = _kpis(cooldown_windows=0, cooldown_repeats=0)["cooldown_repeat_rate"]
    assert none.status == metrics.STATUS_INSUFFICIENT


def test_p0_latencies_use_mean_of_samples() -> None:
    kpis = _kpis(p0_mtta_samples=[120.0, 180.0], p0_mttr_samples=[900.0])
    assert kpis["p0_mtta_sec"].value == 150.0
    assert kpis["p0_mttr_sec"].value == 900.0
    empty = _kpis()["p0_mtta_sec"]
    assert empty.status == metrics.STATUS_INSUFFICIENT


def test_net_heal_needs_control_sample() -> None:
    kpi = _kpis(control_cohorts={"SIMPLE": (20, 15, 5, 2)})["net_heal_rate"]
    assert kpi.status == metrics.STATUS_INSUFFICIENT_CONTROL
    assert "5" in (kpi.reason or "")


def test_net_heal_is_weighted_difference() -> None:
    kpi = _kpis(
        control_cohorts={"SIMPLE": (20, 16, 20, 10), "COMPLEX": (20, 10, 20, 4)}
    )["net_heal_rate"]
    assert kpi.status == metrics.STATUS_OK
    payload = kpi.value
    assert isinstance(payload, dict)
    # SIMPLE: 0.5*(0.8-0.5)=0.15；COMPLEX: 0.5*(0.5-0.2)=0.15 → 0.30
    assert payload["netHealRate"] == pytest.approx(0.30, rel=1e-6)
    assert set(payload["cohorts"]) == {"SIMPLE", "COMPLEX"}


def test_damping_is_unmeasured_until_verdicts_are_persisted() -> None:
    kpi = _kpis()["damping_and_oscillation"]
    assert kpi.status == metrics.STATUS_UNMEASURED
    assert "未落库" in (kpi.reason or "")


def test_r3_fallback_ratio() -> None:
    ok = _kpis(r3_cards=100, fallback_cards=2)["r3_timeout_fallback_ratio"]
    assert ok.status == metrics.STATUS_OK
    assert ok.value == pytest.approx(0.02)
    none = _kpis(r3_cards=0, fallback_cards=0)["r3_timeout_fallback_ratio"]
    assert none.status == metrics.STATUS_INSUFFICIENT


def test_verify_fail_ratio() -> None:
    ok = _kpis(verifying_cards=20, escalated_relapse_cards=3)["verify_fail_ratio"]
    assert ok.status == metrics.STATUS_OK
    assert ok.value == pytest.approx(0.15)
    none = _kpis(verifying_cards=0, escalated_relapse_cards=0)["verify_fail_ratio"]
    assert none.status == metrics.STATUS_INSUFFICIENT


def test_m2_dependent_kpis_are_unmeasured_with_reason() -> None:
    kpis = _kpis()
    assert kpis["reservation_pair"].status == metrics.STATUS_UNMEASURED
    assert "M2" in (kpis["reservation_pair"].reason or "")
    assert kpis["expiry_health"].status == metrics.STATUS_UNMEASURED
    assert kpis["penalty_per_10k_orders"].status == metrics.STATUS_UNMEASURED


def test_penalty_per_10k_orders_with_reject_breakdown() -> None:
    kpi = _kpis(
        penalty_total=1000.0,
        orders_total=20000,
        reject_categories={"SEVERE_PROTECTION": 2, "DATA_ERROR": 1},
    )["penalty_per_10k_orders"]
    assert kpi.status == metrics.STATUS_OK
    assert isinstance(kpi.value, dict)
    assert kpi.value["per10kOrders"] == pytest.approx(500.0)
    assert kpi.value["rejectCategories"] == {"DATA_ERROR": 1, "SEVERE_PROTECTION": 2}
    empty = _kpis(penalty_total=0.0, orders_total=0)["penalty_per_10k_orders"]
    assert empty.status == metrics.STATUS_INSUFFICIENT


def test_daily_metrics_rejects_missing_or_unknown_keys() -> None:
    daily = metrics.evaluate_day(DAY, "W01", counts=metrics.DayCounts())
    with pytest.raises(metrics.MetricsError):
        metrics.DailyMetrics(
            metric_date=DAY,
            warehouse="W01",
            timezone="Asia/Shanghai",
            kpis={key: daily.kpis[key] for key in metrics.KPI_KEYS[:-1]},
        )
    extra = dict(daily.kpis)
    extra["unknown_kpi"] = metrics.Kpi(1, metrics.STATUS_OK, "x")
    with pytest.raises(metrics.MetricsError):
        metrics.DailyMetrics(
            metric_date=DAY, warehouse="W01", timezone="Asia/Shanghai", kpis=extra
        )


def test_summarize_day_counts_statuses() -> None:
    daily = metrics.evaluate_day(DAY, "W01", counts=metrics.DayCounts())
    summary = metrics.summarize_day(daily)
    assert summary["metricDate"] == "2026-11-30"
    assert summary["unmeasured"] >= 1
    assert summary["measured"] + summary["unmeasured"] + summary["insufficient"] == 12
