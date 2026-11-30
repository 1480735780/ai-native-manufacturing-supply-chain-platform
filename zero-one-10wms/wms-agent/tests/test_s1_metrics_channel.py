"""渠道映射观测（F-037）：抽检留痕如何进每日 rollup 的纯函数断言。

设计文档 §4.3 的 12 项 KPI 由 V018 的 CHECK 固定，观测指标不能挤进去，
只能放在 ``metrics["observations"]``；本文件锁死这个边界与状态口径。
"""

from __future__ import annotations

from datetime import date

import pytest

from app.s1 import metrics

DAY = date(2026, 11, 30)


def _evaluate(**counts_kwargs):
    return metrics.evaluate_day(DAY, "W01", counts=metrics.DayCounts(**counts_kwargs))


def test_observation_absent_when_counts_not_collected() -> None:
    daily = _evaluate()
    assert "channel_mapping" not in daily.observations
    assert "observations" not in daily.metrics_payload()


def test_observation_reports_ratio_and_sources() -> None:
    daily = _evaluate(
        audit_samples=200,
        audit_batches=2,
        audit_rule_evaluated_samples=150,
        audit_unmapped_samples=20,
        audit_high_gate_samples=80,
        audit_reviewed_samples=200,
    )
    mapping = daily.observations["channel_mapping"]
    assert mapping["samples"] == 200
    assert mapping["batches"] == 2
    assert mapping["unmapped"] == 20
    assert mapping["unknownRatio"] == pytest.approx(0.1)
    assert mapping["ruleEvaluated"] == 150
    # 剩余 50 条走的是旧环境变量降级出来的 P4 规则（CONFIG_MAP）。
    assert mapping["configMapEvaluated"] == 50
    assert mapping["highGateSamples"] == 80
    assert mapping["reviewed"] == 200
    assert mapping["status"] == metrics.STATUS_OK
    assert "reason" not in mapping
    # 观测必须落在 observations 命名空间，不能混进 12 项 KPI。
    payload = daily.metrics_payload()
    assert "channel_mapping" in payload["observations"]
    assert "channel_mapping" not in payload
    assert len([key for key in payload if key in metrics.KPI_KEYS]) == 12


def test_observation_flags_ratio_above_shadow_target() -> None:
    daily = _evaluate(
        audit_samples=10,
        audit_rule_evaluated_samples=2,
        audit_unmapped_samples=5,
    )
    mapping = daily.observations["channel_mapping"]
    assert mapping["unknownRatio"] == pytest.approx(0.5)
    assert mapping["status"] == metrics.STATUS_OK
    assert "高于影子期目标" in mapping["reason"]


def test_observation_is_insufficient_without_samples() -> None:
    daily = _evaluate(audit_samples=0, audit_rule_evaluated_samples=0, audit_unmapped_samples=0)
    mapping = daily.observations["channel_mapping"]
    assert mapping["status"] == metrics.STATUS_INSUFFICIENT
    assert "没有抽检样本" in mapping["reason"]
    assert "unknownRatio" not in mapping


def test_observation_unmeasured_when_rule_trace_missing() -> None:
    # 样本建过，但 attributes 里没有 channelSource（例如历史批次），不能编一个来源。
    daily = _evaluate(
        audit_samples=5,
        audit_rule_evaluated_samples=None,
        audit_unmapped_samples=0,
    )
    mapping = daily.observations["channel_mapping"]
    assert mapping["status"] == metrics.STATUS_UNMEASURED
    assert "留痕" in mapping["reason"]


def test_unknown_observation_key_is_rejected() -> None:
    daily = _evaluate(audit_samples=1)
    with pytest.raises(metrics.MetricsError):
        metrics.DailyMetrics(
            metric_date=DAY,
            warehouse="W01",
            timezone="Asia/Shanghai",
            kpis=daily.kpis,
            observations={"not_a_metric": {"x": 1}},
        )


def test_as_dict_exposes_observations_beside_metrics() -> None:
    daily = _evaluate(audit_samples=4, audit_rule_evaluated_samples=4, audit_unmapped_samples=0)
    payload = daily.as_dict()
    assert payload["observations"]["channel_mapping"]["samples"] == 4
    assert len([key for key in payload["metrics"] if key in metrics.KPI_KEYS]) == 12
