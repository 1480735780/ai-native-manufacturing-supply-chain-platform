"""S2 提案 / 修订 / 会签的 PG 存储（schema `wms_agent`，槽位 V025）。

- **建表只走版本化迁移** `V025__s2_proposals`；本模块不复制 DDL，表缺失时失败关闭，
  不静默建表、不降级内存（与 `PostgresS2ManifestStore` 同口径）。
- **签章事务**：分配 `approval_seq` 必须与插入签章同事务，并先 `SELECT … FOR UPDATE` 锁提案行（Q2 已签）。
- **状态变更**：一律 `UPDATE … WHERE proposal_id = ? AND version = ?`；0 行时区分「版本冲突 / 非法跃迁 / 不存在」。
- **追加写**：修订与签章都不 UPDATE 既有行，唯一例外是把旧审批置 `superseded_at`（保证只有一个生效审批）。
- SQL 一律参数化（psycopg 占位符），JSONB 走 `::jsonb` 显式转换。
"""

from __future__ import annotations

import asyncio
import json
import uuid
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Mapping, Sequence

from app.s2.proposals import (
    ACTIVE_STATES,
    APPROVAL_KINDS,
    APPROVED,
    PENDING_APPROVAL,
    PROPOSAL_STATES,
    REJECTED,
    REVISION_RESET_STATES,
    VETOED,
    ProposalError,
    ProposalStateError,
    assert_new_signature,
    assert_transition,
    can_transition,
    canonical_hash,
    effective_approval,
    precondition_hash,
    missing_signoffs,
    vetoes,
)
from app.storage.postgres import normalize_dsn

SCHEMA = "wms_agent"
PROPOSALS = "agent_s2_proposals"
REVISIONS = "agent_s2_proposal_revisions"
SIGNATURES = "agent_s2_proposal_signatures"

PROPOSAL_COLUMNS = (
    "proposal_id",
    "warehouse",
    "scenario",
    "action_code",
    "state",
    "current_revision",
    "selected_option_id",
    "selected_revision",
    "owner_role",
    "owner_actor_id",
    "required_signoffs",
    "veto_roles",
    "decision_unit_ids",
    "dedup_key",
    "snapshot_token",
    "manifest_id",
    "config_hash",
    "approval_seq_next",
    "expires_at",
    "version",
    "created_at",
    "updated_at",
)

SIGNATURE_COLUMNS = (
    "signature_id",
    "proposal_id",
    "revision",
    "option_id",
    "precondition_hash",
    "kind",
    "role",
    "actor_id",
    "reason_code",
    "reason_detail",
    "approval_seq",
    "superseded_at",
    "grant_jti",
    "signed_at",
)


class S2ProposalStoreUnavailableError(RuntimeError):
    """PG 不可用或表未迁移：拒绝读写，不静默降级。"""


class ProposalNotFound(LookupError):
    """提案不存在。"""


class ProposalConflict(ProposalError):
    """同一活跃 dedup_key 已存在内容不同的提案；或版本号过期。"""


@dataclass(frozen=True)
class CreateResult:
    proposal: dict[str, Any]
    replayed: bool


@dataclass(frozen=True)
class SignResult:
    proposal: dict[str, Any]
    signature: dict[str, Any]
    replayed: bool


_INSERT_PROPOSAL = f"""
INSERT INTO {SCHEMA}.{PROPOSALS} (
    proposal_id, warehouse, scenario, action_code, state, current_revision,
    selected_option_id, selected_revision, owner_role, owner_actor_id,
    required_signoffs, veto_roles, decision_unit_ids, dedup_key, snapshot_token,
    manifest_id, config_hash, approval_seq_next, expires_at, version
) VALUES (
    %(proposal_id)s, %(warehouse)s, %(scenario)s, %(action_code)s, %(state)s, %(current_revision)s,
    %(selected_option_id)s, %(selected_revision)s, %(owner_role)s, %(owner_actor_id)s,
    %(required_signoffs)s::jsonb, %(veto_roles)s::jsonb, %(decision_unit_ids)s::jsonb,
    %(dedup_key)s, %(snapshot_token)s, %(manifest_id)s, %(config_hash)s,
    %(approval_seq_next)s, %(expires_at)s, %(version)s
)
RETURNING {', '.join(PROPOSAL_COLUMNS)}
"""

_SELECT_PROPOSAL = f"SELECT {', '.join(PROPOSAL_COLUMNS)} FROM {SCHEMA}.{PROPOSALS}"

_INSERT_REVISION = f"""
INSERT INTO {SCHEMA}.{REVISIONS} (
    proposal_id, revision, options, option_count, fallback_plan,
    base_preconditions, base_precondition_hash, evidence_items, rule_hits,
    rationale, candidate_set_hash, config_hash, created_by
) VALUES (
    %(proposal_id)s, %(revision)s, %(options)s::jsonb, %(option_count)s, %(fallback_plan)s::jsonb,
    %(base_preconditions)s::jsonb, %(base_precondition_hash)s, %(evidence_items)s::jsonb,
    %(rule_hits)s::jsonb, %(rationale)s, %(candidate_set_hash)s, %(config_hash)s, %(created_by)s
)
RETURNING *
"""

_INSERT_SIGNATURE = f"""
INSERT INTO {SCHEMA}.{SIGNATURES} (
    signature_id, proposal_id, revision, option_id, precondition_hash,
    kind, role, actor_id, reason_code, reason_detail, approval_seq, grant_jti
) VALUES (
    %(signature_id)s, %(proposal_id)s, %(revision)s, %(option_id)s, %(precondition_hash)s,
    %(kind)s, %(role)s, %(actor_id)s, %(reason_code)s, %(reason_detail)s, %(approval_seq)s, %(grant_jti)s
)
RETURNING {', '.join(SIGNATURE_COLUMNS)}
"""

_SELECT_SIGNATURES = (
    f"SELECT {', '.join(SIGNATURE_COLUMNS)} FROM {SCHEMA}.{SIGNATURES}"
    " WHERE proposal_id = %(proposal_id)s ORDER BY approval_seq ASC"
)


def _dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), default=str)


class PostgresS2ProposalStore:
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

    def _guard(self, fn, *args):
        try:
            return fn(*args)
        except (ProposalError, ProposalNotFound, S2ProposalStoreUnavailableError):
            raise
        except Exception as exc:  # noqa: BLE001 - 统一失败关闭
            hint = ""
            if type(exc).__name__ == "UndefinedTable":
                hint = "；表不存在时先执行迁移 V025（app.scan.migrations.runner.apply_migrations）"
            raise S2ProposalStoreUnavailableError(f"{type(exc).__name__}: {exc}{hint}") from exc

    # ---------- 同步实现 ----------

    def _table_present_sync(self) -> bool:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(
                "SELECT to_regclass(%s) IS NOT NULL AS present",
                (f"{SCHEMA}.{PROPOSALS}",),
            )
            return bool(cur.fetchone()["present"])

    def _get_sync(self, proposal_id: str) -> dict[str, Any] | None:
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(_SELECT_PROPOSAL + " WHERE proposal_id = %(proposal_id)s", {"proposal_id": proposal_id})
            row = cur.fetchone()
        return dict(row) if row else None

    def _revision_sync(self, conn, proposal_id: str, revision: int) -> dict[str, Any] | None:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT * FROM " + SCHEMA + "." + REVISIONS
                + " WHERE proposal_id = %(proposal_id)s AND revision = %(revision)s",
                {"proposal_id": proposal_id, "revision": revision},
            )
            row = cur.fetchone()
        return dict(row) if row else None

    def _signatures_sync(self, conn, proposal_id: str) -> list[dict[str, Any]]:
        with conn.cursor() as cur:
            cur.execute(_SELECT_SIGNATURES, {"proposal_id": proposal_id})
            return [dict(row) for row in cur.fetchall()]

    def _find_active_by_dedup_sync(
        self, conn, *, warehouse: str, scenario: str, action_code: str, dedup: str
    ) -> dict[str, Any] | None:
        with conn.cursor() as cur:
            cur.execute(
                _SELECT_PROPOSAL
                + " WHERE warehouse = %(warehouse)s AND scenario = %(scenario)s"
                " AND action_code = %(action_code)s AND dedup_key = %(dedup_key)s"
                " AND state = ANY(%(active)s) LIMIT 1",
                {
                    "warehouse": warehouse,
                    "scenario": scenario,
                    "action_code": action_code,
                    "dedup_key": dedup,
                    "active": list(ACTIVE_STATES),
                },
            )
            row = cur.fetchone()
        return dict(row) if row else None

    def _insert_new_sync(self, params: Mapping[str, Any], revision: Mapping[str, Any]) -> dict[str, Any]:
        """提案行与修订 1 必须同事务写入：签章表外键指向 (proposal_id, revision)。"""
        with self._connect() as conn:
            with conn.cursor() as cur:
                cur.execute(_INSERT_PROPOSAL, params)
                row = dict(cur.fetchone())
                cur.execute(
                    _INSERT_REVISION,
                    {
                        "proposal_id": params["proposal_id"],
                        "revision": 1,
                        "options": _dumps(revision["options"]),
                        "option_count": revision["option_count"],
                        "fallback_plan": _dumps(revision["fallback_plan"]),
                        "base_preconditions": _dumps(revision["base_preconditions"]),
                        "base_precondition_hash": revision["base_precondition_hash"],
                        "evidence_items": _dumps(revision.get("evidence_items", [])),
                        "rule_hits": _dumps(revision.get("rule_hits", [])),
                        "rationale": revision.get("rationale"),
                        "candidate_set_hash": revision["candidate_set_hash"],
                        "config_hash": revision["config_hash"],
                        "created_by": revision["created_by"],
                    },
                )
            conn.commit()
        return row

    def _create_sync(self, proposal: Mapping[str, Any], revision: Mapping[str, Any]) -> CreateResult:
        params = {
            "proposal_id": proposal["proposal_id"],
            "warehouse": proposal["warehouse"],
            "scenario": proposal["scenario"],
            "action_code": proposal["action_code"],
            "state": proposal.get("state", PENDING_APPROVAL),
            "current_revision": proposal.get("current_revision", 1),
            "selected_option_id": proposal.get("selected_option_id"),
            "selected_revision": proposal.get("selected_revision"),
            "owner_role": proposal["owner_role"],
            "owner_actor_id": proposal.get("owner_actor_id"),
            "required_signoffs": _dumps(proposal.get("required_signoffs", [])),
            "veto_roles": _dumps(proposal.get("veto_roles", [])),
            "decision_unit_ids": _dumps(proposal["decision_unit_ids"]),
            "dedup_key": proposal["dedup_key"],
            "snapshot_token": proposal["snapshot_token"],
            "manifest_id": proposal.get("manifest_id"),
            "config_hash": proposal["config_hash"],
            "approval_seq_next": proposal.get("approval_seq_next", 1),
            "expires_at": proposal.get("expires_at"),
            "version": proposal.get("version", 1),
        }
        try:
            return CreateResult(proposal=self._insert_new_sync(params, revision), replayed=False)
        except Exception as exc:  # noqa: BLE001
            if type(exc).__name__ != "UniqueViolation":
                raise
        # 撞唯一键：要么是活跃 dedup（重放/冲突），要么是终态占用了同一确定性提案号。
        with self._connect() as conn:
            existing = self._find_active_by_dedup_sync(
                conn,
                warehouse=proposal["warehouse"],
                scenario=proposal["scenario"],
                action_code=proposal["action_code"],
                dedup=proposal["dedup_key"],
            )
        if existing is None:
            # 唯一键不在活跃集合上：旧提案已终结，Q6 允许重提；换一个仍可读的新号。
            retry = dict(params, proposal_id=str(params["proposal_id"])[:56] + "-" + uuid.uuid4().hex[:6])
            return CreateResult(proposal=self._insert_new_sync(retry, revision), replayed=False)
        for field in ("config_hash", "snapshot_token"):
            if existing[field] != proposal[field]:
                raise ProposalConflict(
                    f"活跃 dedup_key 已存在内容不同的提案（{field} 不同）: {proposal['proposal_id']}"
                )
        if list(existing["decision_unit_ids"]) != list(proposal["decision_unit_ids"]):
            raise ProposalConflict("活跃 dedup_key 已存在，但 decision_unit_ids 不同")
        return CreateResult(proposal=existing, replayed=True)

    def _lock_sync(self, cur, proposal_id: str) -> dict[str, Any]:
        cur.execute(_SELECT_PROPOSAL + " WHERE proposal_id = %(proposal_id)s FOR UPDATE", {"proposal_id": proposal_id})
        row = cur.fetchone()
        if row is None:
            raise ProposalNotFound(proposal_id)
        return dict(row)

    def _add_revision_sync(
        self, proposal_id: str, revision: Mapping[str, Any], *, expected_version: int | None = None
    ) -> dict[str, Any]:
        with self._connect() as conn:
            with conn.cursor() as cur:
                proposal = self._lock_sync(cur, proposal_id)
                if expected_version is not None and int(proposal["version"]) != int(expected_version):
                    raise ProposalConflict(
                        f"版本冲突：库中 {proposal['version']}，期望 {expected_version}"
                    )
                if proposal["state"] not in REVISION_RESET_STATES:
                    raise ProposalStateError(
                        f"只有 {sorted(REVISION_RESET_STATES)} 能追加修订，当前 {proposal['state']}"
                    )
                new_revision = int(proposal["current_revision"]) + 1
                params = {
                    "proposal_id": proposal_id,
                    "revision": new_revision,
                    "options": _dumps(revision["options"]),
                    "option_count": revision["option_count"],
                    "fallback_plan": _dumps(revision["fallback_plan"]),
                    "base_preconditions": _dumps(revision["base_preconditions"]),
                    "base_precondition_hash": revision["base_precondition_hash"],
                    "evidence_items": _dumps(revision.get("evidence_items", [])),
                    "rule_hits": _dumps(revision.get("rule_hits", [])),
                    "rationale": revision.get("rationale"),
                    "candidate_set_hash": revision["candidate_set_hash"],
                    "config_hash": revision["config_hash"],
                    "created_by": revision["created_by"],
                }
                cur.execute(_INSERT_REVISION, params)
                # 追加修订要同时废掉旧修订的「审批」和「会签」：只废审批的话，
                # 旧修订的 SIGN_OFF 仍挂着 superseded_at IS NULL，看起来会签齐备，
                # 实际签的是已经被替换掉的内容。
                cur.execute(
                    f"UPDATE {SCHEMA}.{SIGNATURES} SET superseded_at = now()"
                    " WHERE proposal_id = %(proposal_id)s AND superseded_at IS NULL",
                    {"proposal_id": proposal_id},
                )
                cur.execute(
                    f"UPDATE {SCHEMA}.{PROPOSALS} SET current_revision = %(revision)s,"
                    " state = %(state)s,"
                    " selected_option_id = NULL, selected_revision = NULL,"
                    " version = version + 1, updated_at = now()"
                    " WHERE proposal_id = %(proposal_id)s RETURNING " + ", ".join(PROPOSAL_COLUMNS),
                    {"revision": new_revision, "state": PENDING_APPROVAL, "proposal_id": proposal_id},
                )
                row = dict(cur.fetchone())
            conn.commit()
        return row

    def _sign_sync(self, proposal_id: str, signature: Mapping[str, Any]) -> SignResult:
        with self._connect() as conn:
            with conn.cursor() as cur:
                proposal = self._lock_sync(cur, proposal_id)
                signatures = self._signatures_sync(conn, proposal_id)
                kind = signature["kind"]
                role = signature["role"]
                actor_id = signature["actor_id"]
                revision = int(signature.get("revision", proposal["current_revision"]))
                option_id = signature.get("option_id")
                reason_code = signature.get("reason_code")
                assert_new_signature(
                    proposal,
                    signatures,
                    kind=kind,
                    role=role,
                    actor_id=actor_id,
                    revision=revision,
                    option_id=option_id,
                    reason_code=reason_code,
                )

                # Q1：APPROVE_* 的组合哈希在锁内按「当前修订 base + 目标选项 target」计算，
                # 与签章同事务落库；调用方声明的 expected 只用于前置比对。
                if kind in APPROVAL_KINDS:
                    signature = self._with_precondition_hash(
                        conn, proposal_id, revision, signature, option_id
                    )

                for existing in signatures:
                    if (
                        existing["kind"] == kind
                        and existing["role"] == role
                        and existing["actor_id"] == actor_id
                        and int(existing["revision"]) == revision
                    ):
                        conn.commit()
                        return SignResult(proposal=proposal, signature=existing, replayed=True)

                cur.execute(
                    f"UPDATE {SCHEMA}.{PROPOSALS} SET approval_seq_next = approval_seq_next + 1"
                    " WHERE proposal_id = %(proposal_id)s RETURNING approval_seq_next",
                    {"proposal_id": proposal_id},
                )
                seq = int(cur.fetchone()["approval_seq_next"]) - 1

                if kind in APPROVAL_KINDS:
                    cur.execute(
                        f"UPDATE {SCHEMA}.{SIGNATURES} SET superseded_at = now()"
                        " WHERE proposal_id = %(proposal_id)s AND superseded_at IS NULL"
                        " AND kind = ANY(%(kinds)s)",
                        {"proposal_id": proposal_id, "kinds": sorted(APPROVAL_KINDS)},
                    )

                params = {
                    "signature_id": signature["signature_id"],
                    "proposal_id": proposal_id,
                    "revision": revision,
                    "option_id": option_id,
                    "precondition_hash": signature.get("precondition_hash"),
                    "kind": kind,
                    "role": role,
                    "actor_id": actor_id,
                    "reason_code": reason_code,
                    "reason_detail": signature.get("reason_detail"),
                    "approval_seq": seq,
                    "grant_jti": signature.get("grant_jti"),
                }
                cur.execute(_INSERT_SIGNATURE, params)
                inserted = dict(cur.fetchone())

                # `_signatures_sync` 在同一事务里已经能看到刚插入的签名，
                # 再拼一次会让「生效审批」「会签齐备」重复计算。
                all_signatures = self._signatures_sync(conn, proposal_id)
                target_state = self._state_after_signature(proposal, all_signatures, inserted)
                update = {
                    "proposal_id": proposal_id,
                    "state": target_state,
                    "selected_option_id": None,
                    "selected_revision": None,
                }
                if target_state == APPROVED:
                    approval = effective_approval(all_signatures)
                    update["selected_option_id"] = approval["option_id"]
                    update["selected_revision"] = approval["revision"]
                cur.execute(
                    f"UPDATE {SCHEMA}.{PROPOSALS} SET state = %(state)s,"
                    " selected_option_id = %(selected_option_id)s,"
                    " selected_revision = %(selected_revision)s,"
                    " version = version + 1, updated_at = now()"
                    " WHERE proposal_id = %(proposal_id)s RETURNING " + ", ".join(PROPOSAL_COLUMNS),
                    update,
                )
                updated = dict(cur.fetchone())
            conn.commit()
        return SignResult(proposal=updated, signature=inserted, replayed=False)

    def _with_precondition_hash(
        self,
        conn,
        proposal_id: str,
        revision: int,
        signature: Mapping[str, Any],
        option_id: Any,
    ) -> dict[str, Any]:
        row = self._revision_sync(conn, proposal_id, revision)
        if row is None:
            raise ProposalConflict(f"修订 {revision} 不存在，无法计算组合哈希")
        base = row.get("base_preconditions") or {}
        options = row.get("options") or []
        option = next(
            (item for item in options if item.get("option_id") == option_id), None
        )
        if option is None:
            raise ProposalConflict(f"修订 {revision} 中没有选项 {option_id}")
        target = option.get("target_preconditions")
        if not isinstance(target, Mapping) or not target:
            raise ProposalConflict(
                f"选项 {option_id} 缺少 target_preconditions，无法计算组合哈希"
            )
        declared_target = option.get("target_precondition_hash")
        if declared_target and declared_target != canonical_hash(dict(target)):
            raise ProposalConflict(
                f"选项 {option_id} 的 target_precondition_hash 与 target_preconditions 不一致"
            )
        computed = precondition_hash(dict(base), dict(target))
        expected = signature.get("expected_precondition_hash")
        if expected and expected != computed:
            raise ProposalConflict(
                "precondition_hash 不匹配：请求声明 "
                f"{expected}，服务端按当前修订计算 {computed}"
            )
        return {**signature, "precondition_hash": computed}

    @staticmethod
    def _state_after_signature(
        proposal: Mapping[str, Any],
        signatures: Sequence[Mapping[str, Any]],
        inserted: Mapping[str, Any],
    ) -> str:
        """签章之后的目标状态；只做「能否进 APPROVED / 是否终结」这一层判断。"""
        if vetoes(signatures):
            return VETOED
        if inserted["kind"] == "REJECT":
            return REJECTED
        if proposal["state"] != PENDING_APPROVAL:
            return str(proposal["state"])
        approval = effective_approval(signatures)
        if approval is None:
            return PENDING_APPROVAL
        if missing_signoffs(
            proposal["required_signoffs"],
            signatures,
            current_revision=int(proposal["current_revision"]),
        ):
            return PENDING_APPROVAL
        return APPROVED

    def _transition_sync(self, proposal_id: str, expected_version: int, target_state: str) -> dict[str, Any]:
        if target_state not in PROPOSAL_STATES:
            raise ProposalStateError(f"未知提案状态: {target_state}")
        with self._connect() as conn:
            with conn.cursor() as cur:
                proposal = self._lock_sync(cur, proposal_id)
                current = str(proposal["state"])
                if can_transition(current, target_state):
                    pass
                elif int(proposal["version"]) != int(expected_version):
                    raise ProposalConflict(
                        f"版本冲突：库中 {proposal['version']}，期望 {expected_version}"
                    )
                else:
                    assert_transition(current, target_state)
                if target_state == "EXECUTING" and not proposal["selected_option_id"]:
                    raise ProposalStateError("未选定 Option 不能进入 EXECUTING")
                cur.execute(
                    f"UPDATE {SCHEMA}.{PROPOSALS} SET state = %(state)s, version = version + 1,"
                    " updated_at = now() WHERE proposal_id = %(proposal_id)s"
                    " AND version = %(version)s RETURNING " + ", ".join(PROPOSAL_COLUMNS),
                    {"state": target_state, "proposal_id": proposal_id, "version": expected_version},
                )
                row = cur.fetchone()
                if row is None:
                    raise ProposalConflict("版本守卫更新 0 行（并发修改）")
                updated = dict(row)
            conn.commit()
        return updated

    def _list_sync(
        self, *, warehouse: str, scenario: str, state: str | None, limit: int
    ) -> list[dict[str, Any]]:
        clauses = ["warehouse = %(warehouse)s", "scenario = %(scenario)s"]
        params: dict[str, Any] = {"warehouse": warehouse, "scenario": scenario, "limit": limit}
        if state is not None:
            clauses.append("state = %(state)s")
            params["state"] = state
        sql = _SELECT_PROPOSAL + " WHERE " + " AND ".join(clauses) + " ORDER BY created_at DESC LIMIT %(limit)s"
        with self._connect() as conn, conn.cursor() as cur:
            cur.execute(sql, params)
            return [dict(row) for row in cur.fetchall()]

    # ---------- 异步封装 ----------

    async def table_present(self) -> bool:
        return await asyncio.to_thread(self._guard, self._table_present_sync)

    async def get(self, proposal_id: str) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._guard, self._get_sync, proposal_id)

    async def signatures(self, proposal_id: str) -> list[dict[str, Any]]:
        def _call() -> list[dict[str, Any]]:
            with self._connect() as conn:
                return self._signatures_sync(conn, proposal_id)

        return await asyncio.to_thread(self._guard, _call)

    async def revision(self, proposal_id: str, revision: int) -> dict[str, Any] | None:
        """读某一版修订（放行预检要拿 `evidence_items`，只读）。"""

        def _call() -> dict[str, Any] | None:
            with self._connect() as conn:
                return self._revision_sync(conn, proposal_id, int(revision))

        return await asyncio.to_thread(self._guard, _call)

    async def create(self, proposal: Mapping[str, Any], revision: Mapping[str, Any]) -> CreateResult:
        return await asyncio.to_thread(self._guard, self._create_sync, dict(proposal), dict(revision))

    async def add_revision(
        self, proposal_id: str, revision: Mapping[str, Any], *, expected_version: int | None = None
    ) -> dict[str, Any]:
        def _call() -> dict[str, Any]:
            return self._add_revision_sync(proposal_id, dict(revision), expected_version=expected_version)

        return await asyncio.to_thread(self._guard, _call)

    async def sign(self, proposal_id: str, signature: Mapping[str, Any]) -> SignResult:
        return await asyncio.to_thread(self._guard, self._sign_sync, proposal_id, dict(signature))

    async def transition(self, proposal_id: str, expected_version: int, target_state: str) -> dict[str, Any]:
        return await asyncio.to_thread(
            self._guard, self._transition_sync, proposal_id, expected_version, target_state
        )

    async def list_proposals(
        self, *, warehouse: str, scenario: str, state: str | None = None, limit: int = 50
    ) -> list[dict[str, Any]]:
        return await asyncio.to_thread(
            self._guard,
            lambda: self._list_sync(warehouse=warehouse, scenario=scenario, state=state, limit=limit),
        )
