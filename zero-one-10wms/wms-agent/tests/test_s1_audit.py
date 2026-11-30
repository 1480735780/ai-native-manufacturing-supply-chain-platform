"""TBD-3 抽检协议纯函数测试：抽样可复算、双人复核、达标与影子窗口判定。"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone
from decimal import Decimal

import pytest

from app.s1 import audit

NOW = datetime(2026, 11, 30, 1, 0, tzinfo=timezone.utc)


def _candidate(
    *,
    channel: str = audit.CHANNEL_JD,
    level: str = "high",
    card_type: str | None = None,
    key: str | None = None,
    severity: str = audit.SEVERITY_NORMAL,
) -> audit.AuditCandidate:
    return audit.AuditCandidate(
        entity_key=key or f"{channel}-{level}-{card_type}-{id(object())}",
        channel=channel,
        channel_source="CONFIG_MAP",
        predicted_level=level,
        card_type=card_type,
        observed_at=NOW,
        severity=severity,
    )


def _sample(verdict: str, *, high_gate: bool = False, predicted: str = "high", consensus: str | None = None) -> dict:
    return {
        "verdict": verdict,
        "is_high_gate": high_gate,
        "predicted_level": predicted,
        "consensus_level": consensus,
        "observed_at": NOW,
    }


def test_stratum_key_covers_channel_level_and_card_type() -> None:
    assert audit.stratum_of("JD", "high", None) == "JD:high:NONE"
    assert audit.stratum_of("TMALL", "low", "LOW_TRUST_CHECK") == "TMALL:low:LOW_TRUST_CHECK"


def test_candidate_rejects_unknown_channel_and_level() -> None:
    with pytest.raises(audit.AuditError):
        _candidate(channel="PDD")
    with pytest.raises(audit.AuditError):
        _candidate(level="critical")


def test_missing_entity_key_is_rejected() -> None:
    with pytest.raises(audit.AuditError):
        audit.AuditCandidate(
            entity_key="",
            channel=audit.CHANNEL_JD,
            channel_source="CONFIG_MAP",
            predicted_level="high",
            card_type=None,
            observed_at=NOW,
        )


def test_high_gate_is_derived_from_card_type_or_low_level() -> None:
    assert _candidate(card_type="LOW_TRUST_CHECK").is_high_gate is True
    assert _candidate(level="low").is_high_gate is True
    assert _candidate(level="high").is_high_gate is False


def test_sampling_is_deterministic_for_same_seed() -> None:
    pool = [
        _candidate(key=f"LOT-{index:03d}", level="high" if index % 2 else "low")
        for index in range(60)
    ]
    first, stats_a = audit.stratified_sample(pool, target=20, seed=42)
    second, stats_b = audit.stratified_sample(pool, target=20, seed=42)
    assert [item.candidate.entity_key for item in first] == [
        item.candidate.entity_key for item in second
    ]
    assert stats_a.selected == stats_b.selected == 20
    other, _ = audit.stratified_sample(pool, target=20, seed=43)
    assert [item.candidate.entity_key for item in other] != [
        item.candidate.entity_key for item in first
    ]


def test_every_stratum_gets_at_least_one_sample() -> None:
    pool = [
        _candidate(channel="JD", level="high", key="A-1"),
        _candidate(channel="JD", level="low", key="A-2"),
        _candidate(channel="TMALL", level="medium", key="B-1"),
        _candidate(channel="OTHER", level="unknown", key="C-1"),
        _candidate(channel="OTHER", level="high", key="C-2"),
    ]
    samples, stats = audit.stratified_sample(pool, target=5, seed=7)
    strata = {item.stratum for item in samples}
    assert strata == {
        "JD:high:NONE",
        "JD:low:NONE",
        "TMALL:medium:NONE",
        "OTHER:high:NONE",
        "OTHER:unknown:NONE",
    }
    assert stats.selected == 5


def test_sampling_top_up_keeps_strict_channel_floor() -> None:
    pool = [_candidate(channel="JD", level="high", key=f"JD-{i:03d}") for i in range(100)]
    pool += [
        _candidate(channel="OTHER", level="high", key=f"OT-{i:03d}")
        for i in range(300)
    ]
    samples, stats = audit.stratified_sample(
        pool, target=40, seed=11, channel_floor=Decimal("0.40")
    )
    strict = sum(1 for item in samples if item.candidate.channel in audit.STRICT_CHANNEL_GROUP)
    assert strict >= 16
    assert stats.floor_met is True


def test_sampling_falls_back_to_full_high_gate_review_when_strict_pool_is_small() -> None:
    """高门槛真实单不足 80 时按小样本兜底：高门槛全量复核，其余由非高门槛补足。

    TBD-3 口径（2026-11-30 用户裁定）：配比未达要如实记 floorMet=false，
    但不能因为高门槛池小就把整个协议卡死。
    """
    pool = [_candidate(channel="JD", level="high", key=f"JD-{i:02d}") for i in range(10)]
    pool += [
        _candidate(channel="OTHER", level="high", key=f"OT-{i:03d}")
        for i in range(290)
    ]
    samples, stats = audit.stratified_sample(
        pool, target=200, seed=5, channel_floor=Decimal("0.40")
    )
    strict = sum(1 for item in samples if item.candidate.channel in audit.STRICT_CHANNEL_GROUP)
    assert strict == 10
    assert len(samples) == 200
    assert stats.fallback_used is True
    assert stats.floor_met is False
    assert "高门槛渠道样本不足" in stats.fallback_reason
    assert "小样本兜底" in stats.fallback_reason


def test_sampling_refuses_short_pool_instead_of_degrading_protocol() -> None:
    """TBD-3 是 200 单协议：池子不够就必须拒绝，而不是悄悄抽 5 单交差。"""

    pool = [_candidate(key=f"LOT-{i}") for i in range(5)]
    with pytest.raises(audit.AuditError, match="候选不足"):
        audit.stratified_sample(pool, target=200, seed=1)


def test_sampling_refuses_when_strata_exceed_target() -> None:
    """每层保底 1 个，层数超过目标就会超选；宁可报错也不超选。"""

    pool = [
        _candidate(key=f"JD-{i}", channel="JD", level="high", card_type=f"CARD-{i}")
        for i in range(5)
    ]
    with pytest.raises(audit.AuditError, match="分层数 5 超过目标 2 单"):
        audit.stratified_sample(pool, target=2, seed=1)


def test_empty_pool_is_rejected() -> None:
    with pytest.raises(audit.AuditError, match="候选集为空"):
        audit.stratified_sample([], target=10, seed=1)


def test_two_reviewers_must_differ_and_verdict_follows_consensus() -> None:
    sample = {"predicted_level": "high", "reviewer_a": None, "reviewer_b": None}
    updates = audit.apply_review(sample, "alice", "high")
    assert updates == {"reviewer_a": "alice", "reviewer_a_level": "high"}
    sample.update(updates)

    with pytest.raises(audit.AuditError, match="不同的人"):
        audit.apply_review(sample, "alice", "high")

    updates = audit.apply_review(sample, "bob", "high")
    assert updates["verdict"] == audit.VERDICT_MATCH
    assert updates["consensus_level"] == "high"
    sample.update(updates)

    updates = audit.apply_review(
        {
            "predicted_level": "high",
            "reviewer_a": "alice",
            "reviewer_a_level": "low",
            "reviewer_b": None,
        },
        "bob",
        "low",
    )
    assert updates["verdict"] == audit.VERDICT_MISMATCH


def test_disagreeing_reviewers_require_adjudication() -> None:
    sample = {
        "predicted_level": "high",
        "reviewer_a": "alice",
        "reviewer_a_level": "high",
        "reviewer_b": None,
    }
    updates = audit.apply_review(sample, "bob", "medium")
    assert updates["verdict"] == audit.VERDICT_CONFLICT
    assert updates["consensus_level"] is None
    sample.update(updates)

    resolved = audit.apply_adjudication(sample, "carol", "medium")
    assert resolved["verdict"] == audit.VERDICT_MISMATCH
    assert resolved["consensus_level"] == "medium"

    with pytest.raises(audit.AuditError, match="不同"):
        audit.apply_adjudication(sample, "alice", "high")


def test_adjudication_requires_conflict_state() -> None:
    with pytest.raises(audit.AuditError, match="不一致"):
        audit.apply_adjudication({"predicted_level": "high", "verdict": audit.VERDICT_MATCH}, "carol", "high")


def test_summary_is_insufficient_below_target() -> None:
    samples = [_sample(audit.VERDICT_MATCH) for _ in range(10)]
    summary = audit.summarize(samples, target=200)
    assert summary.status == audit.STATUS_INSUFFICIENT
    assert summary.accuracy == Decimal("1")


def test_summary_marks_ok_when_all_gates_pass() -> None:
    samples = [_sample(audit.VERDICT_MATCH, high_gate=index < 100) for index in range(199)]
    samples.append(_sample(audit.VERDICT_MISMATCH, high_gate=False))
    summary = audit.summarize(samples, target=200)
    assert summary.reviewed == 200
    assert summary.accuracy == Decimal("0.995")
    assert summary.high_gate_accuracy == Decimal("1")
    assert summary.status == audit.STATUS_OK
    assert summary.reasons == ()


def test_summary_fails_on_accuracy_below_floor() -> None:
    samples = [_sample(audit.VERDICT_MATCH) for _ in range(190)]
    samples += [_sample(audit.VERDICT_MISMATCH) for _ in range(10)]
    summary = audit.summarize(samples, target=200)
    assert summary.status == audit.STATUS_FAIL
    assert any("总准确率" in reason for reason in summary.reasons)


def test_summary_fails_on_high_gate_below_floor() -> None:
    samples = [_sample(audit.VERDICT_MATCH) for _ in range(198)]
    samples.append(_sample(audit.VERDICT_MISMATCH, high_gate=True))
    samples.append(_sample(audit.VERDICT_MATCH, high_gate=True))
    summary = audit.summarize(samples, target=200)
    assert summary.high_gate_total == 2
    assert summary.high_gate_accuracy == Decimal("0.5")
    assert any("高门槛" in reason for reason in summary.reasons)


def test_summary_fails_on_conflict_and_severe_miss() -> None:
    conflict = audit.summarize([_sample(audit.VERDICT_CONFLICT)], target=1)
    assert conflict.status == audit.STATUS_FAIL
    assert any("仲裁" in reason for reason in conflict.reasons)

    missed = audit.summarize(
        [_sample(audit.VERDICT_MISMATCH, predicted="high", consensus="low")], target=1
    )
    assert missed.severe_miss == 1
    assert any("严重漏保护" in reason for reason in missed.reasons)


def test_shadow_window_requires_seven_consecutive_days() -> None:
    start = date(2026, 11, 20)
    days = [audit.ShadowDay(day=start + timedelta(days=offset), reviewed=10, severe_miss=0) for offset in range(7)]
    verdict = audit.shadow_window(days, days=7)
    assert verdict.status == audit.STATUS_OK
    assert verdict.observed_days == 7

    assert audit.shadow_window(days[:6], days=7).status == audit.STATUS_INSUFFICIENT
    gapped = days[:3] + days[4:]
    assert audit.shadow_window(gapped, days=7).status == audit.STATUS_INSUFFICIENT


def test_shadow_window_fails_on_severe_miss_or_empty_review() -> None:
    start = date(2026, 11, 20)
    days = [audit.ShadowDay(day=start + timedelta(days=offset), reviewed=10, severe_miss=0) for offset in range(7)]
    days[3] = audit.ShadowDay(day=days[3].day, reviewed=10, severe_miss=1)
    verdict = audit.shadow_window(days, days=7)
    assert verdict.status == audit.STATUS_FAIL
    assert any("严重漏保护" in reason for reason in verdict.reasons)

    idle = [audit.ShadowDay(day=start + timedelta(days=offset), reviewed=0, severe_miss=0) for offset in range(7)]
    assert audit.shadow_window(idle, days=7).status == audit.STATUS_INSUFFICIENT


def test_channel_of_marks_unknown_source_instead_of_guessing() -> None:
    assert audit.channel_of("1250", {"1250": "jd"}) == (audit.CHANNEL_JD, "CONFIG_MAP")
    assert audit.channel_of("9999", {"1250": "JD"}) == (audit.CHANNEL_OTHER, "UNKNOWN_SOURCE")
    assert audit.channel_of(None, {"1250": "JD"}) == (audit.CHANNEL_OTHER, "UNKNOWN_SOURCE")


def test_build_candidates_maps_lot_trust_and_findings() -> None:
    class Lot:
        lot_id = "LOT-1"
        cus_code = "1250"
        trust_level = "low"
        expires_at = NOW
        produced_on = date(2025, 6, 1)

    class Finding:
        card_type = "LOW_TRUST_CHECK"
        lot = Lot()

    candidates = audit.build_candidates(
        [Lot()], channel_map={"1250": "JD"}, findings=[Finding()]
    )
    assert len(candidates) == 1
    candidate = candidates[0]
    assert candidate.channel == audit.CHANNEL_JD
    assert candidate.predicted_level == "low"
    assert candidate.card_type == "LOW_TRUST_CHECK"
    assert candidate.severity == audit.SEVERITY_HIGH_GATE
    assert candidate.is_high_gate is True


def test_group_daily_buckets_reviews_and_severe_miss() -> None:
    yesterday = NOW - timedelta(days=1)
    samples = [
        {**_sample(audit.VERDICT_MATCH), "observed_at": NOW},
        {**_sample(audit.VERDICT_MISMATCH, predicted="high", consensus="low"), "observed_at": NOW},
        {**_sample(audit.VERDICT_PENDING), "observed_at": yesterday},
    ]
    days = audit.group_daily(samples)
    assert days[0].day == yesterday.date()
    assert days[0].reviewed == 0
    assert days[1].reviewed == 2
    assert days[1].severe_miss == 1
