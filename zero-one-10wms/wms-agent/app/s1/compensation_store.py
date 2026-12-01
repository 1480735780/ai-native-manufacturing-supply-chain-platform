"""跨库补偿对账的 PG 适配层（`S1CompensationReconciler` 的读写端）。

三张表里只有两处会被写：``agent_s1_executions.status``（``COMPENSATING`` →
``COMPENSATED``，带 CAS）与 ``agent_s1_execution_steps``（步骤级收敛/卡住证据）。
两者在**同一事务**里提交：执行已收敛但步骤没记，等于把「哪几步补偿过」的证据丢了，
下一次人工复盘就只能靠猜。

SQL 全部参数化；``ANY(%s)`` 传 Python list 由 psycopg 适配成 PostgreSQL 数组。
"""

from __future__ import annotations

import asyncio
from datetime import datetime
from typing import Any, Sequence

from app.s1.compensation import (
    EXECUTION_STATUS_COMPENSATING,
    EXECUTION_STATUS_COMPENSATED,
    ExecutionFact,
    StepFact,
)
from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
EXECUTION_TABLE = f"{SCHEMA}.agent_s1_executions"
STEP_TABLE = f"{SCHEMA}.agent_s1_execution_steps"

# 只取待对账的执行；按 updated_at 升序，最久没动的先处理。
SQL_LIST_COMPENSATING = f"""
    SELECT execution_id, card_id, status, updated_at
      FROM {EXECUTION_TABLE}
     WHERE status = %s
     ORDER BY updated_at ASC, execution_id ASC
     LIMIT %s
"""

SQL_STEPS_BY_EXECUTIONS = f"""
    SELECT execution_id, step_seq, action_code, status, idempotency_key
      FROM {STEP_TABLE}
     WHERE execution_id = ANY(%s)
     ORDER BY execution_id ASC, step_seq ASC
"""

SQL_GET_EXECUTION = f"""
    SELECT execution_id, card_id, status, updated_at
      FROM {EXECUTION_TABLE}
     WHERE execution_id = %s
"""

SQL_MARK_COMPENSATED = f"""
    UPDATE {EXECUTION_TABLE}
       SET status = %s,
           updated_at = now()
     WHERE execution_id = %s
       AND status = %s
"""

SQL_MARK_STEPS_COMPENSATED = f"""
    UPDATE {STEP_TABLE}
       SET status = %s,
           completed_at = COALESCE(completed_at, now()),
           updated_at = now()
     WHERE execution_id = %s
       AND step_seq = ANY(%s)
"""

SQL_MARK_STEP_STUCK = f"""
    UPDATE {STEP_TABLE}
       SET status = 'COMPENSATION_STUCK',
           error_code = 'COMPENSATION_STUCK',
           error_message = %s,
           updated_at = now()
     WHERE execution_id = %s
       AND step_seq = %s
       AND status <> 'COMPENSATION_STUCK'
"""


class PostgresCompensationStore:
    """`ExecutionReader` + `ExecutionWriter` 的 PostgreSQL 实现。"""

    def __init__(
        self,
        dsn: str,
        *,
        connect_timeout: int = 3,
        statement_timeout_ms: int = 3000,
    ) -> None:
        self._dsn = normalize_dsn(dsn)
        self._connect_timeout = connect_timeout
        self._statement_timeout_ms = statement_timeout_ms

    def _connect(self):
        import psycopg
        from psycopg.rows import dict_row

        return psycopg.connect(
            self._dsn,
            connect_timeout=self._connect_timeout,
            options=f"-c statement_timeout={self._statement_timeout_ms}",
            row_factory=dict_row,
        )

    async def list_compensating(self, limit: int) -> list[ExecutionFact]:
        return await asyncio.to_thread(self._list_compensating_sync, max(1, int(limit)))

    async def get_execution(self, execution_id: str) -> ExecutionFact | None:
        return await asyncio.to_thread(self._get_execution_sync, execution_id)

    async def mark_converged(
        self, execution_id: str, steps: Sequence[int]
    ) -> bool:
        return await asyncio.to_thread(
            self._mark_converged_sync, execution_id, sorted(int(n) for n in steps)
        )

    async def mark_stuck(
        self, execution_id: str, step_seq: int, reason: str
    ) -> None:
        await asyncio.to_thread(
            self._mark_stuck_sync, execution_id, int(step_seq), reason
        )

    def _list_compensating_sync(self, limit: int) -> list[ExecutionFact]:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(SQL_LIST_COMPENSATING, (EXECUTION_STATUS_COMPENSATING, limit))
            rows = cur.fetchall()
            if not rows:
                return []
            ids = [row["execution_id"] for row in rows]
            cur.execute(SQL_STEPS_BY_EXECUTIONS, (ids,))
            by_execution: dict[str, list[StepFact]] = {key: [] for key in ids}
            for row in cur.fetchall():
                by_execution.setdefault(row["execution_id"], []).append(_step(row))
        return [_execution(row, by_execution.get(row["execution_id"], [])) for row in rows]

    def _get_execution_sync(self, execution_id: str) -> ExecutionFact | None:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(SQL_GET_EXECUTION, (execution_id,))
            row = cur.fetchone()
            if row is None:
                return None
            cur.execute(SQL_STEPS_BY_EXECUTIONS, ([execution_id],))
            steps = [_step(item) for item in cur.fetchall()]
        return _execution(row, steps)

    def _mark_converged_sync(self, execution_id: str, steps: Sequence[int]) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                SQL_MARK_COMPENSATED,
                (EXECUTION_STATUS_COMPENSATED, execution_id, EXECUTION_STATUS_COMPENSATING),
            )
            if cur.rowcount != 1:
                # CAS 落空：别人已经收敛，或者执行被改走了。整笔回滚，不记步骤。
                conn.rollback()
                return False
            if steps:
                cur.execute(
                    SQL_MARK_STEPS_COMPENSATED,
                    (EXECUTION_STATUS_COMPENSATED, execution_id, list(steps)),
                )
            conn.commit()
        return True

    def _mark_stuck_sync(self, execution_id: str, step_seq: int, reason: str) -> None:
        detail = (reason or "")[:512]
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(SQL_MARK_STEP_STUCK, (detail, execution_id, step_seq))
            conn.commit()


def _step(row: Any) -> StepFact:
    return StepFact(
        step_seq=int(row["step_seq"]),
        action_code=str(row["action_code"]),
        status=str(row["status"]),
        idempotency_key=row.get("idempotency_key"),
    )


def _execution(row: Any, steps: Sequence[StepFact]) -> ExecutionFact:
    updated: datetime | None = row.get("updated_at")
    return ExecutionFact(
        execution_id=str(row["execution_id"]),
        card_id=str(row["card_id"]),
        status=str(row["status"]),
        updated_at=updated,
        steps=tuple(steps),
    )
