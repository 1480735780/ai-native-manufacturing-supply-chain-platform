"""S2 端点：V024 证据 Manifest 只读查询 + V025 提案建单/修订/签章/查询。

边界（刻意保持克制，F-131 收口口径）：
- 只挂 Python 侧 `wms-agent` 的端点，**不切 live、不改 Java/C++、不触发任何执行**；
  真正的执行入口（`EXECUTING → EXECUTED`）留给 M2 放行后的独立片子。
- 鉴权沿用 `app.security.require_principal`（JWT 自验）；角色从令牌 `authorities` 推导，
  请求体声明的角色必须在令牌角色集合内，否则 403。
- **人类签章/修订端点不接受服务令牌**（`agent_service` / `agent_auto_exec` /
  `agent_fallback_exec` 一律 403）；`s2_qa` 只能会签（`SIGN_OFF`）/ 否决（`VETO`），
  既不能批准也不能改写方案。HTTP 层拒绝越权，业务不变量仍由
  `app.s2.proposals.assert_new_signature` 兜底，避免把规则复制成两套。
- **Q1 组合哈希在服务端计算**：`APPROVE_*` 的 `precondition_hash` 由服务端按
  「当前修订 `base_preconditions` + 目标选项 `target_preconditions`」算出并落库，
  调用方可传 `expected_precondition_hash` 做前置比对，不符返 409。

错误外壳与既有 router 保持一致：`{"code": ..., "message": ..., "data": null}`。
"""

from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Any, Literal

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field

from app.s2.budget import build_snapshot, period_key, utcnow
from app.s2.budget_store import (
    BudgetConflict,
    BudgetNotFound,
    PostgresS2BudgetStore,
    S2BudgetStoreUnavailableError,
)
from app.s2.manifest_store import (
    PostgresS2ManifestStore,
    S2ManifestStoreUnavailableError,
)
from app.s2.proposal_store import (
    PostgresS2ProposalStore,
    ProposalConflict,
    ProposalNotFound,
    S2ProposalStoreUnavailableError,
)
from app.s2.proposals import (
    ACTION_CODES,
    ACTIVE_STATES,
    APPROVAL_KINDS,
    APPROVAL_ROLES,
    PROPOSAL_STATES,
    ROLES_ALLOWED_TO_APPROVE,
    ProposalError,
    blocker_bucket,
    ProposalKeyError,
    ProposalStateError,
    build_proposal,
    live_blockers,
)
from app.security import Principal, is_service_account, require_principal

router = APIRouter(prefix="/s2")

CODE_SUCCESS = 10000
CODE_NOT_FOUND = 9999
CODE_CONFLICT = 9996
CODE_FORBIDDEN = 9997
CODE_UNAVAILABLE = 9998
CODE_BAD_REQUEST = 9994

# 组合视图允许按场景筛选（与 V024 的 scenario 取值对齐）。
ACTIVE_SCENARIOS = frozenset({"B", "C"})

_SHA256 = r"^[0-9a-f]{64}$"


class _RoleError(Exception):
    """角色不足，调用方返回 403。"""


# ---------- 依赖：store 从 app.state 取，未配置即 503 ----------


def get_s2_manifest_store(request: Request) -> PostgresS2ManifestStore | None:
    return getattr(request.app.state, "s2_manifest_store", None)


def get_s2_proposal_store(request: Request) -> PostgresS2ProposalStore | None:
    return getattr(request.app.state, "s2_proposal_store", None)


def get_s2_budget_store(request: Request) -> PostgresS2BudgetStore | None:
    return getattr(request.app.state, "s2_budget_store", None)


# ---------- 响应外壳 ----------


def _json_safe(value: Any) -> Any:
    """把 psycopg 取出的行转成可 JSON 化的结构（datetime/Decimal/嵌套容器）。"""
    from datetime import date, datetime as _dt
    from decimal import Decimal

    if isinstance(value, (_dt, date)):
        return value.isoformat()
    if isinstance(value, Decimal):
        return float(value)
    if isinstance(value, dict):
        return {str(key): _json_safe(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_json_safe(item) for item in value]
    return value


def _ok(data: Any, *, status_code: int = 200) -> JSONResponse:
    return JSONResponse(
        status_code=status_code,
        content={"code": CODE_SUCCESS, "message": "ok", "data": _json_safe(data)},
    )


def _fail(status_code: int, code: int, message: str) -> JSONResponse:
    return JSONResponse(
        status_code=status_code,
        content={"code": code, "message": message, "data": None},
    )


def _forbidden(message: str) -> JSONResponse:
    return _fail(403, CODE_FORBIDDEN, message)


def _not_found(message: str) -> JSONResponse:
    return _fail(404, CODE_NOT_FOUND, message)


def _conflict(message: str) -> JSONResponse:
    return _fail(409, CODE_CONFLICT, message)


def _bad_request(message: str) -> JSONResponse:
    return _fail(400, CODE_BAD_REQUEST, message)


def _unavailable(message: str) -> JSONResponse:
    return _unavailable_response(message)


def _unavailable_response(message: str) -> JSONResponse:
    return _fail(503, CODE_UNAVAILABLE, message)


# ---------- 角色与身份 ----------


def _token_roles(principal: Principal) -> set[str]:
    """令牌里真正属于 S2 审批体系的角色。"""
    return {authority for authority in principal.authorities if authority in APPROVAL_ROLES}


def _actor_id(principal: Principal) -> str:
    actor = principal.user_id or principal.user_name
    if not actor:
        raise ProposalStateError("令牌缺少可用身份（user_id / user_name 都为空）")
    return str(actor)


def _resolve_role(principal: Principal, declared: str | None) -> str:
    """令牌角色为权威；请求体只能收窄、不能扩权。"""
    roles = _token_roles(principal)
    if not roles:
        raise _RoleError("令牌不含任何 S2 审批角色")
    if declared is None:
        if len(roles) != 1:
            raise _RoleError(f"令牌含多个 S2 角色 {sorted(roles)}，请求必须显式声明 role")
        return next(iter(roles))
    if declared not in roles:
        raise _RoleError(f"令牌不含角色 {declared}")
    return declared


# ---------- 请求体 ----------


class RevisionBody(BaseModel):
    """提案修订体（V025 `agent_s2_proposal_revisions` 的必填内容）。"""

    model_config = ConfigDict(extra="forbid")

    options: list[dict[str, Any]] = Field(min_length=1, max_length=3)
    option_count: int = Field(ge=1, le=3)
    fallback_plan: dict[str, Any]
    base_preconditions: dict[str, Any]
    base_precondition_hash: str = Field(pattern=_SHA256)
    evidence_items: list[dict[str, Any]] = []
    rule_hits: list[dict[str, Any]] = []
    rationale: str | None = None
    candidate_set_hash: str = Field(pattern=_SHA256)
    config_hash: str = Field(pattern=_SHA256)


class ProposalCreateBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    warehouse: str = Field(min_length=1, max_length=32)
    scenario: Literal["B", "C"]
    action_code: str
    owner_role: str
    decision_unit_ids: list[str] = Field(min_length=1)
    subject: dict[str, Any]
    snapshot_token: str = Field(min_length=1, max_length=64)
    config_hash: str = Field(pattern=_SHA256)
    manifest_id: str | None = Field(default=None, max_length=64)
    required_signoffs: list[str] = []
    veto_roles: list[str] = []
    expires_at: datetime | None = None
    revision: RevisionBody


class AddRevisionBody(RevisionBody):
    expected_version: int | None = None


class SignatureBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    kind: Literal["SIGN_OFF", "APPROVE_AS_IS", "APPROVE_MODIFIED", "REJECT", "VETO"]
    role: str | None = None
    revision: int | None = Field(default=None, ge=1)
    option_id: str | None = None
    reason_code: str | None = None
    reason_detail: str | None = None
    expected_precondition_hash: str | None = Field(default=None, pattern=_SHA256)


def _revision_payload(body: RevisionBody, *, created_by: str) -> dict[str, Any]:
    return {
        "options": body.options,
        "option_count": body.option_count,
        "fallback_plan": body.fallback_plan,
        "base_preconditions": body.base_preconditions,
        "base_precondition_hash": body.base_precondition_hash,
        "evidence_items": body.evidence_items,
        "rule_hits": body.rule_hits,
        "rationale": body.rationale,
        "candidate_set_hash": body.candidate_set_hash,
        "config_hash": body.config_hash,
        "created_by": created_by,
    }


# ---------- 只读：Manifest ----------


@router.get("/manifests")
async def list_manifests(
    principal: Principal = Depends(require_principal),
    store: PostgresS2ManifestStore | None = Depends(get_s2_manifest_store),
    warehouse: str = Query(min_length=1, max_length=32),
    scenario: Literal["A1", "B", "C"] = Query(),
    limit: int = Query(default=50, ge=1, le=500),
) -> JSONResponse:
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 Manifest 存储未配置（需要 postgres 后端与 PG DSN）")
    try:
        items = await store.list_recent(warehouse=warehouse, scenario=scenario, limit=limit)
    except S2ManifestStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    return _ok({"items": items, "count": len(items)})


@router.get("/manifests/{manifest_id}")
async def get_manifest(
    manifest_id: str,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ManifestStore | None = Depends(get_s2_manifest_store),
) -> JSONResponse:
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 Manifest 存储未配置（需要 postgres 后端与 PG DSN）")
    try:
        manifest = await store.get(manifest_id)
    except S2ManifestStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    if manifest is None:
        return _not_found(f"Manifest 不存在: {manifest_id}")
    return _ok(manifest)


# ---------- 提案：建单 / 查询 ----------


@router.post("/proposals")
async def create_proposal(
    body: ProposalCreateBody,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
) -> JSONResponse:
    try:
        role = _resolve_role(principal, body.owner_role)
        actor = _actor_id(principal)
    except _RoleError as exc:
        return _forbidden(str(exc))
    except ProposalStateError as exc:
        return _bad_request(str(exc))

    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")
    if body.action_code not in ACTION_CODES:
        return _bad_request(f"未知动作码: {body.action_code}")

    at = datetime.now(timezone.utc)
    try:
        proposal = build_proposal(
            warehouse=body.warehouse,
            scenario=body.scenario,
            action_code=body.action_code,
            owner_role=role,
            decision_unit_ids=body.decision_unit_ids,
            subject=body.subject,
            at=at,
            snapshot_token=body.snapshot_token,
            config_hash=body.config_hash,
            manifest_id=body.manifest_id,
            required_signoffs=body.required_signoffs,
            veto_roles=body.veto_roles,
            expires_at=body.expires_at,
            owner_actor_id=actor,
        )
    except ProposalKeyError as exc:
        return _bad_request(str(exc))
    except ProposalError as exc:
        return _bad_request(str(exc))

    revision = _revision_payload(body.revision, created_by=actor)
    try:
        result = await store.create(proposal, revision)
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    except ProposalConflict as exc:
        return _conflict(str(exc))
    except ProposalStateError as exc:
        return _conflict(str(exc))
    except ProposalError as exc:
        return _bad_request(str(exc))
    return _ok(
        {"proposal": result.proposal, "replayed": result.replayed},
        status_code=200 if result.replayed else 201,
    )


@router.get("/proposals")
async def list_proposals(
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
    warehouse: str = Query(min_length=1, max_length=32),
    scenario: Literal["B", "C"] = Query(),
    state: str | None = Query(default=None),
    limit: int = Query(default=50, ge=1, le=500),
) -> JSONResponse:
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")
    if state is not None and state not in PROPOSAL_STATES:
        return _bad_request(f"未知提案状态: {state}")
    try:
        items = await store.list_proposals(
            warehouse=warehouse, scenario=scenario, state=state, limit=limit
        )
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    return _ok({"items": items, "count": len(items)})


@router.get("/proposals/{proposal_id}")
async def get_proposal(
    proposal_id: str,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
) -> JSONResponse:
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")
    try:
        proposal = await store.get(proposal_id)
        if proposal is None:
            return _not_found(f"提案不存在: {proposal_id}")
        signatures = await store.signatures(proposal_id)
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    return _ok({"proposal": proposal, "signatures": signatures})


# ---------- 提案：追加修订 ----------


@router.get("/proposals/{proposal_id}/readiness")
async def proposal_readiness(
    proposal_id: str,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
    budget_store: PostgresS2BudgetStore | None = Depends(get_s2_budget_store),
) -> JSONResponse:
    """live 放行预检（只读）：回答「还差什么」，不改任何状态。"""
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")
    try:
        proposal = await store.get(proposal_id)
        if proposal is None:
            return _not_found(f"提案不存在: {proposal_id}")
        signatures = await store.signatures(proposal_id)
        revision = await store.revision(proposal_id, int(proposal.get("current_revision") or 1))
        budget_state: str | None = None
        budget_admission: str | None = None
        if budget_store is not None:
            buckets = await budget_store.list(
                warehouse=proposal.get("warehouse") or "W01",
                scope_kind="SCENARIO_DAY",
                period=period_key("SCENARIO_DAY", utcnow()),
                limit=10,
            )
            for snapshot in buckets:
                if snapshot.scenario == proposal.get("scenario"):
                    budget_state = snapshot.state
                    # admission() 是 {B, C} 两个场景的字典；预检只认本场景的 ALLOW / DEGRADE。
                    budget_admission = snapshot.admission().get(snapshot.scenario)
                    break

    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))

    return _ok(_readiness_payload(proposal, signatures, revision, budget_state, budget_admission))


def _readiness_payload(
    proposal: dict,
    signatures: list[dict],
    revision: dict | None,
    budget_state: str | None,
    budget_admission: str | None,
) -> dict:
    """单条提案的预检结果（详情端点与组合视图共用，避免两处判定漂移）。"""
    evidence_items = list((revision or {}).get("evidence_items") or [])
    blockers = live_blockers(
        proposal,
        evidence_items,
        signatures=signatures,
        budget_admission=budget_admission if proposal.get("scenario") == "B" else None,
        budget_state=budget_state,
        now=utcnow(),
    )
    return {
        "ready": not blockers,
        "blockers": blockers,
        "proposal": {
            "proposal_id": proposal.get("proposal_id"),
            "state": proposal.get("state"),
            "current_revision": proposal.get("current_revision"),
            "manifest_id": proposal.get("manifest_id"),
            "scenario": proposal.get("scenario"),
            "warehouse": proposal.get("warehouse"),
        },
        "budget": {"state": budget_state, "admission": budget_admission},
    }


@router.post("/proposals/{proposal_id}/revisions")
async def add_revision(
    proposal_id: str,
    body: AddRevisionBody,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
) -> JSONResponse:
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if is_service_account(principal):
        return _forbidden("服务令牌不能改写提案方案，请用人类账号发起修订")
    if not (_token_roles(principal) - {"s2_qa"}):
        return _forbidden("s2_qa 只能会签或否决，不能改写方案")
    try:
        actor = _actor_id(principal)
    except ProposalStateError as exc:
        return _bad_request(str(exc))
    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")

    revision = _revision_payload(body, created_by=actor)
    try:
        proposal = await store.add_revision(
            proposal_id, revision, expected_version=body.expected_version
        )
    except ProposalNotFound:
        return _not_found(f"提案不存在: {proposal_id}")
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    except ProposalConflict as exc:
        return _conflict(str(exc))
    except ProposalStateError as exc:
        return _conflict(str(exc))
    except ProposalError as exc:
        return _bad_request(str(exc))
    return _ok({"proposal": proposal}, status_code=201)


# ---------- 提案：签章 ----------


@router.post("/proposals/{proposal_id}/signatures")
async def sign_proposal(
    proposal_id: str,
    body: SignatureBody,
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
) -> JSONResponse:
    try:
        role = _resolve_role(principal, body.role)
        actor = _actor_id(principal)
    except _RoleError as exc:
        return _forbidden(str(exc))
    except ProposalStateError as exc:
        return _bad_request(str(exc))

    # 授权边界在 HTTP 层先拦（越权是 403），业务不变量仍由 assert_new_signature 兜（409/400）。
    if is_service_account(principal):
        return _forbidden("服务令牌不能代替人类签章（签章必须由人类账号落章）")
    if body.kind in APPROVAL_KINDS and role not in ROLES_ALLOWED_TO_APPROVE:
        return _forbidden(f"角色 {role} 无批准权（s2_qa 只能会签或否决）")
    if body.kind == "VETO" and role != "s2_qa":
        return _forbidden(f"角色 {role} 无质量否决权（只有 s2_qa 可以否决）")

    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")

    signature: dict[str, Any] = {
        "signature_id": str(uuid.uuid4()),
        "kind": body.kind,
        "role": role,
        "actor_id": actor,
        "option_id": body.option_id,
        "reason_code": body.reason_code,
        "reason_detail": body.reason_detail,
        # APPROVE_* 的组合哈希由仓储在锁内按当前修订 + 目标选项算出并覆盖（Q1）。
        "precondition_hash": None,
        "expected_precondition_hash": body.expected_precondition_hash,
        "grant_jti": None,
    }
    # 不传 revision 时由仓储取提案当前修订；传了 None 会让仓储 int(None) 崩掉。
    if body.revision is not None:
        signature["revision"] = body.revision
    try:
        result = await store.sign(proposal_id, signature)
    except ProposalNotFound:
        return _not_found(f"提案不存在: {proposal_id}")
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    except ProposalConflict as exc:
        return _conflict(str(exc))
    except ProposalStateError as exc:
        return _conflict(str(exc))
    except ProposalError as exc:
        return _bad_request(str(exc))
    return _ok(
        {
            "proposal": result.proposal,
            "signature": result.signature,
            "replayed": result.replayed,
        },
        status_code=200 if result.replayed else 201,
    )


# ---------- 预算：只读熔断看板（V027） ----------


@router.get("/budget/guard")
async def list_budget_guards(
    principal: Principal = Depends(require_principal),
    store: PostgresS2BudgetStore | None = Depends(get_s2_budget_store),
    warehouse: str | None = Query(default=None, min_length=1, max_length=32),
    scope_kind: Literal["SCENARIO_DAY", "GLOBAL_MONTH"] | None = Query(default=None),
    period: str | None = Query(default=None, pattern=r"^[0-9]{4}-[0-9]{2}(-[0-9]{2})?$"),
    limit: int = Query(default=50, ge=1, le=200),
) -> JSONResponse:
    """列出预算桶与其档位。

    只读：消费入口（`consume`）不开 HTTP 端点，写入方留待 tick / 提案结算片接入，
    所以本端点不会改变任何预算状态，也不会触发降级动作。
    """
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if store is None:
        return _unavailable_response("S2 预算存储未配置（需要 postgres 后端与 PG DSN）")
    try:
        items = await store.list(
            warehouse=warehouse, scope_kind=scope_kind, period=period, limit=limit
        )
    except S2BudgetStoreUnavailableError as exc:
        return _unavailable_response(str(exc))
    except BudgetConflict as exc:
        return _conflict(str(exc))
    payload = [item.as_dict() for item in items]
    thresholds = {
        "warn": 0.80,
        "degrade_scenario_c": 0.95,
        "exhausted": 1.00,
        "rule": "80% 告警；95% 优先降级场景 C、保场景 B；100% 全量 DEGRADED_RULE_ONLY",
    }
    return _ok({"items": payload, "count": len(payload), "thresholds": thresholds})


@router.get("/readiness/summary")
async def readiness_summary(
    warehouse: str = Query(default="W01", min_length=1, max_length=32),
    scenario: str = Query(default="B"),
    limit: int = Query(default=20, ge=1, le=50),
    principal: Principal = Depends(require_principal),
    store: PostgresS2ProposalStore | None = Depends(get_s2_proposal_store),
    budget_store: PostgresS2BudgetStore | None = Depends(get_s2_budget_store),
) -> JSONResponse:
    """审批组合视图（只读）：把活跃提案的放行缺口按桶汇总，回答「今天卡在哪」。

    与单条 `readiness` 用同一个 `_readiness_payload`，避免两处判定漂移。
    `limit` 是**参与统计的提案上限**，不是分页：组合视图回答的是「当下这批」而非全量历史。
    """
    if not _token_roles(principal):
        return _forbidden("令牌不含任何 S2 审批角色")
    if scenario not in ACTIVE_SCENARIOS:
        return _bad_request(f"未知场景: {scenario}")
    if store is None:
        return _unavailable_response("S2 提案存储未配置（需要 postgres 后端与 PG DSN）")

    try:
        collected: dict[str, dict] = {}
        for state in sorted(ACTIVE_STATES):
            for proposal in await store.list_proposals(
                warehouse=warehouse, scenario=scenario, state=state, limit=limit
            ):
                collected.setdefault(str(proposal.get("proposal_id")), proposal)
                if len(collected) >= limit:
                    break
            if len(collected) >= limit:
                break

        budget_state: str | None = None
        budget_admission: str | None = None
        if budget_store is not None:
            buckets = await budget_store.list(
                warehouse=warehouse,
                scope_kind="SCENARIO_DAY",
                period=period_key("SCENARIO_DAY", utcnow()),
                limit=10,
            )
            for snapshot in buckets:
                if snapshot.scenario == scenario:
                    budget_state = snapshot.state
                    # 同单条预检：只取本场景的 ALLOW / DEGRADE。传整本字典会让预检恒判「不等于 ALLOW」。
                    budget_admission = snapshot.admission().get(scenario)
                    break

        counts: dict[str, int] = {}
        ready = 0
        stale = 0
        examples: list[dict] = []
        for proposal_id, proposal in list(collected.items())[:limit]:
            signatures = await store.signatures(proposal_id)
            revision = await store.revision(proposal_id, int(proposal.get("current_revision") or 1))
            payload = _readiness_payload(
                proposal, signatures, revision, budget_state, budget_admission
            )
            buckets_for_one = sorted({blocker_bucket(b["code"]) for b in payload["blockers"]})
            if payload["ready"]:
                ready += 1
                continue
            if "EXPIRED" in buckets_for_one:
                stale += 1
            for bucket in buckets_for_one:
                counts[bucket] = counts.get(bucket, 0) + 1
            if len(examples) < 5:
                examples.append(
                    {
                        "proposal_id": proposal_id,
                        "state": proposal.get("state"),
                        "buckets": buckets_for_one,
                    }
                )
    except S2ProposalStoreUnavailableError as exc:
        return _unavailable_response(str(exc))

    evaluated = len(collected)
    ordered = sorted(counts.items(), key=lambda item: (-item[1], item[0]))
    return _ok(
        {
            "warehouse": warehouse,
            "scenario": scenario,
            "evaluated": evaluated,
            "ready": ready,
            "blocked": evaluated - ready,
            "stale_active": stale,
            "counts": [{"code": code, "proposals": total} for code, total in ordered],
            "blocked_examples": examples,
            "budget": {"state": budget_state, "admission": budget_admission},
        }
    )

__all__ = [
    "router",
    "get_s2_manifest_store",
    "get_s2_proposal_store",
    "get_s2_budget_store",
]
