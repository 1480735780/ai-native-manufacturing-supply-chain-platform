"""§4.4 协议必测 7：SAVEPOINT / 事务原子性。

设计文档要求「多语句事务（SAVEPOINT）原子性」：任何一条语句失败，本事务内已写的
行必须整体回滚，且连接不能停留在 aborted 状态——否则下一拍 tick 会连片失败。
这里用真实 PG 验证两条：psycopg 嵌套事务（= SAVEPOINT）的局部回滚语义，以及
仓储层 create_card / save_snapshot / transition 失败后不留半写、连接可继续工作。
"""

from __future__ import annotations

import asyncio
import os
from datetime import datetime, timedelta, timezone

import pytest

from app.s1.repository import (
    IdempotencyConflict,
    PostgresS1CardStore,
    SnapshotConflict,
    TransitionConflict,
)
from app.s1.state_machine import Actor, TransitionContext

PREFIX = "F034-ATOM-"
NOW = datetime(2026, 11, 30, 4, 0, tzinfo=timezone.utc)
CONTEXT = TransitionContext(
    NOW,
    threshold_met=True,
    hard_rule_passed=True,
    first_stage_minutes=10,
    second_stage_minutes=15,
)


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 原子性用例")
    if "test" not in dsn:
        pytest.fail(f"测试库名必须含 test，实际={dsn}")
    return dsn


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_card_events WHERE card_id LIKE %s", (PREFIX + "%",)
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_evidence_slices WHERE card_id LIKE %s", (PREFIX + "%",)
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE card_id LIKE %s", (PREFIX + "%",))
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_snapshots WHERE warehouse = %s", ("F034ATOM",)
        )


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
        "snapshot_id": "f034-snapshot",
        "warehouse": "F034ATOM",
        "axis": "outbound",
        "card_type": "STALL_LEADER",
        "fingerprint": "f034-fingerprint",
        "origin_role": "s1_ldr",
        "current_owner_role": "s1_ldr",
    }
    value.update(overrides)
    return value


def _count_rows(dsn: str, sql: str, params: tuple) -> int:
    import psycopg

    with psycopg.connect(dsn) as conn:
        return int(conn.execute(sql, params).fetchone()[0])


def test_nested_transaction_rolls_back_inner_scope_only() -> None:
    """内层 WITH 失败只回滚内层 SAVEPOINT，已提交的外层行保留。"""
    import psycopg

    dsn = _dsn()
    with psycopg.connect(dsn) as conn:
        conn.execute("DROP TABLE IF EXISTS f034_atom_probe")
        conn.execute("CREATE TEMP TABLE f034_atom_probe (id INT PRIMARY KEY)")
        with conn.transaction():
            conn.execute("INSERT INTO f034_atom_probe VALUES (1)")
            with pytest.raises(psycopg.errors.UniqueViolation):
                with conn.transaction():
                    conn.execute("INSERT INTO f034_atom_probe VALUES (2)")
                    conn.execute("INSERT INTO f034_atom_probe VALUES (1)")
        rows = [row[0] for row in conn.execute("SELECT id FROM f034_atom_probe ORDER BY id")]
        assert rows == [1]
        # 连接未进入 aborted 状态：还能继续写
        conn.execute("INSERT INTO f034_atom_probe VALUES (3)")


async def test_failed_card_create_leaves_no_rows_and_connection_usable(store: PostgresS1CardStore) -> None:
    """证据行非法 → 卡与事件都不落库，随后同卡重试可以成功（不残留半写、不污染连接）。"""
    dsn = _dsn()
    card_id = PREFIX + "create-fail"
    with pytest.raises(ValueError):
        await store.create_card(
            _card(card_id),
            rule_no=4,
            actor=Actor("system", None, "tick_engine"),
            context=CONTEXT,
            idempotency_token="atom-create-1",
            evidence=[{"doc_id": "", "doc_kind": "snapshot", "payload": {}}],
        )
    assert _count_rows(dsn, "SELECT count(*) FROM wms_agent.agent_s1_cards WHERE card_id LIKE %s", (PREFIX + "%",)) == 0
    assert _count_rows(dsn, "SELECT count(*) FROM wms_agent.agent_s1_card_events WHERE card_id LIKE %s", (PREFIX + "%",)) == 0

    created = await store.create_card(
        _card(card_id),
        rule_no=4,
        actor=Actor("system", None, "tick_engine"),
        context=CONTEXT,
        idempotency_token="atom-create-2",
    )
    assert created.card["state"] == "PENDING_ACTION"


async def test_stale_version_transition_keeps_state_and_events(store: PostgresS1CardStore) -> None:
    """CAS 版本不匹配 → 状态/版本/事件数都不变，随后正确版本可以推进。"""
    dsn = _dsn()
    card_id = PREFIX + "cas"
    await store.create_card(
        _card(card_id),
        rule_no=4,
        actor=Actor("system", None, "tick_engine"),
        context=CONTEXT,
        idempotency_token="atom-cas-create",
    )
    with pytest.raises(TransitionConflict):
        await store.transition(
            card_id,
            expected_state="PENDING_ACTION",
            expected_version=9,
            rule_no=5,
            actor=Actor("system", None, "timeout_watcher"),
            context=TransitionContext(NOW + timedelta(minutes=11)),
            idempotency_token="atom-cas-bad",
        )
    assert _count_rows(
        dsn, "SELECT count(*) FROM wms_agent.agent_s1_card_events WHERE card_id = %s", (card_id,)
    ) == 1
    assert _count_rows(
        dsn, "SELECT version FROM wms_agent.agent_s1_cards WHERE card_id = %s", (card_id,)
    ) == 1

    moved = await store.transition(
        card_id,
        expected_state="PENDING_ACTION",
        expected_version=1,
        rule_no=5,
        actor=Actor("system", None, "timeout_watcher"),
        context=TransitionContext(NOW + timedelta(minutes=11)),
        idempotency_token="atom-cas-good",
    )
    assert moved.card["state"] == "ESCALATED"


async def test_snapshot_conflict_keeps_first_row(store: PostgresS1CardStore) -> None:
    """同仓同拍内容冲突时抛 SnapshotConflict，已有行保持第一次写入的内容。"""
    dsn = _dsn()
    tick_at = NOW.replace(minute=0, second=0, microsecond=0)
    base = {
        "snapshot_id": "f034-snapshot-1",
        "warehouse": "F034ATOM",
        "tick_at": tick_at,
        "policy_version": "v1",
        "policy_snapshot": {"version": "v1"},
        "policy_hash": "f" * 64,
        "capability_snapshot": {"axis1_cutoff": "dry_run"},
        "wip_payload": {"DOWN_PICK": 1.0},
        "in_flight_tasks": [],
        "headcount_by_stage": {"DOWN_PICK": 1},
        "expires_at": tick_at + timedelta(days=7),
        "notes": {},
    }
    await store.save_snapshot(dict(base))
    with pytest.raises(SnapshotConflict):
        await store.save_snapshot({**base, "wip_payload": {"DOWN_PICK": 9.0}})
    assert _count_rows(
        dsn,
        "SELECT count(*) FROM wms_agent.agent_s1_snapshots WHERE warehouse = %s AND tick_at = %s",
        ("F034ATOM", tick_at),
    ) == 1
