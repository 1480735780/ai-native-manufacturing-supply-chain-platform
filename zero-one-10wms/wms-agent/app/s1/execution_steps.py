"""S1 Saga 步骤写入路径：``agent_s1_execution_steps`` 的生命周期。

这张表此前**没有任何写入方**：状态机在规则 16 建执行、在后续规则改执行状态，
但「这一步做了什么、键是什么、成没成」从来没落过库。于是 ``S1CompensationReconciler``
永远只能给出 ``ESCALATE NO_STEP_FACTS``——不是它判错，是真的没有可对账的东西。

写入方要守的三条：

1. **一步一行，键唯一。** ``UNIQUE (execution_id, step_seq)`` 是数据库级的；
   重放同一步不新建行，而是把已有行从 ``PENDING``/``RUNNING`` 续上。
2. **状态只能顺着走。** ``RUNNING → SUCCEEDED|FAILED``，反向与跳级都算冲突。
   已经 ``SUCCEEDED`` 再收一次成功不是错误（幂等回放），但要返回 ``False``
   让调用方知道「这次什么都没改」。
3. **执行状态由步骤事实推出来。** ``PARTIAL_FAILED`` 的前提是**既有成步又有败步**；
   ``COMPENSATING`` 的前提是**至少一步成过**（没有成步就没有可补偿的东西）。

步骤行里的 ``idempotency_key`` 存的是**正向键** ``{exec_id}:{step_seq}``
（与 Java ``S1IdempotencyKeys.forwardKey`` 逐字一致），不是补偿键：补偿键要到发起
补偿时才存在，且由 ``comp:`` 前缀区分。对账器查键时会再做一次判别（见
``app/s1/compensation.py`` 的 ``step_lookup_key``），因为拿正向键去查会把
``SUCCEEDED`` 读成「已收敛」——那是最坏的一种假收敛。

SQL 全部参数化；JSON 列用 ``psycopg.types.json.Jsonb`` 适配。
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any

from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
EXECUTION_TABLE = f"{SCHEMA}.agent_s1_executions"
STEP_TABLE = f"{SCHEMA}.agent_s1_execution_steps"

# 与 V016 的默认值/约束对齐。
STEP_PENDING = "PENDING"
STEP_RUNNING = "RUNNING"
STEP_SUCCEEDED = "SUCCEEDED"
STEP_FAILED = "FAILED"

EXEC_RUNNING = "RUNNING"
EXEC_PARTIAL_FAILED = "PARTIAL_FAILED"
EXEC_COMPENSATING = "COMPENSATING"

# 幂等键上限与 ``s1_idempotency_record.idempotency_key VARCHAR(128)`` 对齐。
MAX_KEY_LENGTH = 128
MAX_ERROR_MESSAGE_LENGTH = 512


class StepKeyError(ValueError):
    """步骤号或执行号非法：拼出来的键会被当成另一步。"""


class StepConflict(RuntimeError):
    """步骤状态竞争：CAS 落空，或该步骤已停在别的状态上。"""

    def __init__(self, execution_id: str, step_seq: int, status: str, reason: str) -> None:
        super().__init__(f"{execution_id}#{step_seq} 当前为 {status or 'MISSING'}：{reason}")
        self.execution_id = execution_id
        self.step_seq = step_seq
        self.status = status
        self.reason = reason


def forward_key(execution_id: str, step_seq: int) -> str:
    """正向幂等键 ``{exec_id}:{step_seq}``；与 Java 侧逐字一致。"""
    token = (execution_id or "").strip()
    if not token:
        raise StepKeyError("execution_id 不能为空")
    if isinstance(step_seq, bool) or not isinstance(step_seq, int) or step_seq <= 0:
        raise StepKeyError("step_seq 必须是正整数")
    key = f"{token}:{step_seq}"
    if len(key) > MAX_KEY_LENGTH:
        raise StepKeyError(f"幂等键超长（上限 {MAX_KEY_LENGTH}）：{len(key)}")
    return key


@dataclass(frozen=True)
class StepRow:
    """读出的一行步骤事实。"""

    execution_id: str
    step_seq: int
    action_code: str
    status: str
    idempotency_key: str
    error_code: str | None = None
    error_message: str | None = None


SQL_INSERT_STEP = f"""
    INSERT INTO {STEP_TABLE}
        (execution_id, step_seq, action_code, status, idempotency_key,
         request_hash, started_at, created_at, updated_at)
    VALUES (%s, %s, %s, %s, %s, %s, now(), now(), now())
    ON CONFLICT (execution_id, step_seq) DO NOTHING
"""

SQL_RESUME_STEP = f"""
    UPDATE {STEP_TABLE}
       SET status = %s,
           started_at = COALESCE(started_at, now()),
           updated_at = now()
     WHERE execution_id = %s
       AND step_seq = %s
       AND status = ANY(%s)
"""

SQL_GET_STEP = f"""
    SELECT execution_id, step_seq, action_code, status, idempotency_key, error_code, error_message
      FROM {STEP_TABLE}
     WHERE execution_id = %s
       AND step_seq = %s
"""

SQL_LIST_STEPS = f"""
    SELECT execution_id, step_seq, action_code, status, idempotency_key, error_code, error_message
      FROM {STEP_TABLE}
     WHERE execution_id = %s
     ORDER BY step_seq ASC
"""

SQL_SUCCEED_STEP = f"""
    UPDATE {STEP_TABLE}
       SET status = %s,
           response_snapshot = %s,
           error_code = NULL,
           error_message = NULL,
           completed_at = now(),
           updated_at = now()
     WHERE execution_id = %s
       AND step_seq = %s
       AND status = %s
"""

SQL_FAIL_STEP = f"""
    UPDATE {STEP_TABLE}
       SET status = %s,
           error_code = %s,
           error_message = %s,
           completed_at = now(),
           updated_at = now()
     WHERE execution_id = %s
       AND step_seq = %s
       AND status = %s
"""

# 既有成步又有败步才允许 PARTIAL_FAILED：只有败步是「全败」，只有成步是「还在跑」。
SQL_MARK_PARTIAL_FAILED = f"""
    UPDATE {EXECUTION_TABLE}
       SET status = %s,
           updated_at = now()
     WHERE execution_id = %s
       AND status = %s
       AND EXISTS (SELECT 1 FROM {STEP_TABLE} s
                    WHERE s.execution_id = %s AND s.status = %s)
       AND EXISTS (SELECT 1 FROM {STEP_TABLE} f
                    WHERE f.execution_id = %s AND f.status = %s)
"""

# 没有成步就没有可补偿的东西：COMPENSATING 必须建立在成步事实之上。
SQL_MARK_COMPENSATING = f"""
    UPDATE {EXECUTION_TABLE}
       SET status = %s,
           updated_at = now()
     WHERE execution_id = %s
       AND status = ANY(%s)
       AND EXISTS (SELECT 1 FROM {STEP_TABLE} s
                    WHERE s.execution_id = %s AND s.status = %s)
"""


class PostgresExecutionStepStore:
    """步骤写入路径的 PostgreSQL 实现（每个方法自成一个事务）。"""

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

    # ---------------------------------------------------------------- 写入

    async def begin(
        self,
        execution_id: str,
        step_seq: int,
        action_code: str,
        *,
        request_hash: str | None = None,
    ) -> bool:
        """把一步推进到 ``RUNNING``。

        返回 ``True`` 表示这次真的开了步（新建或从 ``PENDING`` 续上），
        返回 ``False`` 表示它已经在跑——重放同样安全，调用方据此决定要不要再调一次下游。
        """
        key = forward_key(execution_id, step_seq)
        return await asyncio.to_thread(
            self._begin_sync, execution_id, int(step_seq), action_code, key, request_hash
        )

    async def succeed(
        self, execution_id: str, step_seq: int, response_snapshot: Any = None
    ) -> bool:
        """``RUNNING → SUCCEEDED``；已经是 ``SUCCEEDED`` 时返回 ``False``（回放）。"""
        return await asyncio.to_thread(
            self._succeed_sync, execution_id, int(step_seq), response_snapshot
        )

    async def fail(
        self,
        execution_id: str,
        step_seq: int,
        error_code: str,
        error_message: str = "",
    ) -> bool:
        """``RUNNING → FAILED``；已经是 ``FAILED`` 时返回 ``False``。"""
        return await asyncio.to_thread(
            self._fail_sync, execution_id, int(step_seq), error_code, error_message
        )

    async def mark_partial_failed(self, execution_id: str) -> bool:
        """``RUNNING → PARTIAL_FAILED``，前提是既有成步又有败步。"""
        return await asyncio.to_thread(self._mark_partial_failed_sync, execution_id)

    async def mark_compensating(self, execution_id: str) -> bool:
        """``RUNNING|PARTIAL_FAILED → COMPENSATING``，前提是至少一步成过。"""
        return await asyncio.to_thread(self._mark_compensating_sync, execution_id)

    # ---------------------------------------------------------------- 读取

    async def steps(self, execution_id: str) -> list[StepRow]:
        return await asyncio.to_thread(self._steps_sync, execution_id)

    # ---------------------------------------------------------------- 同步实现

    def _begin_sync(
        self,
        execution_id: str,
        step_seq: int,
        action_code: str,
        key: str,
        request_hash: str | None,
    ) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            try:
                cur.execute(
                    SQL_INSERT_STEP,
                    (execution_id, step_seq, action_code, STEP_RUNNING, key, request_hash),
                )
            except Exception as exc:  # noqa: BLE001 - 只翻译外键，其它原样抛出
                if exc.__class__.__name__ == "ForeignKeyViolation":
                    raise StepConflict(
                        execution_id, step_seq, "", "执行不存在（步骤不能挂在空气上）"
                    ) from exc
                raise
            if cur.rowcount == 1:
                conn.commit()
                return True
            # 行已存在：只有 PENDING/RUNNING 能续，其余状态说明这一步已经走完了。
            cur.execute(
                SQL_RESUME_STEP,
                (STEP_RUNNING, execution_id, step_seq, [STEP_PENDING, STEP_RUNNING]),
            )
            resumed = cur.rowcount == 1
            conn.commit()
            if resumed:
                return False
            raise StepConflict(
                execution_id, step_seq, self._status(conn, execution_id, step_seq), "步骤已结束，不能重开"
            )

    def _succeed_sync(self, execution_id: str, step_seq: int, snapshot: Any) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            from psycopg.types.json import Jsonb

            cur.execute(
                SQL_SUCCEED_STEP,
                (
                    STEP_SUCCEEDED,
                    Jsonb(snapshot) if snapshot is not None else None,
                    execution_id,
                    step_seq,
                    STEP_RUNNING,
                ),
            )
            changed = cur.rowcount == 1
            conn.commit()
            if changed:
                return True
            status = self._status(conn, execution_id, step_seq)
            if status == STEP_SUCCEEDED:
                return False
            raise StepConflict(execution_id, step_seq, status, "只有 RUNNING 能置成功")

    def _fail_sync(self, execution_id: str, step_seq: int, code: str, message: str) -> bool:
        text = (message or "")[:MAX_ERROR_MESSAGE_LENGTH]
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                SQL_FAIL_STEP,
                (STEP_FAILED, code, text, execution_id, step_seq, STEP_RUNNING),
            )
            changed = cur.rowcount == 1
            conn.commit()
            if changed:
                return True
            status = self._status(conn, execution_id, step_seq)
            if status == STEP_FAILED:
                return False
            raise StepConflict(execution_id, step_seq, status, "只有 RUNNING 能置失败")

    def _mark_partial_failed_sync(self, execution_id: str) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                SQL_MARK_PARTIAL_FAILED,
                (
                    EXEC_PARTIAL_FAILED,
                    execution_id,
                    EXEC_RUNNING,
                    execution_id,
                    STEP_SUCCEEDED,
                    execution_id,
                    STEP_FAILED,
                ),
            )
            changed = cur.rowcount == 1
            conn.commit()
        return changed

    def _mark_compensating_sync(self, execution_id: str) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                SQL_MARK_COMPENSATING,
                (
                    EXEC_COMPENSATING,
                    execution_id,
                    [EXEC_RUNNING, EXEC_PARTIAL_FAILED],
                    execution_id,
                    STEP_SUCCEEDED,
                ),
            )
            changed = cur.rowcount == 1
            conn.commit()
        return changed

    def _steps_sync(self, execution_id: str) -> list[StepRow]:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(SQL_LIST_STEPS, (execution_id,))
            return [_row(row) for row in cur.fetchall()]

    @staticmethod
    def _status(conn, execution_id: str, step_seq: int) -> str:
        with conn.cursor() as cur:
            cur.execute(SQL_GET_STEP, (execution_id, step_seq))
            row = cur.fetchone()
        return str(row["status"]) if row else ""


def _row(row: Any) -> StepRow:
    return StepRow(
        execution_id=str(row["execution_id"]),
        step_seq=int(row["step_seq"]),
        action_code=str(row["action_code"]),
        status=str(row["status"]),
        idempotency_key=str(row["idempotency_key"]),
        error_code=row.get("error_code"),
        error_message=row.get("error_message"),
    )
