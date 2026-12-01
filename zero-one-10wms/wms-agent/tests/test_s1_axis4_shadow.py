"""F-028 轴四 dev 影子的落库与回滚契约。

这些用例把 M1b 的三条红线钉死在代码层：
1. **只影子**：影子卡不可执行，处置方案带 ``MANUAL_CONSERVATIVE`` / ``DEV_FIXTURE``；
2. **不误执行**：影子卡的超时兜底动作只能是 ``MANUAL_ONLY``，不写 ``TTL_RELEASE``；
3. **可回滚**：``axis4_expiry`` 置 ``disabled`` 后停发新卡，但既有观察记录保留。

另加一道静态守卫：S1 代码里不允许出现除只读效期报表以外的库存/外发接口路径。
"""

from __future__ import annotations

import asyncio
import re
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

import pytest

from app.s1 import axis4
from app.s1.card_service import (
    DryRunHardRuleGateway,
    S1CardService,
    build_card_row,
    build_snapshot_row,
    candidate_fingerprint,
)
from app.s1.repository import PostgresS1CardStore
from app.s1.tick import (
    BADGE_DEV_FIXTURE,
    CAP_AXIS4,
    MODE_DISABLED,
    MODE_DRY_RUN,
    MODE_LIVE,
    CardCandidate,
    TickResult,
    evaluate,
    freeze_snapshot,
)

TZ = timezone(timedelta(hours=8))
NOW = datetime(2026, 11, 29, 9, 0, tzinfo=TZ)
WAREHOUSE = "F028"
S1_DIR = Path(__file__).resolve().parents[1] / "app" / "s1"


def _lot(
    lot_id: str = "LOT-F028",
    *,
    remaining_days: float = 0.0,
    expires_on: date | None = None,
    trust_level: str | None = None,
    cus_code: str = "C001",
) -> axis4.ExpiryLot:
    if expires_on is None:
        expires_on = date(2026, 11, 29) + timedelta(days=int(remaining_days))
    return axis4.ExpiryLot(
        lot_id=lot_id,
        goods_id="G-F028",
        goods_name="小蓝管",
        cus_code=cus_code,
        location_code="KW-A-01",
        pallet_id="BIN-A01",
        quantity=10.0,
        expires_at=axis4.expiry_instant(expires_on, tz=TZ),
        remaining_days=remaining_days,
        produced_on=date(2025, 11, 29),
        shelf_life_days=360,
        trust_level=trust_level,
        source_ref="/stock/expiry-warning/query-all",
    )


def _snapshot(*, mode: str = MODE_DRY_RUN, tick_at: datetime = NOW):
    # 只开轴四：轴一/二/三在本文件里不参与，避免冷启动灯卡混入断言。
    return freeze_snapshot(
        warehouse=WAREHOUSE,
        tick_at=tick_at,
        wip={"PICK": 5.0},
        headcount_by_stage={"PICK": 2},
        base_rate_per_minute=1.0,
        policy_version="v1",
        capability={CAP_AXIS4: mode},
        notes={"cus_code": "C001"},
    )


def _axis4_cards(result: TickResult) -> list[CardCandidate]:
    return [card for card in result.cards if card.axis == "AXIS4"]


class TestAxis4BranchInTick:
    def test_disabled_axis4_emits_no_card_and_says_rollback(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_DISABLED),
            expiry_lots=[_lot()],
            now=NOW,
        )
        assert _axis4_cards(result) == []
        assert any("disabled" in item and "保留既有观察记录" in item for item in result.warnings)

    def test_live_axis4_is_frozen_and_emits_no_card(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_LIVE),
            expiry_lots=[_lot()],
            now=NOW,
        )
        assert _axis4_cards(result) == []
        assert any("live 未放行" in item for item in result.warnings)

    def test_dry_run_axis4_emits_shadow_cards_only(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_DRY_RUN),
            expiry_lots=[_lot(remaining_days=0.0)],
            now=NOW,
        )
        cards = _axis4_cards(result)
        assert [card.card_type for card in cards] == [axis4.CARD_TTL_NOTICE]
        card = cards[0]
        assert card.executable is False
        assert card.decision_mode == axis4.DECISION_MODE_SHADOW
        assert card.data_source_badge == BADGE_DEV_FIXTURE
        assert card.owner_role == axis4.ROLE_OPS
        assert card.target_scope["cus_code"] == "C001"

    def test_expired_lot_produces_clearance_proposal_not_ttl(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_DRY_RUN),
            expiry_lots=[_lot(remaining_days=-2.0)],
            now=NOW,
        )
        assert [card.card_type for card in _axis4_cards(result)] == [
            axis4.CARD_CLEARANCE_PROPOSAL
        ]

    def test_unknown_trust_never_low_trust_card(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_DRY_RUN),
            expiry_lots=[_lot(remaining_days=30.0, trust_level=None)],
            now=NOW,
        )
        assert axis4.CARD_LOW_TRUST_CHECK not in [
            card.card_type for card in _axis4_cards(result)
        ]
        assert any("不做低可信判定" in item for item in result.warnings)

    def test_low_trust_card_is_owned_by_leader(self) -> None:
        result = evaluate(
            _snapshot(mode=MODE_DRY_RUN),
            expiry_lots=[_lot(remaining_days=30.0, trust_level=axis4.TRUST_LOW)],
            now=NOW,
        )
        cards = _axis4_cards(result)
        assert [card.card_type for card in cards] == [axis4.CARD_LOW_TRUST_CHECK]
        assert cards[0].owner_role == axis4.ROLE_LDR
        assert cards[0].target_scope["team_code"] == "KW-A"


class TestShadowCardPayload:
    def _shadow_candidate(self) -> CardCandidate:
        result = evaluate(
            _snapshot(mode=MODE_DRY_RUN),
            expiry_lots=[_lot(remaining_days=0.0)],
            now=NOW,
        )
        return _axis4_cards(result)[0]

    def test_plan_payload_marks_dev_fixture_and_not_production_evidence(self) -> None:
        snapshot = _snapshot()
        candidate = self._shadow_candidate()
        row = build_card_row(
            candidate,
            snapshot,
            snapshot_row=build_snapshot_row(snapshot),
            fingerprint="f" * 64,
        )
        plan = row["plans"][0]
        assert plan["executable"] is False
        assert plan["decisionMode"] == axis4.DECISION_MODE_SHADOW
        assert plan["evidenceGrade"] == axis4.EVIDENCE_GRADE_DEV
        assert plan["productionEvidence"] is False
        assert row["data_source_badge"] == BADGE_DEV_FIXTURE

    def test_shadow_card_never_falls_back_to_ttl_release(self) -> None:
        snapshot = _snapshot()
        candidate = self._shadow_candidate()
        row = build_card_row(
            candidate,
            snapshot,
            snapshot_row=build_snapshot_row(snapshot),
            fingerprint="f" * 64,
        )
        assert row["timeout_fallback_action"] == "MANUAL_ONLY"
        assert row["timeout_fallback_action"] != "TTL_RELEASE"

    def test_gateway_blocks_executable_shadow_card(self) -> None:
        snapshot = _snapshot()
        candidate = self._shadow_candidate()
        executable = CardCandidate(**{**candidate.__dict__, "executable": True})
        report = DryRunHardRuleGateway().evaluate(
            executable, snapshot, policy_hash="p" * 64
        )
        assert report.passed is False
        assert any("影子卡" in reason for reason in report.reasons)

    def test_fingerprint_is_stable_across_days_for_same_lot(self) -> None:
        """同一批次跨天不重复建卡：指纹只认批次身份，不认剩余天数与数量。"""
        expires_on = date(2026, 11, 30)
        snapshot = _snapshot()
        today = evaluate(
            snapshot,
            expiry_lots=[_lot(remaining_days=1.0, expires_on=expires_on)],
            now=NOW,
        )
        tomorrow_snapshot = _snapshot(tick_at=NOW + timedelta(days=1))
        tomorrow = evaluate(
            tomorrow_snapshot,
            expiry_lots=[_lot(remaining_days=0.0, expires_on=expires_on)],
            now=NOW + timedelta(days=1),
        )
        first = candidate_fingerprint(_axis4_cards(today)[0], snapshot)
        second = candidate_fingerprint(
            _axis4_cards(tomorrow)[0], tomorrow_snapshot
        )
        assert first == second


def _dsn() -> str:
    import os

    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 落库契约")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return dsn


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_execution_steps WHERE execution_id IN "
            "(SELECT execution_id FROM wms_agent.agent_s1_executions WHERE card_id IN "
            "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s))",
            (WAREHOUSE,),
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_executions WHERE card_id IN "
            "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
            (WAREHOUSE,),
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_evidence_slices WHERE card_id IN "
            "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
            (WAREHOUSE,),
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_card_events WHERE card_id IN "
            "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
            (WAREHOUSE,),
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE warehouse = %s", (WAREHOUSE,))
        conn.execute("DELETE FROM wms_agent.agent_s1_snapshots WHERE warehouse = %s", (WAREHOUSE,))


@pytest.fixture
async def store():
    dsn = _dsn()
    value = PostgresS1CardStore(dsn)
    await value.ensure_schema()
    await asyncio.to_thread(_cleanup, dsn)
    try:
        yield value
    finally:
        await asyncio.to_thread(_cleanup, dsn)


class TestShadowPersistenceAndRollback:
    async def test_shadow_card_lands_with_dev_markers(self, store) -> None:
        service = S1CardService(store)
        snapshot = _snapshot()
        result = evaluate(
            snapshot, expiry_lots=[_lot(remaining_days=0.0)], now=NOW
        )
        persisted = await service.persist_tick(result)
        assert len(persisted.cards) == 1
        card = persisted.cards[0].card
        assert card["card_type"] == axis4.CARD_TTL_NOTICE
        assert card["axis"] == "AXIS4"
        assert card["data_source_badge"] == BADGE_DEV_FIXTURE
        assert card["timeout_fallback_action"] == "MANUAL_ONLY"
        assert card["plans"][0]["decisionMode"] == axis4.DECISION_MODE_SHADOW
        assert card["plans"][0]["productionEvidence"] is False
        assert card["evidence_complete"] is True

    async def test_disabled_axis4_keeps_existing_observation(self, store) -> None:
        service = S1CardService(store)
        first = await service.persist_tick(
            evaluate(_snapshot(), expiry_lots=[_lot(remaining_days=0.0)], now=NOW)
        )
        assert len(first.cards) == 1
        before = await store.get_card(first.cards[0].card["card_id"])

        second = await service.persist_tick(
            evaluate(
                _snapshot(mode=MODE_DISABLED, tick_at=NOW + timedelta(minutes=5)),
                expiry_lots=[_lot(remaining_days=0.0)],
                now=NOW + timedelta(minutes=5),
            )
        )
        assert second.cards == ()
        after = await store.get_card(first.cards[0].card["card_id"])
        assert after is not None
        assert after["state"] == before["state"]
        assert after["card_id"] == before["card_id"]


class TestNoWriteEndpointGuard:
    def test_only_read_expiry_endpoint_is_referenced(self) -> None:
        """S1 目录里不允许出现除只读报表之外的库存/外发接口路径。

        F-030 新增的 `/stock/expiry-trust/query-lot-trust` 同样是只读聚合报表
        （底座 A 批次可信度），因此进白名单；新增任何写口都必须先在这里显式声明。
        """
        allowed = {
            "/stock/expiry-warning/query-all",
            "/stock/expiry-trust/query-lot-trust",
            "/outbound/s1/ops-snapshot",
            # F-051：M3 前置的统一幂等查询是只读对账口（NOT_FOUND 即在途），不含写入。
            "/stock/s1/idempotency",
        }
        found: set[str] = set()
        for path in S1_DIR.glob("*.py"):
            text = path.read_text(encoding="utf-8")
            found.update(re.findall(r"/(?:stock|outbound|om|zc-check)/[A-Za-z0-9_\-/]+", text))
        assert found <= allowed, f"影子路径引用了未授权接口：{sorted(found - allowed)}"

    def test_no_write_verbs_against_stock_paths(self) -> None:
        """只读源用 GET；任何对库存/外发路径的写动词都视为越界。"""
        pattern = re.compile(
            r"(post|put|delete|patch)\w*\(\s*[^)]*[\"'](/(?:stock|outbound)/[^\"']+)",
            re.IGNORECASE | re.DOTALL,
        )
        offenders: list[str] = []
        for path in S1_DIR.glob("*.py"):
            text = path.read_text(encoding="utf-8")
            offenders.extend(f"{path.name}:{match}" for match in pattern.findall(text))
        assert offenders == []
