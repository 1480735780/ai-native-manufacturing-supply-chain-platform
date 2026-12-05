"""S2 提案 / 修订 / 会签的纯函数层（无 I/O，可离线复现）。

口径来源：PRD v1.1 §10（2026-12-01 冻结）+ `harness/plans/s2-v025-signoff-sheet.md`（2026-12-03 已签）。

签死的四条（实现与测试都以此为准）：
* **Q1 组合哈希**：审批绑定的值 = `sha256(canonical({"base": …, "target": …}))`。
  执行前要同时 CAS 重验 base 与 target，而 MySQL 只有单列 `agent_exec_grant_used.precondition_hash`。
* **Q2 审批序号**：每提案从 1 起单调；分配动作在 `proposal_store.sign()` 的事务里，不在本层。
* **Q6 防风暴键**：5 分钟时间桶 + `sha256(canonical(subject))`；唯一性只覆盖活跃态（DB 层部分唯一索引）。
* **Q4/Q5 live 门禁**：`manifest_id` 必须非空；任一证据项 `UNVERIFIED` 即禁 live。

本模块**不判断业务对错**（那是 Java 领域服务与 PRD §7 的事），只判断「编排状态是否允许往下走」。
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Iterable, Mapping, Sequence
from datetime import datetime, timezone
from typing import Any

SCENARIO_B = "B"
SCENARIO_C = "C"
SCENARIOS = frozenset({SCENARIO_B, SCENARIO_C})

ACTION_CODES = frozenset(
    {
        "SPECIAL_ACCEPT",
        "REJECT_RETURN",
        "SUBOPTIMAL_ZONE_PUTAWAY",
        "SPLIT_PUTAWAY",
        "MIXED_ZONE_PUTAWAY",
        "RELOCATE_THEN_PUTAWAY",
    }
)

PENDING_APPROVAL = "PENDING_APPROVAL"
APPROVED = "APPROVED"
REJECTED = "REJECTED"
VETOED = "VETOED"
EXPIRED = "EXPIRED"
EXECUTING = "EXECUTING"
EXECUTED = "EXECUTED"
PARTIALLY_EXECUTED = "PARTIALLY_EXECUTED"
FAILED = "FAILED"
STALE = "STALE"

PROPOSAL_STATES = frozenset(
    {
        PENDING_APPROVAL,
        APPROVED,
        REJECTED,
        VETOED,
        EXPIRED,
        EXECUTING,
        EXECUTED,
        PARTIALLY_EXECUTED,
        FAILED,
        STALE,
    }
)

#: Q6：只有这三个状态占用 dedup_key，终态之后可重新提案。
ACTIVE_STATES = frozenset({PENDING_APPROVAL, APPROVED, EXECUTING})
TERMINAL_STATES = PROPOSAL_STATES - ACTIVE_STATES

#: 允许追加修订的状态。`APPROVED` 也允许，但追加后回到 `PENDING_APPROVAL`——内容变了必须重议；
#: 已在 `EXECUTING` 及之后的提案不允许追加修订，否则执行分支会与签章脱节。
REVISION_RESET_STATES = frozenset({PENDING_APPROVAL, APPROVED})

#: 跃迁表只有这一处（Q3）：V025 与 V026 都调用它，不各自复制。
ALLOWED_TRANSITIONS: Mapping[str, frozenset[str]] = {
    PENDING_APPROVAL: frozenset({APPROVED, REJECTED, VETOED, EXPIRED, STALE}),
    # 已批准仍可被质量否决（食品安全否决权不受商业审批阻断），与
    # `_state_after_signature()` 的 VETO 分支保持一致；但一旦进入 EXECUTING
    # 就只剩执行终态，不允许跳回 REJECTED/VETOED。
    APPROVED: frozenset({EXECUTING, VETOED, EXPIRED, STALE}),
    EXECUTING: frozenset({EXECUTED, PARTIALLY_EXECUTED, FAILED}),
    # 执行失败不进「自动重试」：要么人工重提（新提案），要么走部分成功口径。
    FAILED: frozenset(),
    PARTIALLY_EXECUTED: frozenset({EXECUTED}),
    EXECUTED: frozenset(),
    REJECTED: frozenset(),
    VETOED: frozenset(),
    EXPIRED: frozenset(),
    STALE: frozenset(),
}

APPROVAL_KINDS = frozenset({"APPROVE_AS_IS", "APPROVE_MODIFIED"})
SIGNATURE_KINDS = frozenset(
    {"APPROVE_AS_IS", "APPROVE_MODIFIED", "REJECT", "VETO", "SIGN_OFF", "ARBITRATE"}
)

#: Q7 已签：4 复用 + 1 新增（`s2_qa` 只做质量否决/会签，不与商业、班组角色混用）。
#: `gly` 只作为仓经理缺位时的兜底，不参与质量否决。
APPROVAL_ROLES = frozenset({"s1_ops", "s1_ldr", "s1_sup", "ckjl", "gly", "s2_qa"})

#: 只有 owner 角色能落 APPROVE_*（PRD §10.4：选哪个 Option 不改变审批人）。
#: `s2_qa` 只能 SIGN_OFF / VETO，不能批准——食品安全否决权与商业批准权必须分离。
ROLES_ALLOWED_TO_APPROVE = frozenset({"s1_ops", "s1_ldr", "s1_sup", "ckjl", "gly"})

EVIDENCE_CONSISTENCY = frozenset({"STRONG", "BOUNDED_STALE", "UNVERIFIED"})
LIVE_CONSISTENCY = frozenset({"STRONG", "BOUNDED_STALE"})

DEDUP_BUCKET_SECONDS = 300


class ProposalError(ValueError):
    """提案层错误基类（口径问题，不是 PG 不可用）。"""


class ProposalKeyError(ProposalError):
    """键长度 / 枚举值越界：会直接导致写回 MySQL 时截断或 409。"""


class ProposalStateError(ProposalError):
    """当前状态不允许该动作。"""


class LiveNotAllowed(ProposalError):
    """live 放行门禁未通过；`reasons` 是稳定的原因码，便于前端/审计展示。"""

    def __init__(self, reasons: Sequence[str]) -> None:
        self.reasons = tuple(dict.fromkeys(reasons))
        super().__init__("live 放行被拒绝: " + ",".join(self.reasons))

    @property
    def codes(self) -> tuple[str, ...]:
        return self.reasons


def _json_default(value: Any) -> Any:
    if isinstance(value, datetime):
        return value.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")
    return str(value)


def canonical_json(value: Any) -> str:
    """确定性 JSON：键排序、无多余空白、非 ASCII 不转义。

    同一个 Python 结构在任何机器上都必须得到同一串字节，否则哈希不可复核。
    """
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), default=_json_default)


def canonical_hash(value: Any) -> str:
    return hashlib.sha256(canonical_json(value).encode("utf-8")).hexdigest()


def precondition_hash(base_preconditions: Mapping[str, Any], target_preconditions: Mapping[str, Any]) -> str:
    """Q1 已签：组合哈希。base 与 target 任一变化都必须换出一个新值。"""
    return canonical_hash({"base": dict(base_preconditions), "target": dict(target_preconditions)})


def dedup_key(subject: Mapping[str, Any], at: datetime, *, bucket_seconds: int = DEDUP_BUCKET_SECONDS) -> str:
    """Q6 已签：5 分钟时间桶 + subject 的 canonical 哈希。

    只合并「同一时间桶内、同一主体集合」的冲突；桶外或主体不同都算新提案。
    """
    if bucket_seconds <= 0:
        raise ProposalError("bucket_seconds 必须为正")
    if at.tzinfo is None:
        raise ProposalError("dedup_key 需要带时区的时间，避免跨机漂移")
    bucket = (int(at.timestamp()) // bucket_seconds) * bucket_seconds
    return canonical_hash({"bucket": bucket, "subject": dict(subject)})


def proposal_id_for(warehouse: str, scenario: str, action_code: str, dedup: str) -> str:
    """确定性提案号（≤64 字符，可安全写回 MySQL VARCHAR(64)）。"""
    digest = canonical_hash(
        {"warehouse": warehouse, "scenario": scenario, "action_code": action_code, "dedup": dedup}
    )
    return f"p2-{digest[:48]}"


def assert_key_limits(**values: str | None) -> None:
    """跨库长度不变量：凡是会写回 MySQL VARCHAR(64) 的键都必须 ≤64。"""
    for name, value in values.items():
        if value is not None and len(value) > 64:
            raise ProposalKeyError(f"{name} 超过 64 字符（MySQL 侧会被截断）: {len(value)}")


def can_transition(current: str, target: str) -> bool:
    if current not in PROPOSAL_STATES or target not in PROPOSAL_STATES:
        return False
    return target in ALLOWED_TRANSITIONS[current]


def assert_transition(current: str, target: str) -> None:
    if current not in PROPOSAL_STATES:
        raise ProposalStateError(f"未知提案状态: {current}")
    if target not in ALLOWED_TRANSITIONS[current]:
        raise ProposalStateError(f"不允许的跃迁: {current} -> {target}")


def effective_approval(signatures: Iterable[Mapping[str, Any]]) -> Mapping[str, Any] | None:
    """当前生效的那一次审批（部分唯一索引保证至多一条）。"""
    live = [
        sig
        for sig in signatures
        if sig.get("kind") in APPROVAL_KINDS and sig.get("superseded_at") is None
    ]
    if not live:
        return None
    return max(live, key=lambda sig: int(sig.get("approval_seq", 0)))


def approval_signatures(signatures: Iterable[Mapping[str, Any]]) -> list[Mapping[str, Any]]:
    return [sig for sig in signatures if sig.get("kind") in APPROVAL_KINDS]


def vetoes(signatures: Iterable[Mapping[str, Any]]) -> list[Mapping[str, Any]]:
    """VETO 是终态且不可被后续审批覆盖；一次否决即永久阻断该提案。"""
    return [sig for sig in signatures if sig.get("kind") == "VETO"]


def missing_signoffs(
    required_signoffs: Sequence[str],
    signatures: Iterable[Mapping[str, Any]],
    *,
    current_revision: int | None = None,
) -> tuple[str, ...]:
    """强制会签还缺哪些角色（只认 SIGN_OFF，且必须来自该角色本人）。

    ``current_revision`` 给定时只计入该修订的会签：追加修订会把旧修订的会签
    一并 supersede，但「旧修订签过」本来也不该让新修订免签——这是同一件事的
    两道保险，缺一条都会出现「内容已改、会签却还是上一版」的漏洞。
    """
    present = {
        str(sig.get("role"))
        for sig in signatures
        if sig.get("kind") == "SIGN_OFF"
        and sig.get("superseded_at") is None
        and (
            current_revision is None
            or int(sig.get("revision", 0)) == int(current_revision)
        )
    }
    return tuple(role for role in dict.fromkeys(required_signoffs) if role not in present)


def assert_veto_clear(signatures: Iterable[Mapping[str, Any]]) -> None:
    if vetoes(signatures):
        raise ProposalStateError("提案已被质量否决（VETO），任何特采都必须重提")


def assert_can_approve(
    owner_role: str,
    required_signoffs: Sequence[str],
    signatures: Sequence[Mapping[str, Any]],
    *,
    actor_role: str,
    current_revision: int | None = None,
) -> None:
    """approve 的前置：owner 身份、无否决、强制会签齐（且会签来自当前修订）。"""
    if actor_role != owner_role:
        raise ProposalStateError(f"只有 owner 角色 {owner_role} 能批准，收到 {actor_role}")
    if actor_role not in ROLES_ALLOWED_TO_APPROVE:
        raise ProposalStateError(f"角色 {actor_role} 不允许批准（质量角色只能会签或否决）")
    assert_veto_clear(signatures)
    missing = missing_signoffs(
        required_signoffs, signatures, current_revision=current_revision
    )
    if missing:
        raise ProposalStateError("强制会签未齐: " + ",".join(missing))


def assert_new_signature(
    proposal: Mapping[str, Any],
    signatures: Sequence[Mapping[str, Any]],
    *,
    kind: str,
    role: str,
    actor_id: str,
    revision: int,
    option_id: str | None,
    reason_code: str | None,
) -> None:
    """签章入口的确定性校验（DB 约束之外，先给出可读错误）。"""
    if kind not in SIGNATURE_KINDS:
        raise ProposalError(f"未知签章类型: {kind}")
    if role not in APPROVAL_ROLES:
        raise ProposalError(f"未登记的角色: {role}")
    assert_key_limits(proposal_id=str(proposal.get("proposal_id", "")), actor_id=actor_id, option_id=option_id)
    if proposal.get("state") in TERMINAL_STATES:
        raise ProposalStateError(f"提案已终结（{proposal.get('state')}），不能再签章")
    if proposal.get("state") == EXECUTING:
        # 执行已开始：只剩执行终态，不允许跳回 REJECTED/VETOED，也不再接受会签。
        raise ProposalStateError("提案已进入 EXECUTING，不能再落新签章")
    if int(revision) != int(proposal.get("current_revision", 0)):
        raise ProposalStateError(
            f"只能对当前修订签章：当前 {proposal.get('current_revision')}，收到 {revision}"
        )
    if kind in APPROVAL_KINDS:
        if option_id is None:
            raise ProposalError("APPROVE_* 必须带 option_id")
        if role not in ROLES_ALLOWED_TO_APPROVE or role != proposal.get("owner_role"):
            raise ProposalStateError("APPROVE_* 只能由该提案的 owner 角色落章")
    if kind in {"REJECT", "VETO"} and reason_code is None:
        raise ProposalError(f"{kind} 必须带 reason_code")
    if kind == "VETO" and role != "s2_qa":
        raise ProposalStateError("只有 s2_qa 有质量否决权")
    if any(
        sig.get("kind") == kind
        and sig.get("role") == role
        and sig.get("actor_id") == actor_id
        and int(sig.get("revision", 0)) == int(revision)
        for sig in signatures
    ):
        # 幂等重放由 DB 唯一键兜底，这里不报错，交给 sign() 回读既有行。
        return


def assert_live_ready(
    proposal: Mapping[str, Any],
    evidence_items: Sequence[Mapping[str, Any]],
    *,
    now: datetime | None = None,
) -> None:
    """Q4 + Q5 的 live 门禁；不过就抛 `LiveNotAllowed`（不要静默降级成 shadow）。"""
    reasons = [blocker["code"] for blocker in live_blockers(proposal, evidence_items, now=now)]
    if reasons:
        raise LiveNotAllowed(reasons)


def live_blockers(
    proposal: Mapping[str, Any],
    evidence_items: Sequence[Mapping[str, Any]],
    *,
    signatures: Sequence[Mapping[str, Any]] = (),
    budget_admission: str | None = None,
    budget_state: str | None = None,
    now: datetime | None = None,
) -> list[dict[str, Any]]:
    """把 live 放行的缺口算成结构化清单（`assert_live_ready` 是它的抛错版本）。

    只读、不抛错：闸门要能回答「还差什么」，而不是只丢一句拒绝。
    `budget_admission` / `budget_state` 由调用方从 V027 预算桶取，缺省表示本次不校验预算。
    """
    blockers: list[dict[str, Any]] = []

    def add(code: str, message: str) -> None:
        blockers.append({"code": code, "message": message})

    state = proposal.get("state")
    if state != APPROVED:
        add(f"STATE_NOT_APPROVED:{state}", f"提案当前状态是 {state}，只有 APPROVED 才可能放行")
    if signatures and vetoes(signatures):
        add("VETOED", "存在未撤销的质量否决，特采落点被硬阻断")
    # 会签缺口必须无视「有没有签过」都算：一张都没签时，全部会签角色都算缺。
    for role in missing_signoffs(
        proposal.get("required_signoffs") or (),
        signatures,
        current_revision=proposal.get("current_revision"),
    ):
        add(f"SIGNOFFS_MISSING:{role}", f"会签角色 {role} 尚未签署")
    if not proposal.get("manifest_id"):
        add("MANIFEST_MISSING", "提案未绑定证据 Manifest，执行路径不可回链")
    if not evidence_items:
        add("EVIDENCE_EMPTY", "证据清单为空")
    for index, item in enumerate(evidence_items):
        level = str(item.get("consistency", "UNVERIFIED"))
        if level not in LIVE_CONSISTENCY:
            add(f"EVIDENCE_UNVERIFIED:{index}", f"第 {index} 条证据的一致性档位是 {level}")
    expires_at = proposal.get("expires_at")
    if expires_at is not None and now is not None:
        moment = now if expires_at.tzinfo else now.replace(tzinfo=None)
        if moment > expires_at:
            add("EXPIRED", "提案已过期，需重新生成后再审批")
    if budget_admission is not None and budget_admission != "ALLOW":
        suffix = f"（桶档位 {budget_state}）" if budget_state else ""
        add(
            f"BUDGET_{budget_admission}{suffix}",
            f"当日预算入口为 {budget_admission}，不再放行新调用",
        )
    return blockers



def build_proposal(
    *,
    warehouse: str,
    scenario: str,
    action_code: str,
    owner_role: str,
    decision_unit_ids: Sequence[str],
    subject: Mapping[str, Any],
    at: datetime,
    snapshot_token: str,
    config_hash: str,
    manifest_id: str | None = None,
    required_signoffs: Sequence[str] = (),
    veto_roles: Sequence[str] = (),
    expires_at: datetime | None = None,
    owner_actor_id: str | None = None,
) -> dict[str, Any]:
    """构造一条待插入的提案行（不碰数据库；幂等键与提案号都在这里算好）。"""
    if scenario not in SCENARIOS:
        raise ProposalError(f"场景只能是 B/C: {scenario}")
    if action_code not in ACTION_CODES:
        raise ProposalError(f"未知动作码: {action_code}")
    if owner_role not in ROLES_ALLOWED_TO_APPROVE:
        raise ProposalError(f"owner 角色不能批准: {owner_role}")
    declared_roles = set(required_signoffs) | set(veto_roles)
    unknown = declared_roles - APPROVAL_ROLES
    if unknown:
        raise ProposalError(f"未登记的角色: {sorted(unknown)}")
    dedup = dedup_key(subject, at)
    proposal_id = proposal_id_for(warehouse, scenario, action_code, dedup)
    assert_key_limits(proposal_id=proposal_id, owner_actor_id=owner_actor_id)
    return {
        "proposal_id": proposal_id,
        "warehouse": warehouse,
        "scenario": scenario,
        "action_code": action_code,
        "state": PENDING_APPROVAL,
        "current_revision": 1,
        "selected_option_id": None,
        "selected_revision": None,
        "owner_role": owner_role,
        "owner_actor_id": owner_actor_id,
        "required_signoffs": list(dict.fromkeys(required_signoffs)),
        "veto_roles": list(dict.fromkeys(veto_roles)),
        "decision_unit_ids": list(decision_unit_ids),
        "dedup_key": dedup,
        "snapshot_token": snapshot_token,
        "manifest_id": manifest_id,
        "config_hash": config_hash,
        "approval_seq_next": 1,
        "expires_at": expires_at,
        "version": 1,
    }


def blocker_bucket(code: str) -> str:
    """把参数化缺口码折成可聚合的桶：``SIGNOFFS_MISSING:s1_ldr`` → ``SIGNOFFS_MISSING``。

    只折叠「冒号之后是实例参数」的族（会签角色、证据下标等）；``BUDGET_DEGRADE``
    这类本身已经是聚合码的原样保留。组合视图按桶计数，否则每个角色都会各占一列。
    预算缺口后面的「（桶档位 X）」只是展示后缀，同样折掉——档位不同不该拆成两个桶。
    """
    head = code.split(":", 1)[0]
    if head.startswith("BUDGET_") and "（" in head:
        head = head.split("（", 1)[0]
    return head
