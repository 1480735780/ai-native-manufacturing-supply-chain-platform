"""S1 卡片 PG 仓储：CAS 状态/版本、执行状态与审计事件同事务落库。"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass, replace
from datetime import date, datetime, timedelta, timezone
from typing import Any, Mapping, Sequence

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
TERMINAL_CARD_STATES = ("CLOSED_EXITED", "CLOSED_MANUAL", "CLOSED_CLEARED", "CLOSED_HEALED")
DRAWER_CARD_STATES = (
    "OBSERVING", "PENDING_ACTION", "ESCALATED", "FALLBACK_TRIGGERED", "CLAIMED",
    "VERIFYING", "EXECUTING", "PARTIAL_FAILED", "ESCALATED_RELAPSE",
)
JSON_SNAPSHOT_COLUMNS = frozenset(
    {"wip_payload", "operator_rates", "in_flight_tasks", "slow_budget_hours",
     "policy_snapshot", "capability_snapshot"}
)


@dataclass(frozen=True)
class TransitionResult:
    card: dict[str, Any]
    event: dict[str, Any]
    replayed: bool


class SnapshotConflict(StateMachineError):
    """同仓同拍已存在内容不同的快照。"""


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
        evidence: Sequence[Mapping[str, Any]] = (),
    ) -> TransitionResult:
        return await asyncio.to_thread(
            self._create_card_sync,
            dict(card),
            rule_no=rule_no,
            actor=actor,
            context=context,
            idempotency_token=idempotency_token,
            evidence=[dict(item) for item in evidence],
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

    async def save_snapshot(self, snapshot: Mapping[str, Any]) -> dict[str, Any]:
        return await asyncio.to_thread(self._save_snapshot_sync, dict(snapshot))

    async def save_tick_run(self, row: Mapping[str, Any]) -> bool:
        """记一行单拍运行结果。

        与快照不同，这一行**不参与任何业务判断**，只是把「这一拍跑了没有、
        为什么没出卡、慢在哪一段」留下来。写不进去返回 False，绝不中断调度。
        """
        try:
            return await asyncio.to_thread(self._save_tick_run_sync, dict(row))
        except Exception:  # noqa: BLE001 - 记账失败不得影响 tick
            logger.warning("S1 单拍记账写入失败（不影响调度）", exc_info=True)
            return False

    async def find_active_card(self, warehouse: str, fingerprint: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._find_active_card_sync, warehouse, fingerprint)

    async def append_evidence(self, card_id: str, evidence: Sequence[Mapping[str, Any]]) -> None:
        await asyncio.to_thread(self._append_evidence_sync, card_id, [dict(item) for item in evidence])

    async def list_drawer_cards(
        self,
        *,
        warehouse: str,
        team_codes: list[str] | None = None,
        cus_codes: list[str] | None = None,
        card_types: list[str] | None = None,
        states: list[str] | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> tuple[list[dict[str, Any]], datetime]:
        return await asyncio.to_thread(
            self._list_drawer_cards_sync,
            warehouse=warehouse,
            team_codes=team_codes,
            cus_codes=cus_codes,
            card_types=card_types,
            states=states,
            limit=limit,
            offset=offset,
        )

    async def scoped_team_codes(self, user_id: str, warehouse: str) -> list[str]:
        return await asyncio.to_thread(self._scoped_team_codes_sync, user_id, warehouse)

    async def scoped_customer_codes(self, user_id: str, warehouse: str, role_code: str) -> list[str]:
        return await asyncio.to_thread(self._scoped_customer_codes_sync, user_id, warehouse, role_code)

    async def list_timeout_candidates(self, now: datetime, *, limit: int = 100) -> list[dict[str, Any]]:
        return await asyncio.to_thread(self._list_timeout_candidates_sync, now, limit)

    # ---------------- F-023：tick 租约 / 能力开关 / 运行熔断 ----------------

    async def acquire_tick_lease(
        self, warehouse: str, owner: str, now: datetime, *, lease_seconds: int
    ) -> tuple[bool, int]:
        """CAS 抢租约：只有无租约或租约已过期（崩溃自动释放）才接管，接管时 fencing_token +1。"""
        return await asyncio.to_thread(
            self._acquire_tick_lease_sync, warehouse, owner, now, lease_seconds
        )

    async def renew_tick_lease(
        self,
        warehouse: str,
        owner: str,
        fencing_token: int,
        now: datetime,
        *,
        lease_seconds: int,
    ) -> bool:
        """续约：owner 与 fencing_token 必须同时匹配，否则视为已被接管（不再续）。"""
        return await asyncio.to_thread(
            self._renew_tick_lease_sync, warehouse, owner, fencing_token, now, lease_seconds
        )

    async def release_tick_lease(
        self, warehouse: str, owner: str, fencing_token: int, now: datetime
    ) -> bool:
        """释放租约：置 lease_until=NULL，让下一拍可立即接管。"""
        return await asyncio.to_thread(
            self._release_tick_lease_sync, warehouse, owner, fencing_token, now
        )

    async def load_capability_switches(self, warehouse: str) -> dict[str, str]:
        """返回 {capability_key: execution_mode}；未配置的键不出现在结果里（调用方按 disabled 处理）。"""
        return await asyncio.to_thread(self._load_capability_switches_sync, warehouse)

    async def load_runtime_guard(self, warehouse: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._load_runtime_guard_sync, warehouse)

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
        evidence: Sequence[Mapping[str, Any]],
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
                self._insert_evidence_rows(conn, card_id, evidence)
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

    def _save_tick_run_sync(self, row: dict[str, Any]) -> bool:
        columns = (
            "tick_run_id", "warehouse", "tick_at", "started_at", "finished_at",
            "duration_ms", "fetch_ms", "eval_ms", "persist_ms", "status", "reason",
            "snapshot_saved", "cards_created", "cards_replayed", "blocked", "owner",
        )
        params = [row.get(column) for column in columns]
        placeholders = ", ".join(["%s"] * len(columns))
        with self._connect() as conn:
            conn.execute(
                f"INSERT INTO {SCHEMA}.agent_s1_tick_runs ({', '.join(columns)}) "
                f"VALUES ({placeholders}) ON CONFLICT (tick_run_id) DO NOTHING",
                tuple(params),
            )
            conn.commit()
        return True

    def _save_snapshot_sync(self, snapshot: dict[str, Any]) -> dict[str, Any]:
        columns = (
            "snapshot_id", "warehouse", "tick_at", "wip_payload", "operator_rates",
            "in_flight_tasks", "slow_budget_hours", "policy_version", "policy_hash",
            "policy_snapshot", "capability_snapshot", "expires_at",
        )
        values = {column: snapshot.get(column) for column in columns}
        placeholders = ", ".join(["%s"] * len(columns))
        params = [self._adapt_snapshot_value(column, values[column]) for column in columns]
        with self._connect() as conn:
            with conn.transaction():
                inserted = conn.execute(
                    f"INSERT INTO {SCHEMA}.agent_s1_snapshots ({', '.join(columns)}) "
                    f"VALUES ({placeholders}) ON CONFLICT (warehouse, tick_at) DO NOTHING RETURNING *",
                    tuple(params),
                ).fetchone()
                if inserted is not None:
                    return inserted
                existing = conn.execute(
                    f"SELECT * FROM {SCHEMA}.agent_s1_snapshots "
                    "WHERE warehouse = %s AND tick_at = %s",
                    (values["warehouse"], values["tick_at"]),
                ).fetchone()
                if existing is None:
                    raise SnapshotConflict("快照并发写入后无法读取")
                for key in columns:
                    if key in JSON_SNAPSHOT_COLUMNS:
                        same = self._json_text(existing[key]) == self._json_text(values[key])
                    else:
                        same = existing[key] == values[key]
                    if not same:
                        raise SnapshotConflict(f"同仓同拍快照内容冲突：{key}")
                return existing

    def _find_active_card_sync(self, warehouse: str, fingerprint: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            return conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_cards "
                "WHERE warehouse = %s AND fingerprint = %s "
                "AND state NOT IN ('CLOSED_EXITED','CLOSED_MANUAL','CLOSED_CLEARED','CLOSED_HEALED') "
                "ORDER BY created_at DESC LIMIT 1",
                (warehouse, fingerprint),
            ).fetchone()

    def _append_evidence_sync(self, card_id: str, evidence: list[dict[str, Any]]) -> None:
        with self._connect() as conn:
            with conn.transaction():
                self._insert_evidence_rows(conn, card_id, evidence, ignore_conflict=True)

    def _list_drawer_cards_sync(
        self,
        *,
        warehouse: str,
        team_codes: list[str] | None,
        cus_codes: list[str] | None,
        card_types: list[str] | None,
        states: list[str] | None,
        limit: int,
        offset: int,
    ) -> tuple[list[dict[str, Any]], datetime]:
        if not 1 <= limit <= 100 or offset < 0:
            raise StateMachineError("limit 必须在 1..100，offset 不能为负")
        with self._connect() as conn:
            server_now = conn.execute("SELECT clock_timestamp() AS server_now").fetchone()["server_now"]
            if team_codes == [] or cus_codes == [] or card_types == [] or states == []:
                return [], server_now
            where = ["warehouse = %s", "state = ANY(%s)"]
            params: list[Any] = [warehouse, list(states or DRAWER_CARD_STATES)]
            if card_types is not None:
                where.append("card_type = ANY(%s)")
                params.append(card_types)
            if team_codes is not None:
                where.append("team_code = ANY(%s)")
                params.append(team_codes)
            if cus_codes is not None:
                where.append("cus_code = ANY(%s)")
                params.append(cus_codes)
            params.extend((limit, offset))
            rows = conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_cards WHERE {' AND '.join(where)} "
                "ORDER BY escalate_at NULLS LAST, fallback_at NULLS LAST, created_at, card_id "
                "LIMIT %s OFFSET %s",
                tuple(params),
            ).fetchall()
            return rows, server_now

    def _scoped_team_codes_sync(self, user_id: str, warehouse: str) -> list[str]:
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT DISTINCT team_code FROM {SCHEMA}.agent_user_team_scope "
                "WHERE user_id = %s AND warehouse = %s AND revoked_at IS NULL "
                "AND effective_from <= now() AND (effective_to IS NULL OR effective_to > now())",
                (user_id, warehouse),
            ).fetchall()
            return [row["team_code"] for row in rows]

    def _scoped_customer_codes_sync(self, user_id: str, warehouse: str, role_code: str) -> list[str]:
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT DISTINCT cus_code FROM {SCHEMA}.agent_user_customer_scope "
                "WHERE user_id = %s AND warehouse = %s AND role_code = %s AND revoked_at IS NULL "
                "AND effective_from <= now() AND (effective_to IS NULL OR effective_to > now())",
                (user_id, warehouse, role_code),
            ).fetchall()
            return [row["cus_code"] for row in rows]

    @staticmethod
    def _insert_evidence_rows(
        conn,
        card_id: str,
        evidence: Sequence[Mapping[str, Any]],
        *,
        ignore_conflict: bool = False,
    ) -> None:
        from psycopg.types.json import Jsonb

        conflict_sql = " ON CONFLICT (card_id, doc_id) DO NOTHING" if ignore_conflict else ""
        for item in evidence:
            doc_id = str(item.get("doc_id") or "")
            doc_kind = str(item.get("doc_kind") or "")
            if not doc_id or not doc_kind or item.get("payload") is None:
                raise StateMachineError("证据切片缺少 doc_id/doc_kind/payload")
            conn.execute(
                f"INSERT INTO {SCHEMA}.agent_s1_evidence_slices "
                "(card_id, doc_id, doc_kind, source_ref, payload, content_hash, captured_at) "
                "VALUES (%s, %s, %s, %s, %s, %s, %s)" + conflict_sql,
                (
                    card_id, doc_id, doc_kind, item.get("source_ref"),
                    Jsonb(item["payload"]), item.get("content_hash"),
                    item.get("captured_at") or datetime.now().astimezone(),
                ),
            )

    def _list_timeout_candidates_sync(self, now: datetime, limit: int) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return conn.execute(
                f"SELECT card_id, state, version, escalation_level, escalate_at, fallback_at, "
                f"claim_deadline_at FROM {SCHEMA}.agent_s1_cards WHERE "
                "(state = 'PENDING_ACTION' AND escalation_level = 0 AND escalate_at <= %s) OR "
                "(state = 'ESCALATED' AND escalation_level = 1 AND fallback_at <= %s) OR "
                "(state = 'CLAIMED' AND claim_deadline_at <= %s) "
                "ORDER BY created_at, card_id LIMIT %s",
                (now, now, now, limit),
            ).fetchall()

    def _acquire_tick_lease_sync(
        self, warehouse: str, owner: str, now: datetime, lease_seconds: int
    ) -> tuple[bool, int]:
        moment = utc_now(now)
        until = moment + timedelta(seconds=lease_seconds)
        with self._connect() as conn:
            row = conn.execute(
                f"INSERT INTO {SCHEMA}.agent_s1_tick_leases "
                "(warehouse, lease_owner, fencing_token, lease_until, updated_at) "
                "VALUES (%s, %s, 1, %s, %s) "
                f"ON CONFLICT (warehouse) DO UPDATE SET "
                "lease_owner = EXCLUDED.lease_owner, "
                f"fencing_token = {SCHEMA}.agent_s1_tick_leases.fencing_token + 1, "
                "lease_until = EXCLUDED.lease_until, updated_at = EXCLUDED.updated_at "
                f"WHERE {SCHEMA}.agent_s1_tick_leases.lease_until IS NULL "
                f"OR {SCHEMA}.agent_s1_tick_leases.lease_until < %s "
                "RETURNING fencing_token",
                (warehouse, owner, until, moment, moment),
            ).fetchone()
        if row is None:
            return False, 0
        return True, int(row["fencing_token"])

    def _renew_tick_lease_sync(
        self,
        warehouse: str,
        owner: str,
        fencing_token: int,
        now: datetime,
        lease_seconds: int,
    ) -> bool:
        moment = utc_now(now)
        until = moment + timedelta(seconds=lease_seconds)
        with self._connect() as conn:
            cursor = conn.execute(
                f"UPDATE {SCHEMA}.agent_s1_tick_leases SET lease_until = %s, updated_at = %s "
                "WHERE warehouse = %s AND lease_owner = %s AND fencing_token = %s",
                (until, moment, warehouse, owner, int(fencing_token)),
            )
        return cursor.rowcount == 1

    def _release_tick_lease_sync(
        self, warehouse: str, owner: str, fencing_token: int, now: datetime
    ) -> bool:
        moment = utc_now(now)
        with self._connect() as conn:
            cursor = conn.execute(
                f"UPDATE {SCHEMA}.agent_s1_tick_leases SET lease_until = NULL, updated_at = %s "
                "WHERE warehouse = %s AND lease_owner = %s AND fencing_token = %s",
                (moment, warehouse, owner, int(fencing_token)),
            )
        return cursor.rowcount == 1

    def _load_capability_switches_sync(self, warehouse: str) -> dict[str, str]:
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT capability_key, execution_mode "
                f"FROM {SCHEMA}.agent_s1_capability_switches WHERE warehouse = %s",
                (warehouse,),
            ).fetchall()
        return {str(row["capability_key"]): str(row["execution_mode"]) for row in rows}

    def _load_runtime_guard_sync(self, warehouse: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            return conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_runtime_guard WHERE warehouse = %s",
                (warehouse,),
            ).fetchone()

    async def save_runtime_guard(
        self,
        warehouse: str,
        *,
        degraded: bool,
        reason: str | None,
        now: datetime | None = None,
    ) -> dict[str, Any]:
        """把熔断总闸状态写回 `agent_s1_runtime_guard`（无行则建行并落默认阈值）。

        `degraded_at` 只在「正常 → 降级」时刷新，`recovered_at` 只在「降级 → 正常」时刷新：
        运维需要知道这一轮降级从什么时候开始，而不是每次刷新都被改成本分钟。
        """

        moment = utc_now(now or datetime.now(timezone.utc))
        return await asyncio.to_thread(
            self._save_runtime_guard_sync, warehouse, degraded, reason, moment
        )

    def _save_runtime_guard_sync(
        self,
        warehouse: str,
        degraded: bool,
        reason: str | None,
        moment: datetime,
    ) -> dict[str, Any]:
        with self._connect() as conn, conn.transaction():
            row = conn.execute(
                f"""
                INSERT INTO {SCHEMA}.agent_s1_runtime_guard AS g
                    (warehouse, degraded, degrade_reason, degraded_at, recovered_at, updated_at)
                VALUES (%s, %s, %s, CASE WHEN %s THEN %s END,
                        CASE WHEN %s THEN NULL ELSE %s END, %s)
                ON CONFLICT (warehouse) DO UPDATE SET
                    degraded = EXCLUDED.degraded,
                    degrade_reason = EXCLUDED.degrade_reason,
                    degraded_at = CASE
                        WHEN EXCLUDED.degraded AND NOT g.degraded THEN EXCLUDED.degraded_at
                        WHEN NOT EXCLUDED.degraded THEN NULL
                        ELSE g.degraded_at
                    END,
                    -- 降级期间「上次恢复时间」必须清空：它描述的是本轮降级是否已解除，
                    -- 留着上一轮的恢复时间会让运维误判当前总闸状态。
                    recovered_at = CASE
                        WHEN EXCLUDED.degraded THEN NULL
                        WHEN g.degraded THEN EXCLUDED.updated_at
                        ELSE g.recovered_at
                    END,
                    updated_at = EXCLUDED.updated_at
                RETURNING *
                """,
                (
                    warehouse,
                    degraded,
                    reason,
                    degraded,
                    moment,
                    degraded,
                    moment,
                    moment,
                ),
            ).fetchone()
        return row or {}

    async def list_alert_minutes(
        self, warehouse: str, *, since: datetime
    ) -> dict[datetime, int]:
        """每分钟新增卡片数（= 告警速率口径）。"""

        return await asyncio.to_thread(self._list_alert_minutes_sync, warehouse, since)

    def _list_alert_minutes_sync(
        self, warehouse: str, since: datetime
    ) -> dict[datetime, int]:
        with self._connect() as conn:
            rows = conn.execute(
                f"""
                SELECT date_trunc('minute', created_at) AS minute, count(*) AS alerts
                FROM {SCHEMA}.agent_s1_cards
                WHERE warehouse = %s AND created_at >= %s
                GROUP BY 1
                """,
                (warehouse, since),
            ).fetchall()
        return {row["minute"]: int(row["alerts"]) for row in rows}

    async def count_open_cards(self, warehouse: str) -> int:
        """非终态卡片数（= 待处理队列口径）。"""

        return await asyncio.to_thread(self._count_open_cards_sync, warehouse)

    def _count_open_cards_sync(self, warehouse: str) -> int:
        with self._connect() as conn:
            row = conn.execute(
                f"""
                SELECT count(*) AS total FROM {SCHEMA}.agent_s1_cards
                WHERE warehouse = %s AND state <> ALL(%s)
                """,
                (warehouse, list(TERMINAL_CARD_STATES)),
            ).fetchone()
        return int(row["total"]) if row else 0


    @staticmethod
    def _json_text(value: Any) -> str:
        return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), default=str)

    @staticmethod
    def _adapt_snapshot_value(column: str, value: Any) -> Any:
        if column in {
            "wip_payload", "operator_rates", "in_flight_tasks", "slow_budget_hours",
            "policy_snapshot", "capability_snapshot",
        } and value is not None:
            from psycopg.types.json import Jsonb

            return Jsonb(value)
        return value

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

    # ------------------------------------------------------------------
    # TBD-3 抽检协议（只写 wms_agent 审计面，不触碰业务库存表）
    # ------------------------------------------------------------------
    async def create_audit_batch(
        self,
        *,
        batch_id: str,
        warehouse: str,
        policy_version: str,
        sample_target: int,
        seed: int,
        channel_floor: Any,
        created_by: str | None,
        attributes: Mapping[str, Any] | None,
        samples: Sequence[Any],
    ) -> int:
        return await asyncio.to_thread(
            self._create_audit_batch_sync,
            batch_id=batch_id,
            warehouse=warehouse,
            policy_version=policy_version,
            sample_target=sample_target,
            seed=seed,
            channel_floor=channel_floor,
            created_by=created_by,
            attributes=attributes,
            samples=list(samples),
        )

    def _create_audit_batch_sync(
        self,
        *,
        batch_id: str,
        warehouse: str,
        policy_version: str,
        sample_target: int,
        seed: int,
        channel_floor: Any,
        created_by: str | None,
        attributes: Mapping[str, Any] | None,
        samples: Sequence[Any],
    ) -> int:
        from psycopg.types.json import Jsonb

        if not samples:
            raise StateMachineError("抽检批次样本不能为空")
        with self._connect() as conn, conn.transaction():
            inserted = conn.execute(
                f"""
                INSERT INTO {SCHEMA}.agent_s1_audit_batches
                    (batch_id, warehouse, policy_version, sample_target, seed,
                     channel_floor, created_by, attributes)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
                ON CONFLICT (batch_id) DO NOTHING
                RETURNING batch_id
                """,
                (
                    batch_id, warehouse, policy_version, sample_target, seed,
                    channel_floor, created_by, Jsonb(dict(attributes or {})),
                ),
            ).fetchone()
            if inserted is None:
                raise StateMachineError(f"抽检批次已存在：{batch_id}")

            rows = [
                (
                    batch_id, warehouse, item.stratum, item.candidate.channel,
                    item.candidate.channel_source, item.candidate.entity_key,
                    item.candidate.card_type, item.candidate.predicted_level,
                    item.candidate.is_high_gate, item.candidate.severity,
                    item.candidate.observed_at,
                    Jsonb(
                        {
                            "ruleId": item.candidate.rule_id,
                            "channelSource": item.candidate.channel_source,
                        }
                    ),
                )
                for item in samples
            ]
            with conn.cursor() as cur:
                cur.executemany(
                    f"""
                    INSERT INTO {SCHEMA}.agent_s1_audit_samples
                        (batch_id, warehouse, stratum, channel, channel_source,
                         entity_key, card_type, predicted_level, is_high_gate,
                         severity, observed_at, attributes)
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                    ON CONFLICT (batch_id, entity_key) DO NOTHING
                    """,
                    rows,
                )
        return len(rows)

    async def record_audit_review(
        self,
        sample_id: int,
        *,
        reviewer: str,
        level: str,
        now: datetime | None = None,
        adjudicate: bool = False,
    ) -> dict[str, Any]:
        return await asyncio.to_thread(
            self._record_audit_review_sync,
            sample_id,
            reviewer=reviewer,
            level=level,
            now=now,
            adjudicate=adjudicate,
        )

    def _record_audit_review_sync(
        self,
        sample_id: int,
        *,
        reviewer: str,
        level: str,
        now: datetime | None,
        adjudicate: bool,
    ) -> dict[str, Any]:
        from app.s1 import audit

        moment = utc_now(now or datetime.now(timezone.utc))
        with self._connect() as conn, conn.transaction():
            current = conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_audit_samples WHERE sample_id = %s FOR UPDATE",
                (sample_id,),
            ).fetchone()
            if current is None:
                raise LookupError(f"抽检样本不存在：{sample_id}")
            if adjudicate:
                updates = audit.apply_adjudication(current, reviewer, level)
                updates["reviewer_c_at"] = moment
            else:
                updates = audit.apply_review(current, reviewer, level)
                key = "reviewer_a_at" if updates.get("reviewer_a") else "reviewer_b_at"
                updates[key] = moment
            assignments = ", ".join(f"{column} = %s" for column in updates)
            params = list(updates.values()) + [moment, sample_id]
            return conn.execute(
                f"""
                UPDATE {SCHEMA}.agent_s1_audit_samples
                   SET {assignments}, updated_at = %s
                 WHERE sample_id = %s
                RETURNING *
                """,
                params,
            ).fetchone()

    async def get_audit_batch(self, batch_id: str, *, warehouse: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._get_audit_batch_sync, batch_id, warehouse)

    def _get_audit_batch_sync(self, batch_id: str, warehouse: str) -> dict[str, Any] | None:
        with self._connect() as conn:
            return conn.execute(
                f"SELECT * FROM {SCHEMA}.agent_s1_audit_batches "
                "WHERE batch_id = %s AND warehouse = %s",
                (batch_id, warehouse),
            ).fetchone()

    async def list_audit_samples(
        self, *, warehouse: str, batch_id: str, limit: int = 500, offset: int = 0
    ) -> list[dict[str, Any]]:
        return await asyncio.to_thread(
            self._list_audit_samples_sync,
            warehouse=warehouse,
            batch_id=batch_id,
            limit=limit,
            offset=offset,
        )

    def _list_audit_samples_sync(
        self, *, warehouse: str, batch_id: str, limit: int, offset: int
    ) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return conn.execute(
                f"""
                SELECT * FROM {SCHEMA}.agent_s1_audit_samples
                 WHERE warehouse = %s AND batch_id = %s
                 ORDER BY sample_id
                 LIMIT %s OFFSET %s
                """,
                (warehouse, batch_id, limit, offset),
            ).fetchall()

    async def list_audit_samples_by_time(
        self, *, warehouse: str, since: datetime, limit: int = 5000
    ) -> list[dict[str, Any]]:
        return await asyncio.to_thread(
            self._list_audit_samples_by_time_sync,
            warehouse=warehouse,
            since=since,
            limit=limit,
        )

    def _list_audit_samples_by_time_sync(
        self, *, warehouse: str, since: datetime, limit: int
    ) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return conn.execute(
                f"""
                SELECT * FROM {SCHEMA}.agent_s1_audit_samples
                 WHERE warehouse = %s AND observed_at >= %s
                 ORDER BY observed_at, sample_id
                 LIMIT %s
                """,
                (warehouse, utc_now(since), limit),
            ).fetchall()

    # ------------------------------------------------------------------
    # 每日 12 项 KPI（§4.3）：原始计数采集 + 结果落库/读取
    # ------------------------------------------------------------------

    async def collect_day_counts(
        self,
        *,
        warehouse: str,
        day_start: datetime,
        day_end: datetime,
    ) -> dict[str, Any]:
        """采集某个自然日（左闭右开）里 KPI 需要的原始计数。

        只读：全部是 SELECT，不写业务表也不写卡表。
        """
        return await asyncio.to_thread(
            self._collect_day_counts_sync,
            warehouse=warehouse,
            day_start=day_start,
            day_end=day_end,
        )

    def _collect_day_counts_sync(
        self,
        *,
        warehouse: str,
        day_start: datetime,
        day_end: datetime,
    ) -> dict[str, Any]:
        start = utc_now(day_start)
        end = utc_now(day_end)
        counts: dict[str, Any] = {
            "cards_by_priority": {},
            "cards_by_state": {},
            "reject_categories": {},
            "p0_mtta_samples": [],
            "p0_mttr_samples": [],
            "control_cohorts": {},
        }
        with self._connect() as conn:
            card_rows = conn.execute(
                f"""
                SELECT priority, state, count(*) AS n
                  FROM {SCHEMA}.agent_s1_cards
                 WHERE warehouse = %s AND created_at >= %s AND created_at < %s
                 GROUP BY priority, state
                """,
                (warehouse, start, end),
            ).fetchall()
            total = 0
            for row in card_rows:
                count = int(row["n"])
                total += count
                counts["cards_by_priority"][row["priority"] or "UNKNOWN"] = (
                    counts["cards_by_priority"].get(row["priority"] or "UNKNOWN", 0) + count
                )
                counts["cards_by_state"][row["state"] or "UNKNOWN"] = (
                    counts["cards_by_state"].get(row["state"] or "UNKNOWN", 0) + count
                )
            counts["cards_total"] = total
            counts["r3_cards"] = counts["cards_by_priority"].get("R3", 0)

            counts["fallback_cards"] = int(
                conn.execute(
                    f"""
                    SELECT count(DISTINCT e.card_id) AS n
                      FROM {SCHEMA}.agent_s1_card_events e
                      JOIN {SCHEMA}.agent_s1_cards c ON c.card_id = e.card_id
                     WHERE c.warehouse = %s AND e.to_state = 'FALLBACK_TRIGGERED'
                       AND e.created_at >= %s AND e.created_at < %s
                    """,
                    (warehouse, start, end),
                ).fetchone()["n"]
            )
            counts["verifying_cards"] = int(
                conn.execute(
                    f"""
                    SELECT count(DISTINCT e.card_id) AS n
                      FROM {SCHEMA}.agent_s1_card_events e
                      JOIN {SCHEMA}.agent_s1_cards c ON c.card_id = e.card_id
                     WHERE c.warehouse = %s AND e.to_state = 'VERIFYING'
                       AND e.created_at >= %s AND e.created_at < %s
                    """,
                    (warehouse, start, end),
                ).fetchone()["n"]
            )
            counts["escalated_relapse_cards"] = int(
                conn.execute(
                    f"""
                    SELECT count(DISTINCT e.card_id) AS n
                      FROM {SCHEMA}.agent_s1_card_events e
                      JOIN {SCHEMA}.agent_s1_cards c ON c.card_id = e.card_id
                     WHERE c.warehouse = %s AND e.to_state = 'ESCALATED_RELAPSE'
                       AND e.created_at >= %s AND e.created_at < %s
                    """,
                    (warehouse, start, end),
                ).fetchone()["n"]
            )

            rule_rows = conn.execute(
                f"""
                SELECT (e.site_causes ->> 'ruleNo')::int AS rule_no, count(*) AS n
                  FROM {SCHEMA}.agent_s1_card_events e
                  JOIN {SCHEMA}.agent_s1_cards c ON c.card_id = e.card_id
                 WHERE c.warehouse = %s AND e.created_at >= %s AND e.created_at < %s
                   AND e.site_causes ? 'ruleNo'
                 GROUP BY 1
                """,
                (warehouse, start, end),
            ).fetchall()
            rule_counts = {int(row["rule_no"]): int(row["n"]) for row in rule_rows}
            counts["approve_events"] = rule_counts.get(16, 0)
            counts["reject_events"] = rule_counts.get(10, 0)

            reject_rows = conn.execute(
                f"""
                SELECT cause, count(*) AS n
                  FROM (
                        SELECT jsonb_array_elements_text(e.site_causes -> 'causes') AS cause
                          FROM {SCHEMA}.agent_s1_card_events e
                          JOIN {SCHEMA}.agent_s1_cards c ON c.card_id = e.card_id
                         WHERE c.warehouse = %s AND (e.site_causes ->> 'ruleNo') = '10'
                           AND e.created_at >= %s AND e.created_at < %s
                           AND jsonb_typeof(e.site_causes -> 'causes') = 'array'
                       ) causes
                 GROUP BY cause
                """,
                (warehouse, start, end),
            ).fetchall()
            for row in reject_rows:
                counts["reject_categories"][str(row["cause"])] = int(row["n"])

            cooldown_row = conn.execute(
                f"""
                SELECT count(*) AS windows,
                       count(*) FILTER (WHERE cooldown_until IS NOT NULL) AS with_cooldown
                  FROM {SCHEMA}.agent_s1_cards
                 WHERE warehouse = %s AND created_at >= %s AND created_at < %s
                   AND cooldown_until IS NOT NULL
                """,
                (warehouse, start, end),
            ).fetchone()
            counts["cooldown_windows"] = int(cooldown_row["with_cooldown"])
            counts["cooldown_repeats"] = int(
                conn.execute(
                    f"""
                    SELECT count(*) AS n
                      FROM {SCHEMA}.agent_s1_cards b
                      JOIN {SCHEMA}.agent_s1_cards a
                        ON a.warehouse = b.warehouse AND a.fingerprint = b.fingerprint
                       AND a.card_id <> b.card_id
                     WHERE b.warehouse = %s AND b.created_at >= %s AND b.created_at < %s
                       AND a.cooldown_until IS NOT NULL
                       AND b.created_at > a.created_at AND b.created_at < a.cooldown_until
                    """,
                    (warehouse, start, end),
                ).fetchone()["n"]
            )

            for row in conn.execute(
                f"""
                SELECT c.card_id, c.created_at, min(e.created_at) AS acted_at
                  FROM {SCHEMA}.agent_s1_cards c
                  JOIN {SCHEMA}.agent_s1_card_events e ON e.card_id = c.card_id
                 WHERE c.warehouse = %s AND c.risk_level = 'P0'
                   AND c.created_at >= %s AND c.created_at < %s
                   AND e.to_state IN ('CLAIMED', 'EXECUTING')
                 GROUP BY c.card_id, c.created_at
                """,
                (warehouse, start, end),
            ).fetchall():
                counts["p0_mtta_samples"].append(
                    max(0.0, (row["acted_at"] - row["created_at"]).total_seconds())
                )
            for row in conn.execute(
                f"""
                SELECT c.card_id, c.created_at, min(e.created_at) AS closed_at
                  FROM {SCHEMA}.agent_s1_cards c
                  JOIN {SCHEMA}.agent_s1_card_events e ON e.card_id = c.card_id
                 WHERE c.warehouse = %s AND c.risk_level = 'P0'
                   AND c.created_at >= %s AND c.created_at < %s
                   AND e.to_state = 'CLOSED_HEALED'
                 GROUP BY c.card_id, c.created_at
                """,
                (warehouse, start, end),
            ).fetchall():
                counts["p0_mttr_samples"].append(
                    max(0.0, (row["closed_at"] - row["created_at"]).total_seconds())
                )

            cohort: dict[str, dict[str, int]] = {}
            for row in conn.execute(
                f"""
                SELECT cohort_key,
                       intervened,
                       count(*) AS n,
                       count(*) FILTER (WHERE recovered_20m IS TRUE) AS recovered
                  FROM {SCHEMA}.agent_s1_verify_samples
                 WHERE warehouse = %s AND observed_at >= %s AND observed_at < %s
                 GROUP BY cohort_key, intervened
                """,
                (warehouse, start, end),
            ).fetchall():
                bucket = cohort.setdefault(str(row["cohort_key"]), {"int_n": 0, "int_rec": 0, "ctl_n": 0, "ctl_rec": 0})
                prefix = "int" if row["intervened"] else "ctl"
                bucket[f"{prefix}_n"] = int(row["n"])
                bucket[f"{prefix}_rec"] = int(row["recovered"])
            counts["control_cohorts"] = {
                key: (value["int_n"], value["int_rec"], value["ctl_n"], value["ctl_rec"])
                for key, value in cohort.items()
            }

            counts.update(self._collect_audit_counts_sync(conn, warehouse=warehouse, start=start, end=end))
        return counts

    @staticmethod
    def _collect_audit_counts_sync(
        conn: Any,
        *,
        warehouse: str,
        start: datetime,
        end: datetime,
    ) -> dict[str, Any]:
        """采集当日抽检样本的渠道留痕计数（F-036 写入，F-037 聚合展示）。

        ``attributes`` 由 F-036 写成 ``{"ruleId": ..., "channelSource": ...}``；
        这里只做只读统计，不触碰样本本身的判定字段。
        """
        row = conn.execute(
            f"""
            SELECT count(*) AS samples,
                   count(DISTINCT batch_id) AS batches,
                   count(*) FILTER (
                       WHERE s.attributes ->> 'channelSource' = 'RULE'
                   ) AS rule_evaluated,
                   count(*) FILTER (
                       WHERE s.attributes ->> 'channelSource' = 'UNKNOWN_SOURCE'
                   ) AS unmapped,
                   count(*) FILTER (WHERE s.is_high_gate) AS high_gate,
                   count(*) FILTER (WHERE s.verdict <> 'PENDING') AS reviewed
              FROM {SCHEMA}.agent_s1_audit_samples s
             WHERE s.warehouse = %s AND s.created_at >= %s AND s.created_at < %s
            """,
            (warehouse, start, end),
        ).fetchone()
        return {
            "audit_samples": int(row["samples"]),
            "audit_batches": int(row["batches"]),
            "audit_rule_evaluated_samples": int(row["rule_evaluated"]),
            "audit_unmapped_samples": int(row["unmapped"]),
            "audit_high_gate_samples": int(row["high_gate"]),
            "audit_reviewed_samples": int(row["reviewed"]),
        }

    async def save_metric_daily(
        self,
        *,
        metric_date: date,
        warehouse: str,
        metrics: Mapping[str, Any],
        timezone: str = "Asia/Shanghai",
        now: datetime | None = None,
    ) -> dict[str, Any]:
        """写入/覆盖某仓某日的 KPI 行（同一天重跑取最新）。"""
        return await asyncio.to_thread(
            self._save_metric_daily_sync,
            metric_date=metric_date,
            warehouse=warehouse,
            metrics=metrics,
            timezone=timezone,
        )

    def _save_metric_daily_sync(
        self,
        *,
        metric_date: date,
        warehouse: str,
        metrics: Mapping[str, Any],
        timezone: str,
    ) -> dict[str, Any]:
        from psycopg.types.json import Jsonb

        with self._connect() as conn, conn.transaction():
            row = conn.execute(
                f"""
                INSERT INTO {SCHEMA}.agent_s1_metric_daily (metric_date, warehouse, timezone, metrics)
                VALUES (%s, %s, %s, %s)
                ON CONFLICT (metric_date, warehouse) DO UPDATE
                   SET metrics = EXCLUDED.metrics,
                       timezone = EXCLUDED.timezone,
                       updated_at = now()
                RETURNING *
                """,
                (metric_date, warehouse, timezone, Jsonb(dict(metrics))),
            ).fetchone()
        return row

    async def load_metric_daily(
        self,
        *,
        warehouse: str,
        date_from: date,
        date_to: date,
    ) -> list[dict[str, Any]]:
        return await asyncio.to_thread(
            self._load_metric_daily_sync,
            warehouse=warehouse,
            date_from=date_from,
            date_to=date_to,
        )

    def _load_metric_daily_sync(
        self,
        *,
        warehouse: str,
        date_from: date,
        date_to: date,
    ) -> list[dict[str, Any]]:
        with self._connect() as conn:
            return conn.execute(
                f"""
                SELECT * FROM {SCHEMA}.agent_s1_metric_daily
                 WHERE warehouse = %s AND metric_date >= %s AND metric_date <= %s
                 ORDER BY metric_date
                """,
                (warehouse, date_from, date_to),
            ).fetchall()

    async def list_backtest_samples(
        self,
        *,
        warehouse: str,
        limit: int = 5000,
    ) -> list[dict[str, Any]]:
        """读 TBD-1 回测样本（只读；评估器据此算退出证据）。"""
        return await asyncio.to_thread(
            self._list_backtest_samples_sync,
            warehouse=warehouse,
            limit=limit,
        )

    def _list_backtest_samples_sync(
        self,
        *,
        warehouse: str,
        limit: int,
    ) -> list[dict[str, Any]]:
        if limit <= 0:
            raise ValueError("limit 必须为正整数")
        with self._connect() as conn:
            return conn.execute(
                f"""
                SELECT sample_id, warehouse, entity_type, entity_id, stage,
                       complexity_bucket, predicted_duration_sec, actual_duration_sec,
                       is_peak_day, model_version, start_source, occurred_at
                  FROM {SCHEMA}.agent_s1_backtest_samples
                 WHERE warehouse = %s
                 ORDER BY occurred_at, sample_id
                 LIMIT %s
                """,
                (warehouse, limit),
            ).fetchall()
