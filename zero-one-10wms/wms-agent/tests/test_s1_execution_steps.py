"""S1 Saga 步骤写入路径的真实 PG 契约。

覆盖三件事：一步一行且键合法、状态只能顺着走、执行状态由步骤事实推出来。
没有 ``WMS_AGENT_TEST_DB_URL`` 时整组跳过（与 ``test_s1_card_store.py`` 同约定）。
"""

from __future__ import annotations

import asyncio
import os

import pytest

from app.s1.execution_steps import (
    EXEC_COMPENSATING,
    EXEC_PARTIAL_FAILED,
    EXEC_RUNNING,
    MAX_ERROR_MESSAGE_LENGTH,
    STEP_FAILED,
    STEP_RUNNING,
    STEP_SUCCEEDED,
    PostgresExecutionStepStore,
    StepConflict,
    StepKeyError,
    forward_key,
)
from app.storage.postgres import normalize_dsn

PREFIX = "s1-step-test-"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 步骤写入契约")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return normalize_dsn(dsn)


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        # 先按卡号圈出本轮造的执行，再按执行号兜一层：上一轮崩在中途的残留也能被收掉。
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_execution_steps WHERE execution_id IN "
            "(SELECT execution_id FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s)"
            " OR execution_id LIKE %s",
            (PREFIX + "%", PREFIX + "%"),
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_executions WHERE card_id LIKE %s OR execution_id LIKE %s",
            (PREFIX + "%", PREFIX + "%"),
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE card_id LIKE %s", (PREFIX + "%",))


def _seed_execution(dsn: str, execution_id: str = f"{PREFIX}E-1", status: str = EXEC_RUNNING) -> str:
    """建一张卡 + 一条执行；返回 execution_id。"""
    import psycopg

    card_id = f"{PREFIX}C-{execution_id.rsplit('-', 1)[-1]}"
    with psycopg.connect(dsn) as conn:
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_cards
                (card_id, snapshot_id, warehouse, axis, card_type, fingerprint, state)
            VALUES (%s, %s, %s, %s, %s, %s, %s)
            ON CONFLICT (card_id) DO NOTHING
            """,
            (card_id, f"{PREFIX}SNAP", "WH-01", "A1", "OPS", f"{PREFIX}FP", "PENDING_ACTION"),
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
            """,
            (execution_id, card_id, "OUTSOURCE_CALL", "MANUAL", "dry_run", "h", status, "{}"),
        )
    return execution_id


@pytest.fixture
async def store():
    dsn = _dsn()
    await asyncio.to_thread(_cleanup, dsn)
    value = PostgresExecutionStepStore(dsn)
    try:
        yield value
    finally:
        await asyncio.to_thread(_cleanup, dsn)


def _exec_status(dsn: str, execution_id: str) -> str:
    import psycopg

    with psycopg.connect(dsn) as conn:
        return conn.execute(
            "SELECT status FROM wms_agent.agent_s1_executions WHERE execution_id = %s",
            (execution_id,),
        ).fetchone()[0]


# ------------------------------------------------------------------ 键的形状


def test_forward_key_is_exec_id_and_seq() -> None:
    assert forward_key("EXEC-1", 3) == "EXEC-1:3"


def test_forward_key_rejects_blank_exec() -> None:
    with pytest.raises(StepKeyError):
        forward_key("  ", 1)


@pytest.mark.parametrize("seq", [0, -1])
def test_forward_key_rejects_non_positive_seq(seq: int) -> None:
    with pytest.raises(StepKeyError):
        forward_key("EXEC-1", seq)


def test_forward_key_rejects_bool_seq() -> None:
    with pytest.raises(StepKeyError):
        forward_key("EXEC-1", True)


def test_forward_key_rejects_overlong_key() -> None:
    with pytest.raises(StepKeyError):
        forward_key("X" * 128, 1)


# ------------------------------------------------------------------ 生命周期


async def test_begin_marks_step_running_with_forward_key(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())

    assert await store.begin(execution_id, 1, "OUTSOURCE_CALL") is True

    steps = await store.steps(execution_id)
    assert len(steps) == 1
    assert steps[0].status == STEP_RUNNING
    assert steps[0].idempotency_key == f"{execution_id}:1"


async def test_begin_twice_keeps_single_row(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())

    assert await store.begin(execution_id, 1, "OUTSOURCE_CALL") is True
    assert await store.begin(execution_id, 1, "OUTSOURCE_CALL") is False

    assert len(await store.steps(execution_id)) == 1


async def test_begin_on_finished_step_conflicts(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.succeed(execution_id, 1, {"dispatchId": "OSD-1"})

    with pytest.raises(StepConflict) as caught:
        await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    assert caught.value.status == STEP_SUCCEEDED


async def test_begin_without_execution_conflicts(store) -> None:
    with pytest.raises(StepConflict) as caught:
        await store.begin(f"{PREFIX}MISSING", 1, "OUTSOURCE_CALL")
    assert "执行不存在" in caught.value.reason


async def test_succeed_is_idempotent(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")

    assert await store.succeed(execution_id, 1, {"dispatchId": "OSD-1"}) is True
    assert await store.succeed(execution_id, 1, {"dispatchId": "OSD-1"}) is False
    assert (await store.steps(execution_id))[0].status == STEP_SUCCEEDED


async def test_fail_records_error_and_is_idempotent(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")

    assert await store.fail(execution_id, 1, "OUTSOURCE_REJECTED", "仓库不符") is True
    assert await store.fail(execution_id, 1, "OUTSOURCE_REJECTED", "仓库不符") is False

    step = (await store.steps(execution_id))[0]
    assert step.status == STEP_FAILED
    assert step.error_code == "OUTSOURCE_REJECTED"
    assert step.error_message == "仓库不符"


async def test_fail_truncates_long_message(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")

    await store.fail(execution_id, 1, "OUTSOURCE_REJECTED", "长" * 900)
    assert len((await store.steps(execution_id))[0].error_message) == MAX_ERROR_MESSAGE_LENGTH


async def test_succeed_on_failed_step_conflicts(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.fail(execution_id, 1, "OUTSOURCE_REJECTED")

    with pytest.raises(StepConflict):
        await store.succeed(execution_id, 1)


# ------------------------------------------------------- 执行状态由事实推出


async def test_partial_failed_needs_both_success_and_failure(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.succeed(execution_id, 1)
    await store.begin(execution_id, 2, "OUTSOURCE_CALL")
    await store.fail(execution_id, 2, "OUTSOURCE_REJECTED")

    assert await store.mark_partial_failed(execution_id) is True
    assert _exec_status(_dsn(), execution_id) == EXEC_PARTIAL_FAILED


async def test_partial_failed_rejects_only_failures(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.fail(execution_id, 1, "OUTSOURCE_REJECTED")

    assert await store.mark_partial_failed(execution_id) is False
    assert _exec_status(_dsn(), execution_id) == EXEC_RUNNING


async def test_compensating_needs_a_successful_step(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.fail(execution_id, 1, "OUTSOURCE_REJECTED")

    assert await store.mark_compensating(execution_id) is False
    assert _exec_status(_dsn(), execution_id) == EXEC_RUNNING


async def test_compensating_from_partial_failed(store) -> None:
    execution_id = await asyncio.to_thread(_seed_execution, _dsn())
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.succeed(execution_id, 1)
    await store.begin(execution_id, 2, "OUTSOURCE_CALL")
    await store.fail(execution_id, 2, "OUTSOURCE_REJECTED")
    await store.mark_partial_failed(execution_id)

    assert await store.mark_compensating(execution_id) is True
    assert _exec_status(_dsn(), execution_id) == EXEC_COMPENSATING
    # 已经是 COMPENSATING，再推一次落空（CAS 语义，不是异常）
    assert await store.mark_compensating(execution_id) is False


async def test_compensating_rejects_finished_execution(store) -> None:
    execution_id = await asyncio.to_thread(
        _seed_execution, _dsn(), f"{PREFIX}E-DONE", "SUCCEEDED"
    )
    await store.begin(execution_id, 1, "OUTSOURCE_CALL")
    await store.succeed(execution_id, 1)

    assert await store.mark_compensating(execution_id) is False
    assert _exec_status(_dsn(), execution_id) == "SUCCEEDED"
