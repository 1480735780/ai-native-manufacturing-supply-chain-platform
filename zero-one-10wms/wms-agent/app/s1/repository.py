"""S1 卡片 PG 仓储：CAS 状态/版本、执行状态与审计事件同事务落库。"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, replace
from typing import Any, Mapping

from app.s1.state_machine import (
    Actor,
    IdempotencyConflict,
    StateMachineError,
    TransitionConflict,
    TransitionContext,
    request_hash,
    resolve_transition,
    utc_now,
)
from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
CARD_COLUMNS = (
    "card_id", "snapshot_id", "snapshot_summary", "warehouse", "axis", "card_type",
    "priority", "risk_level", "origin_role", "current_owner_role", "current_owner_user_id",
    "cus_code", "team_code", "fingerprint", "state", "version", "evidence_checklist",
    "evidence_complete", "formula_trace", "plans", "selected_plan_id", "data_source_badge",
    "escalate_at", "fallback_at", "claim_deadline_at", "escalation_level",
    "timeout_fallback_action", "cooldown_until", "verify_due_at", "verify_status",
    "created_at", "updated_at",
)
JSON_CARD_COLUMNS = frozenset(
    {"snapshot_summary", "evidence_checklist", "formula_trace", "plans"}
)


@dataclass(frozen=True)
class TransitionResult:
    card: dict[str, Any]
    event: dict[str, Any]
    replayed: bool


class PostgresS1CardStore:
    def __init__(self, dsn: str, *, connect_timeout: int = 3, statement_timeout_ms: int = 3000) -> None:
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

    async def ensure_schema(self) -> bool:
        from app.scan.repository import PostgresScanStore

        return await PostgresScanStore(self._dsn).ensure_schema()

    async def create_card(
        self,
        card: Mapping[str, Any],
        *,
        rule_no: int,
        actor: Actor,
        context: TransitionContext,
        idempotency_token: str,
    ) -> TransitionResult:
        return await asyncio.to_thread(
            self._create_card_sync,
            dict(card),
            rule_no=rule_no,
            actor=actor,
            context=context,
            idempotency_token=idempotency_token,
        )

    async def transition(
        self,
        card_id: str,
        *,
        expected_state: str,
        expected_version: int,
        rule_no: int,
        actor: Actor,
        context: TransitionContext,
        idempotency_token: str,
        target_state: str | None = None,
    ) -> TransitionResult:
        return await asyncio.to_thread(
            self._transition_sync,
            card_id,
            expected_state=expected_state,
            expected_version=expected_version,
            rule_no=rule_no,
            actor=actor,
            context=context,
            idempotency_token=idempotency_token,
            target_state=target_state,
        )

    async def get_card(self, card_id: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._get_card_sync, card_id)

    def _get_card_sync(self, card_id: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            return conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE card_id = %s",
                (card_id,),
            ).fetchone()

    def _create_card_sync(
        self,
        card: dict[str, Any],
        *,
        rule_no: int,
        actor: Actor,
        context: TransitionContext,
        idempotency_token: str,
    ) -> TransitionResult:
        self._validate_token(idempotency_token)
        card_id = str(card.get("card_id") or "")
        if not card_id:
            raise StateMachineError("card_id 不能为空")
        digest = request_hash(
            {"op": "create", "card": card, "ruleNo": rule_no, "actor": actor, "context": context}
        )
        with self._connect() as conn:
            with conn.transaction():
                replay = self._find_event(conn, card_id, idempotency_token)
                if replay is not None:
                    self._assert_same_request(replay, digest)
                    existing = conn.execute(
                        f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE card_id = %s",
                        (card_id,),
                    ).fetchone()
                    if existing is None:
                        raise TransitionConflict("幂等事件存在但卡片不存在")
                    return TransitionResult(existing, replay, True)

                resolved = resolve_transition(
                    {"state": None}, rule_no=rule_no, actor=actor, context=context
                )
                values = {column: card.get(column) for column in CARD_COLUMNS}
                values.update(
                    state=resolved.target_state,
                    version=1,
                    created_at=utc_now(context.now),
                    updated_at=utc_now(context.now),
                )
                for key, value in resolved.side_effects.items():
                    if key in CARD_COLUMNS:
                        values[key] = value
                values.setdefault("snapshot_summary", {})
                values.setdefault("evidence_complete", False)
                values.setdefault("escalation_level", 0)
                inserted = self._insert_card(conn, values)
                if inserted is None:
                    existing = conn.execute(
                        f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE card_id = %s FOR UPDATE",
                        (card_id,),
                    ).fetchone()
                    replay = self._find_event(conn, card_id, idempotency_token)
                    if replay is not None and existing is not None:
                        self._assert_same_request(replay, digest)
                        return TransitionResult(existing, replay, True)
                    raise TransitionConflict("card_id 已存在且不是同一幂等请求")
                event = self._insert_event(
                    conn,
                    card_id=card_id,
                    from_state=None,
                    resolved=resolved,
                    actor=actor,
                    context=context,
                    idempotency_token=idempotency_token,
                    request_hash=digest,
                )
                return TransitionResult(inserted, event, False)

    def _transition_sync(
        self,
        card_id: str,
        *,
        expected_state: str,
        expected_version: int,
        rule_no: int,
        actor: Actor,
        context: TransitionContext,
        idempotency_token: str,
        target_state: str | None,
    ) -> TransitionResult:
        self._validate_token(idempotency_token)
        digest = request_hash(
            {
                "op": "transition",
                "cardId": card_id,
                "expectedState": expected_state,
                "expectedVersion": expected_version,
                "ruleNo": rule_no,
                "targetState": target_state,
                "actor": actor,
                "context": context,
            }
        )
        with self._connect() as conn:
            with conn.transaction():
                replay = self._find_event(conn, card_id, idempotency_token)
                if replay is not None:
                    self._assert_same_request(replay, digest)
                    existing = conn.execute(
                        f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE card_id = %s",
                        (card_id,),
                    ).fetchone()
                    if existing is None:
                        raise TransitionConflict("幂等事件存在但卡片不存在")
                    return TransitionResult(existing, replay, True)

                current = conn.execute(
                    f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE card_id = %s FOR UPDATE",
                    (card_id,),
                ).fetchone()
                if current is None:
                    raise TransitionConflict("卡片不存在")
                replay = self._find_event(conn, card_id, idempotency_token)
                if replay is not None:
                    self._assert_same_request(replay, digest)
                    return TransitionResult(current, replay, True)
                if rule_no == 23:
                    execution_row = conn.execute(
                        f"SELECT undoable_until FROM {SCHEMA}.agent_s1_executions "
                        "WHERE execution_id = %s AND card_id = %s FOR UPDATE",
                        (context.execution_id, card_id),
                    ).fetchone()
                    if execution_row is None:
                        raise TransitionConflict("撤销执行不属于该卡片")
                    context = replace(context, undoable_until=execution_row["undoable_until"])
                if current["state"] != expected_state or int(current["version"]) != expected_version:
                    raise TransitionConflict("卡片状态或版本已变化")
                resolved = resolve_transition(
                    current,
                    rule_no=rule_no,
                    actor=actor,
                    context=context,
                    target_state=target_state,
                )
                changes: dict[str, Any] = {
                    "state": resolved.target_state,
                    "version": expected_version + 1,
                    "updated_at": utc_now(context.now),
                }
                for key, value in resolved.side_effects.items():
                    if key in CARD_COLUMNS:
                        changes[key] = value
                assignments = ", ".join(f"{column} = %s" for column in changes)
                params = [self._adapt_value(column, value) for column, value in changes.items()]
                params.extend((card_id, expected_state, expected_version))
                updated = conn.execute(
                    f"UPDATE {SCHEMA}.agent_s1_cards SET {assignments} "
                    "WHERE card_id = %s AND state = %s AND version = %s RETURNING *",
                    tuple(params),
                ).fetchone()
                if updated is None:
                    raise TransitionConflict("CAS 更新失败")
                self._apply_execution(conn, resolved, context, card_id)
                event = self._insert_event(
                    conn,
                    card_id=card_id,
                    from_state=expected_state,
                    resolved=resolved,
                    actor=actor,
                    context=context,
                    idempotency_token=idempotency_token,
                    request_hash=digest,
                )
                return TransitionResult(updated, event, False)

    def _insert_card(self, conn, values: Mapping[str, Any]) -> dict[str, Any] | None:
        columns = [column for column in CARD_COLUMNS if values.get(column) is not None]
        placeholders = ", ".join(["%s"] * len(columns))
        params = [self._adapt_value(column, values[column]) for column in columns]
        return conn.execute(
            f"INSERT INTO {SCHEMA}.agent_s1_cards ({', '.join(columns)}) "
            f"VALUES ({placeholders}) ON CONFLICT (card_id) DO NOTHING RETURNING *",
            tuple(params),
        ).fetchone()

    def _apply_execution(self, conn, resolved, context: TransitionContext, card_id: str) -> None:
        if resolved.rule_no == 16:
            execution = context.execution or {}
            required = ("execution_id", "action_code", "trigger_channel", "execution_mode", "target_scope_hash")
            if any(not execution.get(key) for key in required):
                raise StateMachineError("规则 16 的 execution 事实不完整")
            from psycopg.types.json import Jsonb

            try:
                conn.execute(
                    f"""
                    INSERT INTO {SCHEMA}.agent_s1_executions
                        (execution_id, card_id, action_code, plan_id, trigger_channel,
                         execution_mode, approver_user_id, approver_role,
                         approval_snapshot_hash, target_scope_hash, status, undoable_until,
                         hard_rule_report, created_at, updated_at)
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, 'RUNNING', %s, %s, %s, %s)
                    """,
                    (
                        execution["execution_id"], card_id,
                        execution["action_code"], execution.get("plan_id"),
                        execution["trigger_channel"], execution["execution_mode"],
                        execution.get("approver_user_id"), execution.get("approver_role"),
                        execution.get("approval_snapshot_hash"), execution["target_scope_hash"],
                        execution.get("undoable_until"), Jsonb(execution.get("hard_rule_report") or {}),
                        utc_now(context.now), utc_now(context.now),
                    ),
                )
            except Exception as exc:
                if exc.__class__.__name__ == "UniqueViolation":
                    raise TransitionConflict("同一卡片已有活动执行") from exc
                raise
            return
        if not resolved.execution_id or not resolved.execution_status:
            return
        updated = conn.execute(
            f"UPDATE {SCHEMA}.agent_s1_executions SET status = %s, updated_at = %s "
            "WHERE execution_id = %s AND card_id = %s AND status = ANY(%s)",
            (
                resolved.execution_status,
                utc_now(context.now),
                resolved.execution_id,
                card_id,
                list(resolved.expected_execution_statuses),
            ),
        )
        if updated.rowcount != 1:
            raise TransitionConflict("执行状态竞争或不存在")

    def _insert_event(
        self,
        conn,
        *,
        card_id: str,
        from_state: str | None,
        resolved,
        actor: Actor,
        context: TransitionContext,
        idempotency_token: str,
        request_hash: str,
    ) -> dict[str, Any]:
        from psycopg.types.json import Jsonb

        causes = {
            "ruleNo": resolved.rule_no,
            "causes": list(resolved.causes),
            "executionId": resolved.execution_id,
        }
        return conn.execute(
            f"""
            INSERT INTO {SCHEMA}.agent_s1_card_events
                (card_id, from_state, to_state, actor_type, actor_user_id, actor_role,
                 idempotency_token, request_hash, reject_category, site_causes, note, created_at)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            RETURNING *
            """,
            (
                card_id, from_state, resolved.target_state, actor.type, actor.user_id, actor.role,
                idempotency_token, request_hash, resolved.reject_category, Jsonb(causes),
                resolved.note, utc_now(context.now),
            ),
        ).fetchone()

    @staticmethod
    def _find_event(conn, card_id: str, token: str) -> dict[str, Any] | None:
        return conn.execute(
            f"SELECT * FROM {SCHEMA}.agent_s1_card_events "
            "WHERE card_id = %s AND idempotency_token = %s",
            (card_id, token),
        ).fetchone()

    @staticmethod
    def _assert_same_request(event: Mapping[str, Any], digest: str) -> None:
        if event.get("request_hash") != digest:
            raise IdempotencyConflict("同一幂等令牌被用于不同请求")

    @staticmethod
    def _validate_token(token: str) -> None:
        if not isinstance(token, str) or not token.strip() or len(token.strip()) > 128:
            raise StateMachineError("idempotency_token 必须为 1~128 字符")

    @staticmethod
    def _adapt_value(column: str, value: Any) -> Any:
        if column in JSON_CARD_COLUMNS and value is not None:
            from psycopg.types.json import Jsonb

            return Jsonb(value)
        return value
