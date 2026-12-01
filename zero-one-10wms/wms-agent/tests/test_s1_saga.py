"""Saga 调度器的真实 PG 契约。

覆盖：按序推进并落库、失败即停、逆序补偿、补偿失败不上抛、续跑不重复调用。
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
    STEP_FAILED,
    STEP_SUCCEEDED,
    PostgresExecutionStepStore,
)
from app.s1.saga import (
    EXECUTION_COMPENSATING,
    EXECUTION_PARTIAL_FAILED,
    EXECUTION_RUNNING,
    SagaRunner,
    SagaStep,
)
from app.storage.postgres import normalize_dsn

PREFIX = "s1-saga-test-"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG Saga 契约")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return normalize_dsn(dsn)


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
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


def _exec_status(dsn: str, execution_id: str) -> str:
    import psycopg

    with psycopg.connect(dsn) as conn:
        return conn.execute(
            "SELECT status FROM wms_agent.agent_s1_executions WHERE execution_id = %s",
            (execution_id,),
        ).fetchone()[0]


@pytest.fixture
async def store():
    dsn = _dsn()
    await asyncio.to_thread(_cleanup, dsn)
    value = PostgresExecutionStepStore(dsn)
    try:
        yield value
    finally:
        await asyncio.to_thread(_cleanup, dsn)


class _Recorder:
    """记录调用顺序，并按剧本抛错。"""

    def __init__(self, *, fail_at: int | None = None, compensate_fail_at: int | None = None) -> None:
        self.calls: list[str] = []
        self.compensations: list[int] = []
        self.fail_at = fail_at
        self.compensate_fail_at = compensate_fail_at

    def step(self, seq: int, *, compensable: bool = True) -> SagaStep:
        async def invoke():
            self.calls.append(f"invoke:{seq}")
            if self.fail_at == seq:
                raise RuntimeError(f"下游第 {seq} 步挂了")
            return {"seq": seq, "ok": True}

        async def compensate():
            self.compensations.append(seq)
            if self.compensate_fail_at == seq:
                raise RuntimeError(f"补偿第 {seq} 步挂了")

        return SagaStep(
            step_seq=seq,
            action_code="OUTSOURCE_CALL",
            invoke=invoke,
            compensate=compensate if compensable else None,
        )


# ------------------------------------------------------------------ 顺利路径


async def test_all_steps_succeed_keeps_execution_running(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn)
    recorder = _Recorder()

    result = await SagaRunner(store).run(
        execution, [recorder.step(1), recorder.step(2), recorder.step(3)]
    )

    assert recorder.calls == ["invoke:1", "invoke:2", "invoke:3"]
    assert result.completed is True
    assert result.execution_state == EXECUTION_RUNNING
    assert result.succeeded == [1, 2, 3]
    assert result.compensated == []
    assert _exec_status(dsn, execution) == EXEC_RUNNING
    rows = await store.steps(execution)
    assert [row.status for row in rows] == [STEP_SUCCEEDED] * 3


async def test_snapshot_is_persisted_on_success(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-SNAP")
    recorder = _Recorder()

    await SagaRunner(store).run(execution, [recorder.step(1)])

    import psycopg

    with psycopg.connect(dsn) as conn:
        snapshot = conn.execute(
            "SELECT response_snapshot FROM wms_agent.agent_s1_execution_steps "
            "WHERE execution_id = %s AND step_seq = 1",
            (execution,),
        ).fetchone()[0]
    assert snapshot["ok"] is True


# ------------------------------------------------------------------ 失败路径


async def test_failure_stops_later_steps(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-STOP")
    recorder = _Recorder(fail_at=2)

    result = await SagaRunner(store).run(
        execution, [recorder.step(1), recorder.step(2), recorder.step(3)]
    )

    assert recorder.calls == ["invoke:1", "invoke:2"]
    assert result.completed is False
    assert result.failed == 2
    assert "下游第 2 步挂了" in result.error_message
    assert _exec_status(dsn, execution) == EXEC_COMPENSATING


async def test_failure_compensates_succeeded_steps_in_reverse(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-REV")
    recorder = _Recorder(fail_at=3)

    result = await SagaRunner(store).run(
        execution, [recorder.step(1), recorder.step(2), recorder.step(3)]
    )

    # 逆序：先补偿 2 再补偿 1；失败的 3 不补偿。
    assert recorder.compensations == [2, 1]
    assert result.compensated == [2, 1]
    assert result.compensation_errors == {}


async def test_compensation_error_is_reported_not_raised(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-CERR")
    recorder = _Recorder(fail_at=2, compensate_fail_at=1)

    result = await SagaRunner(store).run(execution, [recorder.step(1), recorder.step(2)])

    assert result.compensation_errors.keys() == {1}
    assert "补偿第 1 步挂了" in result.compensation_errors[1]
    assert result.compensated == []
    # 交给对账器：状态停在补偿中，而不是悄悄回到正常。
    assert _exec_status(dsn, execution) == EXEC_COMPENSATING


async def test_disabled_compensation_leaves_partial_failed(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-OFF")
    recorder = _Recorder(fail_at=2)

    result = await SagaRunner(store).run(
        execution, [recorder.step(1), recorder.step(2)], compensate_on_failure=False
    )

    assert recorder.compensations == []
    assert result.execution_state == EXECUTION_PARTIAL_FAILED
    assert _exec_status(dsn, execution) == EXEC_PARTIAL_FAILED


async def test_steps_without_compensation_stay_partial_failed(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-NOC")
    recorder = _Recorder(fail_at=2)

    result = await SagaRunner(store).run(
        execution, [recorder.step(1, compensable=False), recorder.step(2)]
    )

    assert result.execution_state == EXECUTION_PARTIAL_FAILED
    assert _exec_status(dsn, execution) == EXEC_PARTIAL_FAILED


# ------------------------------------------------------------------ 续跑


async def test_resume_skips_already_succeeded_steps(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-RESUME")
    await store.begin(execution, 1, "OUTSOURCE_CALL")
    await store.succeed(execution, 1, {"seq": 1})
    recorder = _Recorder()

    result = await SagaRunner(store).run(execution, [recorder.step(1), recorder.step(2)])

    assert recorder.calls == ["invoke:2"]
    assert result.completed is True
    assert result.succeeded == [1, 2]


async def test_failed_step_is_not_flipped_to_success_on_resume(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-REF")
    await store.begin(execution, 2, "OUTSOURCE_CALL")
    await store.fail(execution, 2, "DOWNSTREAM_500", "上一次就失败了")
    recorder = _Recorder()

    result = await SagaRunner(store).run(execution, [recorder.step(1), recorder.step(2)])

    assert result.failed == 2
    assert result.error_code == "DOWNSTREAM_500"
    assert recorder.calls == ["invoke:1"]
    rows = await store.steps(execution)
    assert next(row for row in rows if row.step_seq == 2).status == STEP_FAILED


# ------------------------------------------------------------------ 入参校验


async def test_duplicate_step_seq_is_rejected(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-DUP")
    recorder = _Recorder()

    with pytest.raises(ValueError):
        await SagaRunner(store).run(execution, [recorder.step(1), recorder.step(1)])


async def test_empty_steps_is_rejected(store) -> None:
    dsn = _dsn()
    execution = _seed_execution(dsn, f"{PREFIX}E-EMPTY")

    with pytest.raises(ValueError):
        await SagaRunner(store).run(execution, [])
