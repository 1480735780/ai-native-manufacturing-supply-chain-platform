"""S1 轴四 dev 影子评估的纯函数契约测试（F-028）。

这些用例锁住 M1b 的边界：**只读影子**。
- 到期提醒只在到期前 24h 窗口内出（已过期批次交给清货提案，不重复刷屏）；
- 低可信批次才出抽检复核卡；**没有来源标记就不判低可信**（不虚构）；
- 影子结论一律不可执行，且带 ``MANUAL_CONSERVATIVE`` / ``DEV_FIXTURE`` 标记；
- 影子路径不产生任何库存写口或外发口的动作建议。
"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone

import pytest

from app.s1.axis4 import (
    CARD_CLEARANCE_PROPOSAL,
    CARD_LOW_TRUST_CHECK,
    CARD_TTL_NOTICE,
    DECISION_MODE_SHADOW,
    EVIDENCE_GRADE_DEV,
    TRUST_LOW,
    Axis4Error,
    ExpiryLot,
    default_team_key,
    evaluate_axis4,
    expiry_instant,
    horizon_summary,
    remaining_days_between,
    shadow_marker,
    shadow_sla_minutes,
)

TZ = timezone(timedelta(hours=8))
NOW = datetime(2026, 11, 29, 9, 0, tzinfo=TZ)


def _lot(
    lot_id: str = "LOT-1",
    *,
    remaining_days: float = 0.0,
    trust_level: str | None = None,
    cus_code: str = "C001",
    location_code: str = "KW-A-01",
    quantity: float = 10.0,
    shelf_life_days: int | None = 360,
) -> ExpiryLot:
    expires_on = date(2026, 11, 29) + timedelta(days=int(remaining_days))
    return ExpiryLot(
        lot_id=lot_id,
        goods_id="G001",
        goods_name="小蓝管",
        cus_code=cus_code,
        location_code=location_code,
        pallet_id="BIN-A01",
        quantity=quantity,
        expires_at=expiry_instant(expires_on, tz=TZ),
        remaining_days=remaining_days,
        produced_on=date(2025, 11, 29),
        shelf_life_days=shelf_life_days,
        trust_level=trust_level,
        source_ref="/stock/expiry-warning/query-all",
    )


def _types(findings) -> list[str]:
    return [finding.card_type for finding in findings]


class TestExpiryWindows:
    def test_ttl_notice_only_inside_24h_window(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=0.0)], now=NOW)
        assert _types(findings) == [CARD_TTL_NOTICE]

    def test_ttl_window_boundary_is_one_day(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=1.0)], now=NOW)
        assert _types(findings) == [CARD_TTL_NOTICE]

    def test_expired_lot_becomes_clearance_not_ttl(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=-3.0)], now=NOW)
        assert _types(findings) == [CARD_CLEARANCE_PROPOSAL]
        assert findings[0].risk_level == "P0"

    def test_expiring_lot_inside_clearance_window(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=3.0)], now=NOW)
        assert _types(findings) == [CARD_CLEARANCE_PROPOSAL]

    def test_lot_outside_windows_produces_nothing(self):
        findings, warnings = evaluate_axis4([_lot(remaining_days=30.0)], now=NOW)
        assert findings == ()
        assert any("无批次落在" in item for item in warnings)

    def test_expired_lot_does_not_also_emit_ttl(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=-0.5)], now=NOW)
        assert CARD_TTL_NOTICE not in _types(findings)


class TestTrustGrading:
    def test_low_trust_lot_emits_check_card(self):
        findings, _ = evaluate_axis4(
            [_lot(remaining_days=30.0, trust_level=TRUST_LOW)], now=NOW
        )
        assert _types(findings) == [CARD_LOW_TRUST_CHECK]
        assert findings[0].owner_role == "s1_ldr"

    def test_unknown_trust_never_emits_check_card(self):
        findings, warnings = evaluate_axis4(
            [_lot(remaining_days=30.0, trust_level=None)], now=NOW
        )
        assert CARD_LOW_TRUST_CHECK not in _types(findings)
        assert any("不做低可信判定" in item for item in warnings)

    def test_low_trust_and_expiry_can_coexist(self):
        findings, _ = evaluate_axis4(
            [_lot(remaining_days=0.0, trust_level=TRUST_LOW)], now=NOW
        )
        assert sorted(_types(findings)) == [CARD_LOW_TRUST_CHECK, CARD_TTL_NOTICE]

    def test_low_trust_trace_does_not_claim_channel_lock(self):
        findings, _ = evaluate_axis4(
            [_lot(remaining_days=30.0, trust_level=TRUST_LOW)], now=NOW
        )
        trace = "\n".join(findings[0].formula_trace)
        assert "不触发底座 A 角落强规则三联" in trace
        assert "LOW_TRUST_TEMP_LOCK 属 M3" in trace


class TestShadowOnlyGuarantees:
    def test_ttl_trace_states_no_release(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=0.0)], now=NOW)
        trace = "\n".join(findings[0].formula_trace)
        assert "只留痕通知" in trace
        assert "TTL_RELEASE" in trace

    def test_clearance_trace_states_no_notice_and_no_amount(self):
        findings, _ = evaluate_axis4([_lot(remaining_days=-2.0)], now=NOW)
        trace = "\n".join(findings[0].formula_trace)
        assert "不自动发货主函" in trace
        assert "影子不出金额" in "\n".join(findings[0].checklist)

    def test_scope_keeps_customer_and_team_for_owner_roles(self):
        findings, _ = evaluate_axis4(
            [_lot(remaining_days=0.0, location_code="KW-A-01")], now=NOW
        )
        scope = findings[0].target_scope
        assert scope["cus_code"] == "C001"
        assert scope["lot_id"] == "LOT-1"
        assert scope["expires_at"]

    def test_low_trust_scope_has_team_key_from_location(self):
        findings, _ = evaluate_axis4(
            [_lot(remaining_days=30.0, trust_level=TRUST_LOW, location_code="KW-A-01")],
            now=NOW,
        )
        assert findings[0].target_scope["team_code"] == "KW-A"

    def test_marker_and_sla_table(self):
        marker = shadow_marker(None)  # type: ignore[arg-type]
        assert marker["decisionMode"] == DECISION_MODE_SHADOW
        assert marker["evidenceGrade"] == EVIDENCE_GRADE_DEV
        assert marker["productionEvidence"] == "false"
        assert shadow_sla_minutes(CARD_LOW_TRUST_CHECK) == (240, 240)
        assert shadow_sla_minutes(CARD_CLEARANCE_PROPOSAL) == (1440, 1440)
        assert shadow_sla_minutes(CARD_TTL_NOTICE) == (0, 0)
        with pytest.raises(Axis4Error):
            shadow_sla_minutes("UNKNOWN")


class TestHelpers:
    def test_default_team_key(self):
        assert default_team_key("KW-A-01") == "KW-A"
        assert default_team_key("KW-A") == "KW-A"
        assert default_team_key("KW") is None
        assert default_team_key("") is None

    def test_remaining_days_matches_source_arithmetic(self):
        assert remaining_days_between(date(2026, 11, 26), date(2026, 11, 29)) == -3.0

    def test_expiry_instant_is_end_of_day(self):
        moment = expiry_instant(date(2026, 11, 29), tz=TZ)
        assert moment.hour == 23
        assert moment.tzinfo is not None

    def test_naive_now_rejected(self):
        with pytest.raises(Axis4Error):
            evaluate_axis4([_lot()], now=datetime(2026, 11, 29, 9, 0))

    def test_horizon_summary(self):
        summary = horizon_summary(
            [_lot(remaining_days=0.0), _lot("LOT-2", remaining_days=-5.0)], now=NOW
        )
        assert summary["lots"] == 2
        assert summary["expired_lots"] == 1
        assert summary["ttl_window_lots"] == 1
        assert summary["decision_mode"] == DECISION_MODE_SHADOW
        assert summary["evidence_grade"] == EVIDENCE_GRADE_DEV
