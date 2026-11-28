"""S1 状态机真实 PG 契约：CAS、幂等、事务回滚、并发与执行状态收敛。"""

from __future__ import annotations

import asyncio
import os
from datetime import datetime, timedelta, timezone

import pytest

from app.s1.repository import PostgresS1CardStore, TransitionResult
from app.s1.state_machine import (
    Actor,
    IdempotencyConflict,
    TransitionConflict,
    TransitionContext,
)
from app.storage.postgres import normalize_dsn

NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)
PREFIX = "s1-store-test-"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 状态机契约")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return normalize_dsn(dsn)


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_execution_steps WHERE execution_id IN "
            "(SELECT execution_id FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s)",
            (PREFIX + "%",),
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s", (PREFIX + "%",))
        conn.execute("DELETE FROM wms_agent.agent_s1_card_events WHERE card_id LIKE %s", (PREFIX + "%",))
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE card_id LIKE %s", (PREFIX + "%",))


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


def _card(card_id: str, **overrides):
    value = {
        "card_id": card_id,
        "snapshot_id": "snapshot-1",
        "warehouse": "W02",
        "axis": "outbound",
        "card_type": "STALL_LEADER",
        "fingerprint": "fingerprint-1",
        "origin_role": "s1_ldr",
        "current_owner_role": "s1_ldr",
    }
    value.update(overrides)
    return value


def _create(store: PostgresS1CardStore, card_id: str, **overrides):
    return store.create_card(
        _card(card_id, **overrides),
        rule_no=4,
        actor=Actor("system", None, "tick_engine"),
        context=TransitionContext(NOW, threshold_met=True, hard_rule_passed=True, first_stage_minutes=10, second_stage_minutes=15),
        idempotency_token="create-" + card_id,
    )


async def test_create_is_atomic_idempotent_and_rejects_token_reuse(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "create"
    first = await _create(store, card_id)
    assert first.card["state"] == "PENDING_ACTION"
    assert first.card["version"] == 1
    assert first.card["escalate_at"] == NOW + timedelta(minutes=10)
    assert first.card["fallback_at"] == NOW + timedelta(minutes=25)

    replay = await _create(store, card_id)
    assert replay.replayed is True
    assert replay.event["event_id"] == first.event["event_id"]

    with pytest.raises(IdempotencyConflict):
        await store.create_card(
            _card(card_id, fingerprint="different"),
            rule_no=4,
            actor=Actor("system", None, "tick_engine"),
            context=TransitionContext(NOW, threshold_met=True, hard_rule_passed=True, first_stage_minutes=10, second_stage_minutes=15),
            idempotency_token="create-" + card_id,
        )
    with pytest.raises(TransitionConflict):
        await store.create_card(
            _card(card_id),
            rule_no=1,
            actor=Actor("system", None, "slow_tick"),
            context=TransitionContext(NOW),
            idempotency_token="different-token",
        )


async def test_transition_cas_event_and_replay(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "cas"
    await _create(store, card_id)
    context = TransitionContext(NOW + timedelta(minutes=11))
    first = await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=5,
        actor=Actor("system", None, "timeout_watcher"),
        context=context,
        idempotency_token="escalate-1",
    )
    assert first.card["state"] == "ESCALATED"
    assert first.card["version"] == 2
    assert first.event["from_state"] == "PENDING_ACTION"
    assert first.event["to_state"] == "ESCALATED"

    replay = await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=5,
        actor=Actor("system", None, "timeout_watcher"),
        context=TransitionContext(NOW + timedelta(minutes=12)),
        idempotency_token="escalate-1",
    )
    assert replay.replayed is True
    assert replay.event["event_id"] == first.event["event_id"]

    with pytest.raises(IdempotencyConflict):
        await store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=7,
            actor=Actor("system", None, "timeout_watcher"),
            context=context,
            idempotency_token="escalate-1",
        )
    with pytest.raises(TransitionConflict):
        await store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=6,
            actor=Actor("user", "u-1", "s1_sup"),
            context=TransitionContext(NOW + timedelta(minutes=12), second_stage_minutes=15),
            idempotency_token="stale-version",
        )


async def test_event_failure_rolls_back_card_update(store: PostgresS1CardStore, monkeypatch) -> None:
    card_id = PREFIX + "rollback"
    await _create(store, card_id)

    def fail_event(*args, **kwargs):
        raise RuntimeError("forced event failure")

    monkeypatch.setattr(store, "_insert_event", fail_event)
    with pytest.raises(RuntimeError, match="forced event failure"):
        await store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=TransitionContext(NOW + timedelta(minutes=11)),
            idempotency_token="rollback-escalate",
        )
    current = await store.get_card(card_id)
    assert current["state"] == "PENDING_ACTION"
    assert current["version"] == 1


async def test_concurrent_identical_retry_returns_replayed_result(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "same-token"
    await _create(store, card_id)
    context = TransitionContext(NOW + timedelta(minutes=11))
    results = await asyncio.gather(
        store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=context,
            idempotency_token="same-race-token",
        ),
        store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=context,
            idempotency_token="same-race-token",
        ),
    )
    assert all(isinstance(result, TransitionResult) for result in results)
    assert sorted(result.replayed for result in results) == [False, True]
    assert results[0].event["event_id"] == results[1].event["event_id"]


async def test_execution_status_update_is_bound_to_card(store: PostgresS1CardStore) -> None:
    card_a = PREFIX + "exec-card-a"
    card_b = PREFIX + "exec-card-b"
    await _create(store, card_a, evidence_complete=True, fingerprint="fp-" + card_a)
    await _create(store, card_b, evidence_complete=True, fingerprint="fp-" + card_b)

    async def start(card_id: str, execution_id: str, token: str) -> None:
        await store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=16,
            actor=Actor("user", "u-1", "s1_ldr"),
            context=TransitionContext(
                NOW,
                hard_rule_passed=True,
                execution={
                    "execution_id": execution_id,
                    "action_code": "CHECK_BATCH",
                    "trigger_channel": "manual",
                    "execution_mode": "dry_run",
                    "target_scope_hash": "b" * 64,
                    "hard_rule_report": {},
                },
            ),
            idempotency_token=token,
        )

    exec_a = PREFIX + "exec-a"
    exec_b = PREFIX + "exec-b"
    await start(card_a, exec_a, "start-a")
    await start(card_b, exec_b, "start-b")
    with pytest.raises(TransitionConflict):
        await store.transition(
            card_a,
            expected_state="EXECUTING",
            expected_version=2,
            rule_no=17,
            actor=Actor("system", None, "saga_runner"),
            context=TransitionContext(NOW, saga_retry_exhausted=True, execution_id=exec_b),
            idempotency_token="wrong-card-exec",
        )

    import psycopg

    def statuses():
        with psycopg.connect(store._dsn) as conn:
            rows = conn.execute(
                "SELECT execution_id, status FROM wms_agent.agent_s1_executions "
                "WHERE execution_id = ANY(%s) ORDER BY execution_id",
                ([exec_a, exec_b],),
            ).fetchall()
            return dict(rows)

    assert await asyncio.to_thread(statuses) == {exec_a: "RUNNING", exec_b: "RUNNING"}
    assert (await store.get_card(card_a))["state"] == "EXECUTING"


async def test_undo_uses_persisted_expiry_not_caller_deadline(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "undo-expiry"
    await _create(store, card_id, evidence_complete=True)
    execution_id = PREFIX + "exec-expired"
    await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=16,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(
            NOW,
            hard_rule_passed=True,
            execution={
                "execution_id": execution_id,
                "action_code": "CHECK_BATCH",
                "trigger_channel": "manual",
                "execution_mode": "dry_run",
                "target_scope_hash": "b" * 64,
                "hard_rule_report": {},
                "undoable_until": NOW - timedelta(seconds=1),
            },
        ),
        idempotency_token="expired-start",
    )
    await store.transition(
        card_id,
        expected_state="EXECUTING",
        expected_version=2,
        rule_no=18,
        actor=Actor("system", None, "saga_runner"),
        context=TransitionContext(
            NOW, sync_steps_succeeded=True, outbox_enqueued=True, execution_id=execution_id
        ),
        idempotency_token="expired-verify",
    )
    await store.transition(
        card_id,
        expected_state="VERIFYING",
        expected_version=3,
        rule_no=20,
        actor=Actor("system", None, "verifier"),
        context=TransitionContext(NOW + timedelta(minutes=21), metrics_recovered=True),
        idempotency_token="expired-healed",
    )
    with pytest.raises(TransitionConflict, match="撤销时间窗"):
        await store.transition(
            card_id,
            expected_state="CLOSED_HEALED",
            expected_version=4,
            rule_no=23,
            actor=Actor("user", "u-1", "s1_ldr"),
            context=TransitionContext(
                NOW + timedelta(minutes=22),
                execution_id=execution_id,
                undo_risk_level="R1_AUTO",
                undoable_until=NOW + timedelta(hours=1),
                undo_preconditions_met=True,
            ),
            idempotency_token="expired-undo",
            target_state="PENDING_ACTION",
        )
    assert (await store.get_card(card_id))["state"] == "CLOSED_HEALED"


async def test_concurrent_same_version_only_one_wins(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "concurrent"
    await _create(store, card_id)
    context = TransitionContext(NOW + timedelta(minutes=11))
    results = await asyncio.gather(
        store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=context,
            idempotency_token="race-1",
        ),
        store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=1,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=context,
            idempotency_token="race-2",
        ),
        return_exceptions=True,
    )
    assert sum(isinstance(result, TransitionResult) for result in results) == 1
    assert sum(isinstance(result, TransitionConflict) for result in results) == 1
    current = await store.get_card(card_id)
    assert current["version"] == 2


async def test_execution_lifecycle_and_undo_are_atomic(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "execution"
    await _create(store, card_id, evidence_complete=True)
    execution = {
        "execution_id": PREFIX + "exec-1",
        "action_code": "CHECK_BATCH",
        "trigger_channel": "manual",
        "execution_mode": "dry_run",
        "target_scope_hash": "b" * 64,
        "hard_rule_report": {"passed": True},
        "undoable_until": NOW + timedelta(hours=1),
    }
    started = await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=16,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(NOW + timedelta(minutes=1), hard_rule_passed=True, execution=execution),
        idempotency_token="exec-start",
    )
    assert isinstance(started, TransitionResult)
    assert started.card["state"] == "EXECUTING"

    partial = await store.transition(
        card_id,
        expected_state="EXECUTING",
        expected_version=2,
        rule_no=17,
        actor=Actor("system", None, "saga_runner"),
        context=TransitionContext(
            NOW + timedelta(minutes=2), saga_retry_exhausted=True, execution_id=execution["execution_id"]
        ),
        idempotency_token="exec-partial",
    )
    assert partial.card["state"] == "PARTIAL_FAILED"

    verified = await store.transition(
        card_id,
        expected_state="PARTIAL_FAILED",
        expected_version=3,
        rule_no=18,
        actor=Actor("system", None, "saga_runner"),
        context=TransitionContext(
            NOW + timedelta(minutes=3),
            sync_steps_succeeded=True,
            outbox_enqueued=True,
            execution_id=execution["execution_id"],
        ),
        idempotency_token="exec-verified",
    )
    assert verified.card["state"] == "VERIFYING"
    assert verified.card["verify_due_at"] == NOW + timedelta(minutes=23)

    healed = await store.transition(
        card_id,
        expected_state="VERIFYING",
        expected_version=4,
        rule_no=20,
        actor=Actor("system", None, "verifier"),
        context=TransitionContext(NOW + timedelta(minutes=24), metrics_recovered=True),
        idempotency_token="exec-healed",
    )
    assert healed.card["state"] == "CLOSED_HEALED"

    undone = await store.transition(
        card_id,
        expected_state="CLOSED_HEALED",
        expected_version=5,
        rule_no=23,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(
            NOW + timedelta(minutes=25),
            execution_id=execution["execution_id"],
            undo_risk_level="R1_AUTO",
            undoable_until=NOW + timedelta(hours=1),
            undo_preconditions_met=True,
        ),
        idempotency_token="exec-undo",
        target_state="PENDING_ACTION",
    )
    assert undone.card["state"] == "PENDING_ACTION"

    import psycopg

    def read_execution():
        with psycopg.connect(store._dsn) as conn:
            return conn.execute(
                "SELECT status FROM wms_agent.agent_s1_executions WHERE execution_id = %s",
                (execution["execution_id"],),
            ).fetchone()[0]

    assert await asyncio.to_thread(read_execution) == "UNDONE"


async def test_compensation_updates_execution_and_returns_card(store: PostgresS1CardStore) -> None:
    card_id = PREFIX + "compensation"
    await _create(store, card_id, evidence_complete=True)
    execution_id = PREFIX + "exec-comp"
    await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=16,
        actor=Actor("user", "u-1", "s1_ldr"),
        context=TransitionContext(
            NOW,
            hard_rule_passed=True,
            execution={
                "execution_id": execution_id,
                "action_code": "CHECK_BATCH",
                "trigger_channel": "manual",
                "execution_mode": "dry_run",
                "target_scope_hash": "b" * 64,
                "hard_rule_report": {},
            },
        ),
        idempotency_token="comp-start",
    )
    await store.transition(
        card_id,
        expected_state="EXECUTING",
        expected_version=2,
        rule_no=17,
        actor=Actor("system", None, "saga_runner"),
        context=TransitionContext(NOW, saga_retry_exhausted=True, execution_id=execution_id),
        idempotency_token="comp-partial",
    )
    result = await store.transition(
        card_id,
        expected_state="PARTIAL_FAILED",
        expected_version=3,
        rule_no=19,
        actor=Actor("system", None, "reconciler"),
        context=TransitionContext(
            NOW, compensation_complete=True, reconciled=True, execution_id=execution_id
        ),
        idempotency_token="comp-done",
    )
    assert result.card["state"] == "PENDING_ACTION"
