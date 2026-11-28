"""F-022 快照/候选卡/证据落库契约。"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone

import pytest

from app.s1.card_service import (
    CardPersistenceError,
    DryRunHardRuleGateway,
    S1CardService,
    build_evidence,
    build_snapshot_row,
    candidate_fingerprint,
)
from app.s1.repository import PostgresS1CardStore
from app.s1.state_machine import Actor, TransitionContext
from app.s1.tick import (
    CAP_AXIS2,
    CAP_AXIS3,
    CARD_STALL_LEADER,
    CARD_STALL_SUP,
    CARD_WIP_TRAFFIC_LIGHT,
    MODE_DRY_RUN,
    MODE_LIVE,
    CardCandidate,
    TickResult,
    freeze_snapshot,
)

NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)
WAREHOUSE = "F022"


def _snapshot(tick_at: datetime = NOW, *, mode: str = MODE_DRY_RUN, wip: float = 5.0):
    return freeze_snapshot(
        warehouse=WAREHOUSE,
        tick_at=tick_at,
        wip={"PICK": wip},
        headcount_by_stage={"PICK": 2},
        base_rate_per_minute=1.0,
        policy_version="v1",
        capability={CAP_AXIS3: mode},
        notes={"team_code": "TEAM-1"},
    )


def _candidate(card_type: str = CARD_STALL_LEADER):
    return CardCandidate(
        card_type=card_type,
        axis="AXIS3" if card_type != CARD_WIP_TRAFFIC_LIGHT else "AXIS1",
        risk_level="P0" if card_type == CARD_STALL_LEADER else "P1",
        priority="R1" if card_type == CARD_STALL_LEADER else "R2",
        owner_role="s1_ldr" if card_type == CARD_STALL_LEADER else "s1_sup",
        title="candidate",
        summary="candidate",
        formula_trace=("ratio<0.3",),
        checklist=("时段核验",),
        target_scope={"stage": "PICK", "team_code": "TEAM-1"},
    )


def _result(snapshot=None, candidate=None):
    snapshot = snapshot or _snapshot()
    candidate = candidate or _candidate()
    return TickResult(snapshot, (candidate,), (), None, False, "dry_run")


def _dsn() -> str:
    import os

    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 落卡契约")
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
        conn.execute("DELETE FROM wms_agent.agent_user_team_scope WHERE user_id LIKE %s", ("F022-%",))
        conn.execute("DELETE FROM wms_agent.agent_user_customer_scope WHERE user_id LIKE %s", ("F022-%",))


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


def test_snapshot_row_is_deterministic_and_expires_in_seven_days() -> None:
    snapshot = _snapshot()
    row = build_snapshot_row(snapshot)
    assert row == build_snapshot_row(snapshot)
    assert row["expires_at"] == NOW + timedelta(days=7)
    assert row["in_flight_tasks"] == []
    assert row["capability_snapshot"] == {CAP_AXIS3: MODE_DRY_RUN}


def test_fingerprint_ignores_volatile_reassignment_fields() -> None:
    snapshot = _snapshot()
    first = _candidate(CARD_WIP_TRAFFIC_LIGHT)
    second = CardCandidate(
        **{
            **first.__dict__,
            "target_scope": {
                "stage": "PICK",
                "team_code": "TEAM-1",
                "headcount": 1,
                "observe_until": "2026-11-28T12:20:00+00:00",
            },
        }
    )
    assert candidate_fingerprint(first, snapshot) == candidate_fingerprint(second, snapshot)


def test_dry_run_gate_passes_but_live_fails_closed() -> None:
    gateway = DryRunHardRuleGateway()
    dry = gateway.evaluate(_candidate(), _snapshot(), policy_hash="a" * 64)
    live = gateway.evaluate(_candidate(), _snapshot(mode=MODE_LIVE), policy_hash="a" * 64)
    assert dry.passed is True
    assert live.passed is False
    assert "live" in live.reasons[0]


def test_axis2_live_candidate_cannot_bypass_fail_closed_gate() -> None:
    snapshot = freeze_snapshot(
        warehouse=WAREHOUSE,
        tick_at=NOW,
        wip={"PICK": 5},
        headcount_by_stage={"PICK": 2},
        base_rate_per_minute=1.0,
        policy_version="v1",
        capability={CAP_AXIS2: MODE_LIVE, CAP_AXIS3: "disabled"},
    )
    candidate = CardCandidate(
        card_type=CARD_STALL_SUP,
        axis="AXIS2",
        risk_level="P1",
        priority="R2",
        owner_role="s1_sup",
        title="axis2",
        summary="axis2",
        formula_trace=("R_net",),
        executable=True,
        target_scope={"stage": "PICK"},
    )
    report = DryRunHardRuleGateway().evaluate(candidate, snapshot, policy_hash="a" * 64)
    assert report.passed is False
    assert report.mode == MODE_LIVE


def test_r2_degraded_candidate_is_retained_for_manual_decision() -> None:
    candidate = CardCandidate(
        **{**_candidate().__dict__, "r2_degraded": True, "executable": False}
    )
    report = DryRunHardRuleGateway().evaluate(candidate, _snapshot(), policy_hash="a" * 64)
    assert report.passed is True
    assert any("R2" in reason for reason in report.reasons)


def test_ttl_notice_requires_valid_expiry() -> None:
    candidate = CardCandidate(
        card_type="TTL_NOTICE",
        axis="AXIS4",
        risk_level="P1",
        priority="R1",
        owner_role="s1_ops",
        title="TTL notice",
        summary="TTL notice",
        formula_trace=("expires_at",),
        target_scope={},
    )
    report = DryRunHardRuleGateway().evaluate(candidate, _snapshot(), policy_hash="a" * 64)
    assert report.passed is False
    assert any("expires_at" in reason for reason in report.reasons)


def test_evidence_payloads_are_json_safe_and_hashed() -> None:
    snapshot = _snapshot()
    row = build_snapshot_row(snapshot)
    report = DryRunHardRuleGateway().evaluate(_candidate(), snapshot, policy_hash=row["policy_hash"])
    evidence = build_evidence(_candidate(), snapshot, snapshot_row=row, report=report)
    assert {item["doc_kind"] for item in evidence} == {"snapshot", "formula", "candidate", "hard_rule", "checklist"}
    assert all(len(item["content_hash"]) == 64 for item in evidence)
    assert isinstance(evidence[0]["payload"]["snapshot"]["tick_at"], str)


async def test_r2_degraded_tick_is_persisted_not_blocked(store: PostgresS1CardStore) -> None:
    candidate = CardCandidate(
        **{**_candidate().__dict__, "r2_degraded": True, "executable": False}
    )
    result = await S1CardService(store).persist_tick(_result(candidate=candidate))
    assert result.blocked == ()
    assert result.cards[0].created is True


async def test_snapshot_tuple_json_replay_is_not_a_conflict(store: PostgresS1CardStore) -> None:
    snapshot = freeze_snapshot(
        warehouse=WAREHOUSE,
        tick_at=NOW,
        wip={"PICK": 5},
        headcount_by_stage={"PICK": 2},
        base_rate_per_minute=1.0,
        policy_version="v1",
        capability={CAP_AXIS3: MODE_DRY_RUN},
        notes={"team_code": "TEAM-1", "operator_rates": {"bands": (1, 2)}},
    )
    service = S1CardService(store)
    first = await service.persist_tick(_result(snapshot))
    second = await service.persist_tick(_result(snapshot))
    assert first.snapshot["snapshot_id"] == second.snapshot["snapshot_id"]
    assert second.cards[0].created is False


async def test_persist_tick_writes_snapshot_card_event_and_evidence(store: PostgresS1CardStore) -> None:
    result = await S1CardService(store).persist_tick(_result())
    card = result.cards[0]
    assert card.created is True
    assert card.card["state"] == "PENDING_ACTION"
    assert card.card["escalate_at"] == NOW + timedelta(minutes=10)
    assert card.card["fallback_at"] == NOW + timedelta(minutes=25)
    assert card.event["from_state"] is None
    assert card.event["to_state"] == "PENDING_ACTION"

    import psycopg

    def counts():
        with psycopg.connect(store._dsn) as conn:
            return (
                conn.execute(
                    "SELECT count(*) FROM wms_agent.agent_s1_evidence_slices WHERE card_id=%s",
                    (card.card["card_id"],),
                ).fetchone()[0],
                conn.execute(
                    "SELECT count(*) FROM wms_agent.agent_s1_card_events WHERE card_id=%s",
                    (card.card["card_id"],),
                ).fetchone()[0],
            )

    assert await asyncio.to_thread(counts) == (5, 1)


async def test_repeated_tick_reuses_active_card_and_appends_evidence(store: PostgresS1CardStore) -> None:
    service = S1CardService(store)
    first = await service.persist_tick(_result())
    replay = await service.persist_tick(_result())
    later = await service.persist_tick(_result(_snapshot(NOW + timedelta(minutes=5))))
    assert replay.cards[0].created is False
    assert later.cards[0].created is False
    assert first.cards[0].card["card_id"] == replay.cards[0].card["card_id"] == later.cards[0].card["card_id"]

    import psycopg

    def evidence_count():
        with psycopg.connect(store._dsn) as conn:
            return conn.execute(
                "SELECT count(*) FROM wms_agent.agent_s1_evidence_slices WHERE card_id=%s",
                (first.cards[0].card["card_id"],),
            ).fetchone()[0]

    assert await asyncio.to_thread(evidence_count) == 10


async def test_concurrent_ticks_create_only_one_active_card(store: PostgresS1CardStore) -> None:
    service = S1CardService(store)
    first, second = await asyncio.gather(
        service.persist_tick(_result(_snapshot(NOW))),
        service.persist_tick(_result(_snapshot(NOW + timedelta(minutes=5)))),
    )
    assert sorted([first.cards[0].created, second.cards[0].created]) == [False, True]
    assert first.cards[0].card["card_id"] == second.cards[0].card["card_id"]


async def test_evidence_failure_rolls_back_card_and_event(store: PostgresS1CardStore, monkeypatch) -> None:
    def fail(*args, **kwargs):
        raise RuntimeError("forced evidence failure")

    monkeypatch.setattr(store, "_insert_evidence_rows", fail)
    with pytest.raises(RuntimeError, match="forced evidence failure"):
        await S1CardService(store).persist_tick(_result())
    assert await store.find_active_card(WAREHOUSE, candidate_fingerprint(_candidate(), _snapshot())) is None


async def test_snapshot_content_conflict_is_rejected(store: PostgresS1CardStore) -> None:
    service = S1CardService(store)
    await service.persist_tick(_result(_snapshot(wip=5.0)))
    with pytest.raises(CardPersistenceError, match="快照内容冲突"):
        await service.persist_tick(_result(_snapshot(wip=6.0)))


async def test_closed_card_allows_recurrence(store: PostgresS1CardStore) -> None:
    service = S1CardService(store)
    first = await service.persist_tick(_result())
    card = first.cards[0].card
    await store.transition(
        card["card_id"],
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=10,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(NOW + timedelta(minutes=1), reject_category="DATA_ERROR"),
        idempotency_token="reject-1",
    )
    await store.transition(
        card["card_id"],
        expected_state="REJECTED_COOLDOWN",
        expected_version=2,
        rule_no=12,
        actor=Actor("system", None, "tick_engine"),
        context=TransitionContext(NOW + timedelta(minutes=2), anomaly_cleared=True),
        idempotency_token="clear-1",
    )
    recurrence = await service.persist_tick(_result(_snapshot(NOW + timedelta(minutes=5))))
    assert recurrence.cards[0].created is True
    assert recurrence.cards[0].card["card_id"] != card["card_id"]


async def test_ttl_notice_uses_absolute_minus_24h_and_expiry_sla(store: PostgresS1CardStore) -> None:
    expiry = NOW + timedelta(hours=48)
    candidate = CardCandidate(
        card_type="TTL_NOTICE",
        axis="AXIS4",
        risk_level="P1",
        priority="R1",
        owner_role="s1_ops",
        title="TTL notice",
        summary="TTL notice",
        formula_trace=("expires_at",),
        target_scope={"expires_at": expiry.isoformat(), "cus_code": "C001"},
    )
    result = await S1CardService(store).persist_tick(_result(candidate=candidate))
    card = result.cards[0].card
    assert card["state"] == "PENDING_ACTION"
    assert card["escalate_at"] == NOW + timedelta(hours=24)
    assert card["fallback_at"] == expiry
    assert card["timeout_fallback_action"] == "TTL_RELEASE"
    visible, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE, cus_codes=["C001"], card_types=["TTL_NOTICE"]
    )
    assert [row["card_id"] for row in visible] == [card["card_id"]]


async def test_real_pg_scope_and_feed_listing(store: PostgresS1CardStore) -> None:
    import psycopg

    service = S1CardService(store)
    team_result = await service.persist_tick(_result())
    customer_candidate = CardCandidate(
        card_type="STALL_SUP",
        axis="AXIS2",
        risk_level="P1",
        priority="R2",
        owner_role="s1_ops",
        title="customer card",
        summary="customer card",
        formula_trace=("R_net",),
        target_scope={"stage": "PICK", "cus_code": "C001"},
    )
    customer_result = await service.persist_tick(_result(candidate=customer_candidate))
    with psycopg.connect(store._dsn) as conn:
        conn.execute(
            "INSERT INTO wms_agent.agent_user_team_scope (user_id, warehouse, team_code) "
            "VALUES ('F022-team-user', %s, 'TEAM-1')",
            (WAREHOUSE,),
        )
        conn.execute(
            "INSERT INTO wms_agent.agent_user_customer_scope (user_id, warehouse, role_code, cus_code) "
            "VALUES ('F022-customer-user', %s, 's1_ops', 'C001')",
            (WAREHOUSE,),
        )
        conn.execute(
            "INSERT INTO wms_agent.agent_user_customer_scope (user_id, warehouse, role_code, cus_code) "
            "VALUES ('F022-customer-user', %s, 's1_cs', 'C002')",
            (WAREHOUSE,),
        )

    assert await store.scoped_team_codes("F022-team-user", WAREHOUSE) == ["TEAM-1"]
    assert await store.scoped_customer_codes("F022-customer-user", WAREHOUSE, "s1_ops") == ["C001"]
    assert await store.scoped_customer_codes("F022-customer-user", WAREHOUSE, "s1_cs") == ["C002"]
    team_cards, server_now = await store.list_drawer_cards(
        warehouse=WAREHOUSE, team_codes=["TEAM-1"]
    )
    customer_cards, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE, cus_codes=["C001"]
    )
    assert server_now.tzinfo is not None
    assert [row["card_id"] for row in team_cards] == [team_result.cards[0].card["card_id"]]
    assert [row["card_id"] for row in customer_cards] == [customer_result.cards[0].card["card_id"]]


async def test_timeout_watcher_advances_sla_and_claim_deadlines(store: PostgresS1CardStore) -> None:
    from app.s1.lifecycle import S1TimeoutWatcher

    service = S1CardService(store)
    watcher = S1TimeoutWatcher(store)
    escalated = await service.persist_tick(_result())
    assert await watcher.run_once(NOW + timedelta(minutes=9)) == 0
    assert await watcher.run_once(NOW + timedelta(minutes=11)) == 1
    assert (await store.get_card(escalated.cards[0].card["card_id"]))["state"] == "ESCALATED"
    assert await watcher.run_once(NOW + timedelta(minutes=26)) == 1
    assert (await store.get_card(escalated.cards[0].card["card_id"]))["state"] == "FALLBACK_TRIGGERED"

    claimed_candidate = CardCandidate(
        **{
            **_candidate().__dict__,
            "target_scope": {"stage": "PICK2", "team_code": "TEAM-1"},
        }
    )
    claimed = await service.persist_tick(
        _result(_snapshot(NOW + timedelta(seconds=1)), claimed_candidate)
    )
    await store.transition(
        claimed.cards[0].card["card_id"],
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=13,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(NOW + timedelta(seconds=1)),
        idempotency_token="claim-1",
    )
    assert await watcher.run_once(NOW + timedelta(minutes=30)) == 0
    assert await watcher.run_once(NOW + timedelta(minutes=32)) == 1
    assert (await store.get_card(claimed.cards[0].card["card_id"]))["state"] == "ESCALATED"
    assert await watcher.run_once(NOW + timedelta(minutes=33)) == 1
    assert (await store.get_card(claimed.cards[0].card["card_id"]))["state"] == "FALLBACK_TRIGGERED"


async def test_role_card_type_and_state_matrix_on_postgres(store: PostgresS1CardStore) -> None:
    from app.s1.lifecycle import S1TimeoutWatcher

    service = S1CardService(store)
    stall = await service.persist_tick(_result())
    low_trust = CardCandidate(
        card_type="LOW_TRUST_CHECK",
        axis="AXIS4",
        risk_level="P1",
        priority="R2",
        owner_role="s1_ldr",
        title="low trust",
        summary="low trust",
        formula_trace=("trust",),
        target_scope={"stage": "PICK", "team_code": "TEAM-1"},
    )
    econ = CardCandidate(
        card_type="ECON_CUTOFF",
        axis="AXIS1",
        risk_level="P0",
        priority="R3",
        owner_role="s1_sup",
        title="econ",
        summary="econ",
        formula_trace=("rho",),
        target_scope={"stage": "PICK", "team_code": "TEAM-1"},
    )
    await service.persist_tick(_result(candidate=low_trust))
    econ_result = await service.persist_tick(_result(candidate=econ))

    team_cards, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE,
        team_codes=["TEAM-1"],
        card_types=["STALL_LEADER", "LOW_TRUST_CHECK"],
    )
    supervisor_cards, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE,
        card_types=["STALL_LEADER", "STALL_SUP", "STALL_IT_ESCALATE", "ECON_CUTOFF", "ORDER_SPLIT", "WIP_TRAFFIC_LIGHT"],
    )
    management_before, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE, states=["FALLBACK_TRIGGERED", "ESCALATED_RELAPSE"]
    )
    assert {row["card_type"] for row in team_cards} == {"STALL_LEADER", "LOW_TRUST_CHECK"}
    assert {row["card_type"] for row in supervisor_cards} == {"STALL_LEADER", "ECON_CUTOFF"}
    assert management_before == []

    watcher = S1TimeoutWatcher(store)
    await watcher.run_once(NOW + timedelta(minutes=11))
    await watcher.run_once(NOW + timedelta(minutes=26))
    management_after, _ = await store.list_drawer_cards(
        warehouse=WAREHOUSE, states=["FALLBACK_TRIGGERED", "ESCALATED_RELAPSE"]
    )
    assert {row["card_id"] for row in management_after} == {
        stall.cards[0].card["card_id"], econ_result.cards[0].card["card_id"]
    }


async def test_real_pg_feed_endpoint_returns_persisted_card(store: PostgresS1CardStore) -> None:
    from fastapi import FastAPI
    from fastapi.testclient import TestClient
    from types import SimpleNamespace

    from app.s1.router import get_s1_store, router
    from app.security import Principal, require_principal

    persisted = await S1CardService(store).persist_tick(_result())
    app = FastAPI()
    app.state.settings = SimpleNamespace(scan_warehouses=[WAREHOUSE])
    app.include_router(router, prefix="/agent")
    app.dependency_overrides[require_principal] = lambda: Principal("u-1", "supervisor", ("s1_sup",), (WAREHOUSE,))
    app.dependency_overrides[get_s1_store] = lambda: store
    with TestClient(app) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 200
    data = response.json()["data"]
    assert data["serverNow"]
    assert data["cards"][0]["cardId"] == persisted.cards[0].card["card_id"]
    assert data["cards"][0]["sla"]["escalateInSeconds"] is not None


async def test_wip_traffic_light_is_observing_without_sla(store: PostgresS1CardStore) -> None:
    result = await S1CardService(store).persist_tick(_result(candidate=_candidate(CARD_WIP_TRAFFIC_LIGHT)))
    assert result.cards[0].card["state"] == "OBSERVING"
    assert result.cards[0].card["escalate_at"] is None
    assert result.cards[0].card["fallback_at"] is None
