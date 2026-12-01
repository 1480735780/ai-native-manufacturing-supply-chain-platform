"""把 F-021 的 tick 候选卡落库，并生成抽屉所需的稳定身份与证据。"""

from __future__ import annotations

import copy
import hashlib
import json
import uuid
from dataclasses import asdict, dataclass, is_dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Mapping

from app.s1 import axis4
from app.s1.repository import PostgresS1CardStore, SnapshotConflict
from app.s1.state_machine import Actor, TransitionContext
from app.s1.tick import (
    CAP_AXIS1,
    CAP_AXIS2,
    CAP_AXIS3,
    CARD_ECON_CUTOFF,
    CARD_STALL_IT_ESCALATE,
    CARD_STALL_LEADER,
    CARD_STALL_SUP,
    CARD_WIP_TRAFFIC_LIGHT,
    MODE_LIVE,
    CardCandidate,
    TickResult,
    TickSnapshot,
)

NAMESPACE = uuid.uuid5(uuid.NAMESPACE_URL, "zero-one-wms:s1")
SLA_MINUTES = {
    CARD_STALL_LEADER: (10, 15),
    CARD_STALL_SUP: (10, 10),
    CARD_STALL_IT_ESCALATE: (10, 10),
    CARD_ECON_CUTOFF: (10, 5),
    "ORDER_SPLIT": (15, 15),
    "CS_NOTIFY": (15, 15),
    "ECON_GRAY": (30, 30),
    "LOW_TRUST_CHECK": (240, 240),
    "CLEARANCE_PROPOSAL": (1440, 1440),
}
KNOWN_CARD_TYPES = frozenset(SLA_MINUTES) | {"TTL_NOTICE"}
AXIS4_CARD_TYPES = frozenset({"TTL_NOTICE", "LOW_TRUST_CHECK", "CLEARANCE_PROPOSAL", "ECON_GRAY"})


class CardPersistenceError(RuntimeError):
    """候选卡落库失败。"""


@dataclass(frozen=True)
class HardRuleReport:
    passed: bool
    mode: str
    policy_hash: str
    reasons: tuple[str, ...]


class DryRunHardRuleGateway:
    """M1a dry-run 候选门；live 在完整八类红线实现前保持 fail-closed。"""

    def evaluate(self, candidate: CardCandidate, snapshot: TickSnapshot, *, policy_hash: str) -> HardRuleReport:
        reasons: list[str] = []
        notes: list[str] = []
        capability_key = {
            "AXIS1": CAP_AXIS1,
            "AXIS2": CAP_AXIS2,
            "AXIS3": CAP_AXIS3,
            "AXIS4": "axis4_expiry",
        }.get(candidate.axis)
        mode = snapshot.mode_of(capability_key) if capability_key else snapshot.badge()
        if mode == MODE_LIVE:
            reasons.append("live 硬规则网关尚未放行，拒绝生成可执行卡")
        if candidate.axis not in {"AXIS1", "AXIS2", "AXIS3"} and not (
            candidate.axis == "AXIS4" and candidate.card_type in AXIS4_CARD_TYPES
        ):
            reasons.append("未知轴")
        if candidate.card_type != CARD_WIP_TRAFFIC_LIGHT and candidate.card_type not in KNOWN_CARD_TYPES:
            reasons.append("未知卡片类型")
        if candidate.card_type == "TTL_NOTICE":
            try:
                _ttl_expiry(candidate)
            except (TypeError, ValueError):
                reasons.append("TTL_NOTICE 缺少合法 expires_at")
        if candidate.card_type != CARD_WIP_TRAFFIC_LIGHT and not candidate.formula_trace:
            reasons.append("缺少算式溯源")
        if candidate.cold_start and candidate.executable:
            reasons.append("冷启动期不允许可执行卡")
        if candidate.decision_mode and candidate.executable:
            # 影子卡只出建议：带影子标记却可执行 = 绕过 M1b 的只读约束，物理拒绝。
            reasons.append(f"影子卡（{candidate.decision_mode}）不允许可执行")
        if candidate.r2_degraded:
            notes.append("双阻尼降级为 R2，仅允许人工确认")
        return HardRuleReport(not reasons, mode, policy_hash, tuple(reasons + notes))


@dataclass(frozen=True)
class PersistedCard:
    candidate: CardCandidate
    card: dict[str, Any]
    event: dict[str, Any]
    created: bool


@dataclass(frozen=True)
class PersistTickResult:
    snapshot: dict[str, Any]
    cards: tuple[PersistedCard, ...]
    blocked: tuple[CardCandidate, ...]
    warnings: tuple[str, ...]


def _utc(value: datetime) -> datetime:
    if value.tzinfo is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _json_default(value: Any) -> Any:
    if isinstance(value, datetime):
        return _utc(value).isoformat()
    if is_dataclass(value):
        return asdict(value)
    raise TypeError(f"无法序列化 {type(value).__name__}")


def _canonical_json(value: Any) -> str:
    return json.dumps(
        value,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        default=_json_default,
    )


def _sha256(value: Any) -> str:
    return hashlib.sha256(_canonical_json(value).encode("utf-8")).hexdigest()


def snapshot_id(snapshot: TickSnapshot) -> str:
    return uuid.uuid5(NAMESPACE, f"{snapshot.warehouse}|{_utc(snapshot.tick_at).isoformat()}").hex


def _scope_identity(scope: Mapping[str, Any]) -> dict[str, Any]:
    # 易变键不参与卡片身份：人数/调岗状态/观察窗会随拍变动；轴四的剩余天数与数量
    # 是随观测日变化的派生量，若参与身份会让同一批次每天重复建卡。
    volatile = {"headcount", "reassign_status", "observe_until", "remaining_days", "quantity"}
    identity = {key: copy.deepcopy(value) for key, value in scope.items() if key not in volatile}
    for key in ("at_risk_orders", "rescued", "conceded"):
        if key in identity and isinstance(identity[key], (list, tuple)):
            identity[key] = sorted(str(item) for item in identity[key])
    return identity


def candidate_fingerprint(candidate: CardCandidate, snapshot: TickSnapshot) -> str:
    return _sha256(
        {
            "warehouse": snapshot.warehouse,
            "axis": candidate.axis,
            "cardType": candidate.card_type,
            "policyVersion": snapshot.policy_version,
            "scope": _scope_identity(candidate.target_scope),
        }
    )


def candidate_card_id(candidate: CardCandidate, snapshot: TickSnapshot, fingerprint: str) -> str:
    return uuid.uuid5(NAMESPACE, f"{snapshot_id(snapshot)}|{fingerprint}").hex


def build_snapshot_row(snapshot: TickSnapshot) -> dict[str, Any]:
    tick_at = _utc(snapshot.tick_at)
    policy_snapshot = copy.deepcopy(snapshot.notes.get("policy_snapshot") or {"version": snapshot.policy_version})
    policy_hash = _sha256(policy_snapshot)
    return {
        "snapshot_id": snapshot_id(snapshot),
        "warehouse": snapshot.warehouse,
        "tick_at": tick_at,
        "wip_payload": copy.deepcopy(dict(snapshot.wip)),
        "operator_rates": {
            "base_rate_per_minute": snapshot.base_rate_per_minute,
            **copy.deepcopy(dict(snapshot.notes.get("operator_rates") or {})),
        },
        "in_flight_tasks": [asdict(task) for task in snapshot.in_flight],
        "slow_budget_hours": copy.deepcopy(dict(snapshot.notes.get("slow_budget_hours") or {})),
        "policy_version": snapshot.policy_version,
        "policy_hash": policy_hash,
        "policy_snapshot": policy_snapshot,
        "capability_snapshot": copy.deepcopy(dict(snapshot.capability)),
        "expires_at": tick_at + timedelta(days=7),
    }


def build_card_row(
    candidate: CardCandidate,
    snapshot: TickSnapshot,
    *,
    snapshot_row: Mapping[str, Any],
    fingerprint: str,
) -> dict[str, Any]:
    scope = candidate.target_scope
    return {
        "card_id": candidate_card_id(candidate, snapshot, fingerprint),
        "snapshot_id": snapshot_row["snapshot_id"],
        "snapshot_summary": {
            "tickAt": _utc(snapshot.tick_at).isoformat(),
            "policyVersion": snapshot.policy_version,
            "policyHash": snapshot_row["policy_hash"],
            "capability": copy.deepcopy(dict(snapshot.capability)),
            "wip": copy.deepcopy(dict(snapshot.wip)),
            "headcountByStage": copy.deepcopy(dict(snapshot.headcount_by_stage)),
            "inFlightCount": len(snapshot.in_flight),
        },
        "warehouse": snapshot.warehouse,
        "axis": candidate.axis,
        "card_type": candidate.card_type,
        "priority": candidate.priority,
        "risk_level": candidate.risk_level,
        "origin_role": candidate.owner_role,
        "current_owner_role": candidate.owner_role,
        "cus_code": scope.get("cus_code") or (
            snapshot.notes.get("cus_code") if candidate.owner_role in {"s1_ops", "s1_cs"} else None
        ),
        "team_code": scope.get("team_code") or (
            snapshot.notes.get("team_code") if candidate.owner_role == "s1_ldr" else None
        ),
        "fingerprint": fingerprint,
        "evidence_checklist": list(candidate.checklist),
        "evidence_complete": bool(candidate.checklist),
        "formula_trace": list(candidate.formula_trace),
        "plans": [_plan_payload(candidate)],
        "data_source_badge": candidate.data_source_badge,
        "timeout_fallback_action": _fallback_action(candidate),
    }


def _plan_payload(candidate: CardCandidate) -> dict[str, Any]:
    """卡片处置方案载荷。

    影子卡（M1b 轴四）必须显式带上决策模式与证据等级，并标明**不得作生产验收证据**——
    否则影子记录会被后续流程误当成生产结论。
    """
    plan: dict[str, Any] = {
        "planId": "candidate",
        "executable": bool(candidate.executable),
    }
    if candidate.decision_mode:
        plan["decisionMode"] = candidate.decision_mode
        plan["evidenceGrade"] = axis4.EVIDENCE_GRADE_DEV
        plan["productionEvidence"] = False
    return plan


def build_evidence(
    candidate: CardCandidate,
    snapshot: TickSnapshot,
    *,
    snapshot_row: Mapping[str, Any],
    report: HardRuleReport,
) -> list[dict[str, Any]]:
    captured_at = _utc(snapshot.tick_at)
    source_ref = str(snapshot_row["snapshot_id"])
    payloads = [
        ("snapshot", {"snapshot": json.loads(_canonical_json(snapshot_row))}),
        ("formula", {"lines": list(candidate.formula_trace)}),
        ("candidate", asdict(candidate)),
        ("hard_rule", asdict(report)),
    ]
    if candidate.checklist:
        payloads.append(("checklist", {"items": list(candidate.checklist)}))
    return [
        {
            "doc_id": f"{kind}-{source_ref}",
            "doc_kind": kind,
            "source_ref": source_ref,
            "payload": payload,
            "content_hash": _sha256(payload),
            "captured_at": captured_at,
        }
        for kind, payload in payloads
    ]


def _ttl_expiry(candidate: CardCandidate) -> datetime:
    raw = candidate.target_scope.get("expires_at")
    if not isinstance(raw, str):
        raise ValueError("TTL_NOTICE expires_at 必须是 ISO 时间")
    return _utc(datetime.fromisoformat(raw.replace("Z", "+00:00")))


def _fallback_action(candidate: CardCandidate) -> str | None:
    if candidate.decision_mode:
        # 影子卡一律人工兜底：TTL_RELEASE / TTL_PROMO_LOCK 等写动作属 M3，影子不得触发。
        return "MANUAL_ONLY"
    if candidate.card_type == CARD_STALL_IT_ESCALATE:
        return "IT_ESCALATE"
    if candidate.card_type == "TTL_NOTICE":
        return "TTL_RELEASE"
    if candidate.priority == "R3":
        return "MANUAL_ONLY"
    return None


class S1CardService:
    def __init__(self, store: PostgresS1CardStore, gateway: DryRunHardRuleGateway | None = None) -> None:
        self._store = store
        self._gateway = gateway or DryRunHardRuleGateway()

    async def persist_tick(self, result: TickResult) -> PersistTickResult:
        snapshot_row = build_snapshot_row(result.snapshot)
        try:
            saved_snapshot = await self._store.save_snapshot(snapshot_row)
        except SnapshotConflict as exc:
            raise CardPersistenceError(str(exc)) from exc
        persisted: list[PersistedCard] = []
        blocked: list[CardCandidate] = []
        warnings = list(result.warnings)
        for candidate in result.cards:
            fingerprint = candidate_fingerprint(candidate, result.snapshot)
            report = self._gateway.evaluate(
                candidate, result.snapshot, policy_hash=saved_snapshot["policy_hash"]
            )
            evidence = build_evidence(
                candidate, result.snapshot, snapshot_row=saved_snapshot, report=report
            )
            active = await self._store.find_active_card(result.snapshot.warehouse, fingerprint)
            if active is not None:
                await self._store.append_evidence(active["card_id"], evidence)
                persisted.append(PersistedCard(candidate, active, {"replayed": True}, False))
                continue
            if not report.passed:
                blocked.append(candidate)
                warnings.extend(report.reasons)
                continue
            rule_no = 1 if candidate.card_type == CARD_WIP_TRAFFIC_LIGHT else 4
            if rule_no == 1:
                context = TransitionContext(now=result.snapshot.tick_at, observation_eligible=True)
                actor = Actor("system", None, "slow_tick")
            else:
                if candidate.card_type == "TTL_NOTICE":
                    expiry = _ttl_expiry(candidate)
                    context = TransitionContext(
                        now=result.snapshot.tick_at,
                        threshold_met=True,
                        hard_rule_passed=True,
                        initial_escalate_at=expiry - timedelta(hours=24),
                        initial_fallback_at=expiry,
                    )
                else:
                    first, second = SLA_MINUTES[candidate.card_type]
                    context = TransitionContext(
                        now=result.snapshot.tick_at,
                        threshold_met=True,
                        hard_rule_passed=True,
                        first_stage_minutes=first,
                        second_stage_minutes=second,
                    )
                actor = Actor("system", None, "tick_engine")
            card_row = build_card_row(
                candidate,
                result.snapshot,
                snapshot_row=saved_snapshot,
                fingerprint=fingerprint,
            )
            token = f"tick:{saved_snapshot['snapshot_id']}:{fingerprint}"
            try:
                created = await self._store.create_card(
                    card_row,
                    rule_no=rule_no,
                    actor=actor,
                    context=context,
                    idempotency_token=token,
                    evidence=evidence,
                )
            except Exception as exc:
                constraint = getattr(getattr(exc, "diag", None), "constraint_name", None)
                if constraint != "uq_s1_active_card_fingerprint":
                    raise
                active = await self._store.find_active_card(result.snapshot.warehouse, fingerprint)
                if active is None:
                    raise
                await self._store.append_evidence(active["card_id"], evidence)
                persisted.append(PersistedCard(candidate, active, {"replayed": True}, False))
                continue
            persisted.append(PersistedCard(candidate, created.card, created.event, not created.replayed))
        return PersistTickResult(saved_snapshot, tuple(persisted), tuple(blocked), tuple(warnings))
