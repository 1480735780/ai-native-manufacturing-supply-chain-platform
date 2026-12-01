"""S1 卡片 23 边状态机：纯函数守卫、目标解析与计时副作用。"""

from __future__ import annotations

import hashlib
import json
from dataclasses import asdict, dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Mapping

REJECT_CATEGORIES = frozenset({"DATA_ERROR", "RULE_ERROR", "SITE_SPECIAL", "MODEL_ERROR"})
TERMINAL_STATES = frozenset(
    {"CLOSED_EXITED", "CLOSED_MANUAL", "CLOSED_CLEARED", "CLOSED_HEALED"}
)


class StateMachineError(ValueError):
    """状态机输入、守卫或迁移非法。"""


class TransitionConflict(StateMachineError):
    """CAS 版本、源状态或执行状态竞争失败。"""


class IdempotencyConflict(StateMachineError):
    """同一幂等令牌被用于不同请求。"""


@dataclass(frozen=True)
class Actor:
    type: str
    user_id: str | None
    role: str


@dataclass(frozen=True)
class TransitionContext:
    now: datetime
    reject_category: str | None = None
    causes: tuple[str, ...] = ()
    note: str | None = None
    observation_eligible: bool = False
    pending_threshold_met: bool = False
    exit_condition_met: bool = False
    threshold_met: bool = False
    cooldown_active: bool = False
    first_stage_minutes: int | None = None
    second_stage_minutes: int | None = None
    initial_escalate_at: datetime | None = None
    initial_fallback_at: datetime | None = None
    hard_rule_passed: bool = False
    anomaly_exists: bool = False
    anomaly_cleared: bool = False
    saga_retry_exhausted: bool = False
    sync_steps_succeeded: bool = False
    outbox_enqueued: bool = False
    compensation_complete: bool = False
    reconciled: bool = False
    metrics_recovered: bool = False
    post_execution_cooldown_until: datetime | None = None
    execution_id: str | None = None
    execution: Mapping[str, Any] | None = None
    undoable_until: datetime | None = None
    undo_risk_level: str | None = None
    undo_preconditions_met: bool = False
    relapse_owner_role: str | None = None


@dataclass(frozen=True)
class TransitionRule:
    number: int
    sources: tuple[str | None, ...]
    targets: tuple[str, ...]
    actors: tuple[str, ...]


@dataclass(frozen=True)
class ResolvedTransition:
    rule_no: int
    target_state: str
    side_effects: dict[str, Any]
    reject_category: str | None
    causes: tuple[str, ...]
    note: str | None
    execution_id: str | None
    execution_status: str | None
    expected_execution_statuses: tuple[str, ...]


RULES = (
    TransitionRule(1, (None,), ("OBSERVING",), ("slow_tick",)),
    TransitionRule(2, ("OBSERVING",), ("PENDING_ACTION",), ("slow_tick", "tick_engine")),
    TransitionRule(3, ("OBSERVING",), ("CLOSED_EXITED",), ("slow_tick",)),
    TransitionRule(4, (None,), ("PENDING_ACTION",), ("tick_engine",)),
    TransitionRule(5, ("PENDING_ACTION",), ("ESCALATED",), ("timeout_watcher",)),
    TransitionRule(6, ("ESCALATED",), ("PENDING_ACTION",), ("s1_sup", "ckjl", "gly")),
    TransitionRule(7, ("ESCALATED",), ("FALLBACK_TRIGGERED",), ("timeout_watcher",)),
    TransitionRule(8, ("FALLBACK_TRIGGERED",), ("PENDING_ACTION",), ("ckjl", "gly")),
    TransitionRule(9, ("FALLBACK_TRIGGERED",), ("CLOSED_MANUAL",), ("ckjl", "gly")),
    TransitionRule(10, ("PENDING_ACTION", "ESCALATED"), ("REJECTED_COOLDOWN",), ("primary",)),
    TransitionRule(11, ("REJECTED_COOLDOWN",), ("PENDING_ACTION",), ("tick_engine",)),
    TransitionRule(12, ("REJECTED_COOLDOWN",), ("CLOSED_CLEARED",), ("tick_engine",)),
    TransitionRule(13, ("PENDING_ACTION", "ESCALATED"), ("CLAIMED",), ("s1_ldr",)),
    TransitionRule(14, ("CLAIMED",), ("ESCALATED",), ("timeout_watcher",)),
    TransitionRule(15, ("CLAIMED",), ("VERIFYING",), ("s1_ldr",)),
    TransitionRule(
        16, ("PENDING_ACTION", "ESCALATED"), ("EXECUTING",),
        ("primary", "auto_action_executor"),
    ),
    TransitionRule(17, ("EXECUTING",), ("PARTIAL_FAILED",), ("saga_runner",)),
    TransitionRule(
        18, ("EXECUTING", "PARTIAL_FAILED"), ("VERIFYING",),
        ("saga_runner", "s1_sup", "ckjl"),
    ),
    TransitionRule(
        19, ("PARTIAL_FAILED",), ("PENDING_ACTION",), ("s1_sup", "ckjl", "reconciler"),
    ),
    TransitionRule(20, ("VERIFYING",), ("CLOSED_HEALED",), ("verifier",)),
    TransitionRule(21, ("VERIFYING",), ("ESCALATED_RELAPSE",), ("verifier",)),
    TransitionRule(22, ("ESCALATED_RELAPSE",), ("PENDING_ACTION", "CLOSED_MANUAL"), ("s1_sup", "ckjl")),
    TransitionRule(23, ("VERIFYING", "CLOSED_HEALED"), ("PENDING_ACTION", "CLOSED_MANUAL"), ("primary",)),
)
RULES_BY_NUMBER = {rule.number: rule for rule in RULES}


def utc_now(value: datetime) -> datetime:
    if value.tzinfo is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _deadline(card: Mapping[str, Any], key: str) -> datetime | None:
    value = card.get(key)
    if value is None:
        return None
    if isinstance(value, str):
        value = datetime.fromisoformat(value.replace("Z", "+00:00"))
    return utc_now(value)


def _human(actor: Actor) -> bool:
    return actor.type == "user" and bool(actor.role)


def _primary(card: Mapping[str, Any], actor: Actor) -> bool:
    return _human(actor) and actor.role in {
        str(card.get("origin_role") or ""),
        str(card.get("current_owner_role") or ""),
    }


def _minutes(value: int | None, field_name: str) -> int:
    if not isinstance(value, int) or value <= 0:
        raise StateMachineError(f"{field_name} 必须是正整数")
    return value


def resolve_transition(
    card: Mapping[str, Any],
    *,
    rule_no: int,
    actor: Actor,
    context: TransitionContext,
    target_state: str | None = None,
) -> ResolvedTransition:
    rule = RULES_BY_NUMBER.get(rule_no)
    if rule is None:
        raise StateMachineError(f"未知状态迁移规则：{rule_no}")
    now = utc_now(context.now)
    source = card.get("state")
    if source not in rule.sources:
        raise TransitionConflict(f"规则 {rule_no} 不接受源状态 {source}")
    if target_state is None:
        if len(rule.targets) != 1:
            raise StateMachineError(f"规则 {rule_no} 必须显式选择目标状态")
        target = rule.targets[0]
    elif target_state in rule.targets:
        target = target_state
    else:
        raise StateMachineError(f"规则 {rule_no} 不接受目标状态 {target_state}")

    effects: dict[str, Any] = {}
    execution_id = context.execution_id
    execution_status: str | None = None
    expected_statuses: tuple[str, ...] = ()

    if rule_no in (1, 4):
        if not _system(actor, rule.actors):
            raise StateMachineError(f"规则 {rule_no} 的 actor 非法")
    elif rule_no in (2, 3, 5, 7, 11, 12, 14, 17, 20, 21):
        if not _system(actor, rule.actors):
            raise StateMachineError(f"规则 {rule_no} 的 actor 非法")
    elif rule_no in (6, 8, 9, 13, 15, 22):
        if not _human(actor) or actor.role not in rule.actors:
            raise StateMachineError(f"规则 {rule_no} 的 actor 非法")
    elif rule_no == 10:
        if not _primary(card, actor):
            raise StateMachineError("规则 10 仅允许主责角色驳回")
    elif rule_no == 16:
        if not (_primary(card, actor) or _service(actor, "auto_action_executor")):
            raise StateMachineError("规则 16 的 actor 非法")
    elif rule_no == 18:
        if not (_system(actor, "saga_runner") or (_human(actor) and actor.role in {"s1_sup", "ckjl"})):
            raise StateMachineError("规则 18 的 actor 非法")
    elif rule_no == 19:
        if not (_system(actor, "reconciler") or (_human(actor) and actor.role in {"s1_sup", "ckjl"})):
            raise StateMachineError("规则 19 的 actor 非法")
    elif rule_no == 23:
        if not _primary(card, actor):
            raise StateMachineError("规则 23 仅允许主责角色撤销")

    if rule_no == 1:
        if not context.observation_eligible:
            raise TransitionConflict("规则 1 要求早期效期或低紧迫观察条件")
    elif rule_no == 2:
        if not context.pending_threshold_met:
            raise TransitionConflict("规则 2 要求跨入清货窗或风险恶化")
        first = _minutes(context.first_stage_minutes, "first_stage_minutes")
        second = _minutes(context.second_stage_minutes, "second_stage_minutes")
        effects["escalate_at"] = now + timedelta(minutes=first)
        effects["fallback_at"] = now + timedelta(minutes=first + second)
        effects["escalation_level"] = 0
    elif rule_no == 3:
        if not context.exit_condition_met:
            raise TransitionConflict("规则 3 要求自然售罄或清货窗关闭")
    elif rule_no == 4:
        if not context.threshold_met or not context.hard_rule_passed or context.cooldown_active:
            raise TransitionConflict("规则 4 要求命中阈值、通过硬规则且不在冷却期")
        if context.initial_escalate_at is not None:
            effects["escalate_at"] = utc_now(context.initial_escalate_at)
        else:
            first = _minutes(context.first_stage_minutes, "first_stage_minutes")
            effects["escalate_at"] = now + timedelta(minutes=first)
        if context.initial_fallback_at is not None:
            effects["fallback_at"] = utc_now(context.initial_fallback_at)
        else:
            second = _minutes(context.second_stage_minutes, "second_stage_minutes")
            first_minutes = int((effects["escalate_at"] - now).total_seconds() // 60)
            effects["fallback_at"] = now + timedelta(minutes=first_minutes + second)
        effects["escalation_level"] = 0
    elif rule_no == 5:
        if int(card.get("escalation_level") or 0) != 0:
            raise TransitionConflict("规则 5 要求 escalation_level=0")
        escalate_at = _deadline(card, "escalate_at")
        if escalate_at is None or now < escalate_at:
            raise TransitionConflict("规则 5 的一阶段 SLA 未到期")
        effects.update(escalation_level=1, current_owner_role="s1_sup", escalate_at=None, claim_deadline_at=None)
    elif rule_no == 6:
        if int(card.get("escalation_level") or 0) != 1:
            raise TransitionConflict("规则 6 要求 escalation_level=1，禁止降级接管")
        second = _minutes(context.second_stage_minutes, "second_stage_minutes")
        effects.update(
            current_owner_role=actor.role,
            current_owner_user_id=actor.user_id,
            escalation_level=1,
            escalate_at=None,
            fallback_at=now + timedelta(minutes=second),
            claim_deadline_at=None,
        )
    elif rule_no == 7:
        if int(card.get("escalation_level") or 0) != 1:
            raise TransitionConflict("规则 7 要求 escalation_level=1")
        fallback_at = _deadline(card, "fallback_at")
        if fallback_at is None or now < fallback_at:
            raise TransitionConflict("规则 7 的二阶段 SLA 未到期")
        effects["current_owner_role"] = "ckjl"
    elif rule_no == 8:
        effects.update(
            current_owner_role="ckjl",
            current_owner_user_id=actor.user_id,
            escalation_level=2,
            escalate_at=None,
            fallback_at=now + timedelta(minutes=30),
            claim_deadline_at=None,
        )
    elif rule_no in (9, 22):
        if target == "CLOSED_MANUAL":
            if not context.note or not context.note.strip():
                raise StateMachineError(f"规则 {rule_no} 人工结案必须填写 note")
            effects["note"] = context.note.strip()
        else:
            effects.update(
                current_owner_role="ckjl" if rule_no == 8 else actor.role,
                current_owner_user_id=actor.user_id,
                escalation_level=2,
                escalate_at=None,
                fallback_at=now + timedelta(minutes=30),
                claim_deadline_at=None,
            )
    elif rule_no == 10:
        if context.reject_category not in REJECT_CATEGORIES:
            raise StateMachineError("规则 10 必须选择四类驳回原因之一")
        effects.update(cooldown_until=now + timedelta(minutes=30), reject_category=context.reject_category)
    elif rule_no == 11:
        cooldown_until = _deadline(card, "cooldown_until")
        if cooldown_until is None or now < cooldown_until or not context.anomaly_exists:
            raise TransitionConflict("规则 11 要求冷却结束且异常仍存在")
        effects["cooldown_until"] = None
    elif rule_no == 12:
        if not context.anomaly_cleared:
            raise TransitionConflict("规则 12 要求异常已消解")
        effects["cooldown_until"] = None
    elif rule_no == 13:
        if card.get("card_type") != "STALL_LEADER":
            raise StateMachineError("规则 13 仅允许 STALL_LEADER")
        effects.update(
            current_owner_role="s1_ldr",
            current_owner_user_id=actor.user_id,
            claim_deadline_at=now + timedelta(minutes=30),
            escalate_at=None,
        )
    elif rule_no == 14:
        claim_deadline = _deadline(card, "claim_deadline_at")
        if claim_deadline is None or now < claim_deadline or context.causes:
            raise TransitionConflict("规则 14 要求认领超时且尚未上报根因")
        effects.update(
            current_owner_role="s1_sup",
            escalation_level=1,
            claim_deadline_at=None,
            escalate_at=None,
        )
    elif rule_no == 15:
        if not context.causes:
            raise StateMachineError("规则 15 必须上报根因")
        effects.update(verify_due_at=now + timedelta(minutes=20), claim_deadline_at=None)
    elif rule_no == 16:
        if not context.hard_rule_passed or card.get("evidence_complete") is not True:
            raise TransitionConflict("规则 16 要求硬规则通过且证据完整")
        if not context.execution or not context.execution.get("execution_id"):
            raise StateMachineError("规则 16 必须携带 execution 事实")
        execution_id = str(context.execution["execution_id"])
        execution_status = "RUNNING"
    elif rule_no == 17:
        if not context.saga_retry_exhausted or not execution_id:
            raise StateMachineError("规则 17 要求同步步骤重试耗尽")
        execution_status = "PARTIAL_FAILED"
        expected_statuses = ("RUNNING",)
    elif rule_no == 18:
        if not context.sync_steps_succeeded or not context.outbox_enqueued or not execution_id:
            raise StateMachineError("规则 18 要求同步步成功且 Outbox 已入队")
        execution_status = "SUCCEEDED"
        expected_statuses = ("RUNNING", "PARTIAL_FAILED")
        effects["verify_due_at"] = now + timedelta(minutes=20)
        effects["cooldown_until"] = context.post_execution_cooldown_until
    elif rule_no == 19:
        if not context.compensation_complete or not context.reconciled or not execution_id:
            raise StateMachineError("规则 19 要求补偿完成且对账收敛")
        execution_status = "COMPENSATED"
        expected_statuses = ("PARTIAL_FAILED",)
    elif rule_no == 20:
        verify_due = _deadline(card, "verify_due_at")
        if verify_due is None or now < verify_due or not context.metrics_recovered:
            raise TransitionConflict("规则 20 要求回检到期且指标恢复")
        effects["verify_status"] = "PASSED"
    elif rule_no == 21:
        verify_due = _deadline(card, "verify_due_at")
        if verify_due is None or now < verify_due or context.metrics_recovered:
            raise TransitionConflict("规则 21 要求回检到期且指标未恢复")
        owner = context.relapse_owner_role or ("ckjl" if card.get("card_type") in {"STALL_LEADER", "STALL_SUP"} else "s1_sup")
        if owner not in {"s1_sup", "ckjl"}:
            raise StateMachineError("规则 21 的复发接管角色非法")
        effects.update(verify_status="FAILED", current_owner_role=owner)
    elif rule_no == 23:
        undoable_until = utc_now(context.undoable_until) if context.undoable_until else None
        if not execution_id or context.undo_risk_level != "R1_AUTO":
            raise StateMachineError("规则 23 仅允许 R1_AUTO 执行撤销")
        if undoable_until is None or now > undoable_until or not context.undo_preconditions_met:
            raise TransitionConflict("规则 23 的撤销时间窗或前置条件不满足")
        execution_status = "UNDONE"
        expected_statuses = ("SUCCEEDED",)
        effects["verify_status"] = "UNDONE"

    return ResolvedTransition(
        rule_no=rule_no,
        target_state=target,
        side_effects=effects,
        reject_category=context.reject_category if rule_no == 10 else None,
        causes=context.causes,
        note=context.note,
        execution_id=execution_id,
        execution_status=execution_status,
        expected_execution_statuses=expected_statuses,
    )


def _system(actor: Actor, roles: tuple[str, ...]) -> bool:
    return actor.type in {"system", "service"} and actor.role in roles


def _service(actor: Actor, role: str) -> bool:
    return actor.type == "service" and actor.role == role


def _json_default(value: Any) -> Any:
    if isinstance(value, datetime):
        return utc_now(value).isoformat()
    raise TypeError(f"无法序列化 {type(value).__name__}")


def request_hash(payload: Mapping[str, Any]) -> str:
    data = dict(payload)
    if isinstance(data.get("actor"), Actor):
        data["actor"] = asdict(data["actor"])
    context = data.get("context")
    if isinstance(context, TransitionContext):
        stable_context = asdict(context)
        stable_context.pop("now", None)
        data["context"] = stable_context
    text = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":"), default=_json_default)
    return hashlib.sha256(text.encode("utf-8")).hexdigest()
