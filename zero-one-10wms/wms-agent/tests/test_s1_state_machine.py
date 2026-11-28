from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from app.s1.state_machine import (
    Actor,
    StateMachineError,
    TransitionConflict,
    TransitionContext,
    request_hash,
    resolve_transition,
)

NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)
SYSTEM = Actor("system", None, "tick_engine")


def card(state: str | None, **overrides):
    value = {
        "state": state,
        "card_type": "STALL_LEADER",
        "origin_role": "s1_ldr",
        "current_owner_role": "s1_ldr",
        "escalation_level": 0,
        "evidence_complete": False,
    }
    value.update(overrides)
    return value


@pytest.mark.parametrize(
    "rule_no,state,actor,context,target,expected_effects",
    [
        (1, None, Actor("system", None, "slow_tick"), TransitionContext(NOW, observation_eligible=True), "OBSERVING", {}),
        (
            2, "OBSERVING", Actor("system", None, "slow_tick"),
            TransitionContext(NOW, pending_threshold_met=True, first_stage_minutes=10, second_stage_minutes=15),
            "PENDING_ACTION", {"escalation_level": 0},
        ),
        (3, "OBSERVING", Actor("system", None, "slow_tick"), TransitionContext(NOW, exit_condition_met=True), "CLOSED_EXITED", {}),
        (
            4, None, SYSTEM,
            TransitionContext(NOW, threshold_met=True, hard_rule_passed=True, first_stage_minutes=10, second_stage_minutes=15),
            "PENDING_ACTION", {"escalation_level": 0},
        ),
        (
            5, "PENDING_ACTION", Actor("system", None, "timeout_watcher"),
            TransitionContext(NOW), "ESCALATED", {"escalation_level": 1},
        ),
        (
            6, "ESCALATED", Actor("user", "u-1", "s1_sup"),
            TransitionContext(NOW, second_stage_minutes=15), "PENDING_ACTION",
            {"escalation_level": 1, "current_owner_role": "s1_sup"},
        ),
        (
            7, "ESCALATED", Actor("system", None, "timeout_watcher"),
            TransitionContext(NOW), "FALLBACK_TRIGGERED", {"current_owner_role": "ckjl"},
        ),
        (
            8, "FALLBACK_TRIGGERED", Actor("user", "u-2", "gly"),
            TransitionContext(NOW), "PENDING_ACTION",
            {"escalation_level": 2, "current_owner_role": "ckjl"},
        ),
        (
            9, "FALLBACK_TRIGGERED", Actor("user", "u-2", "ckjl"),
            TransitionContext(NOW, note="追责结案"), "CLOSED_MANUAL", {"note": "追责结案"},
        ),
        (
            10, "PENDING_ACTION", Actor("user", "u-3", "s1_ldr"),
            TransitionContext(NOW, reject_category="DATA_ERROR"), "REJECTED_COOLDOWN",
            {"reject_category": "DATA_ERROR"},
        ),
        (
            11, "REJECTED_COOLDOWN", SYSTEM, TransitionContext(NOW, anomaly_exists=True),
            "PENDING_ACTION", {"cooldown_until": None},
        ),
        (
            12, "REJECTED_COOLDOWN", SYSTEM, TransitionContext(NOW, anomaly_cleared=True),
            "CLOSED_CLEARED", {"cooldown_until": None},
        ),
        (
            13, "PENDING_ACTION", Actor("user", "u-4", "s1_ldr"),
            TransitionContext(NOW), "CLAIMED", {"current_owner_role": "s1_ldr"},
        ),
        (
            14, "CLAIMED", Actor("system", None, "timeout_watcher"),
            TransitionContext(NOW), "ESCALATED", {"escalation_level": 1},
        ),
        (
            15, "CLAIMED", Actor("user", "u-4", "s1_ldr"),
            TransitionContext(NOW, causes=("设备离线",)), "VERIFYING", {},
        ),
        (
            16, "PENDING_ACTION", Actor("user", "u-5", "s1_ldr"),
            TransitionContext(
                NOW, hard_rule_passed=True,
                execution={"execution_id": "exec-1", "action_code": "CHECK_BATCH"},
            ),
            "EXECUTING", {},
        ),
        (
            17, "EXECUTING", Actor("system", None, "saga_runner"),
            TransitionContext(NOW, saga_retry_exhausted=True, execution_id="exec-1"),
            "PARTIAL_FAILED", {},
        ),
        (
            18, "EXECUTING", Actor("system", None, "saga_runner"),
            TransitionContext(NOW, sync_steps_succeeded=True, outbox_enqueued=True, execution_id="exec-1"),
            "VERIFYING", {},
        ),
        (
            19, "PARTIAL_FAILED", Actor("system", None, "reconciler"),
            TransitionContext(NOW, compensation_complete=True, reconciled=True, execution_id="exec-1"),
            "PENDING_ACTION", {},
        ),
        (
            20, "VERIFYING", Actor("system", None, "verifier"),
            TransitionContext(NOW, metrics_recovered=True), "CLOSED_HEALED", {"verify_status": "PASSED"},
        ),
        (
            21, "VERIFYING", Actor("system", None, "verifier"),
            TransitionContext(NOW, metrics_recovered=False), "ESCALATED_RELAPSE", {"verify_status": "FAILED"},
        ),
        (
            22, "ESCALATED_RELAPSE", Actor("user", "u-6", "ckjl"),
            TransitionContext(NOW), "PENDING_ACTION", {"escalation_level": 2},
        ),
        (
            23, "VERIFYING", Actor("user", "u-4", "s1_ldr"),
            TransitionContext(
                NOW, execution_id="exec-1", undo_risk_level="R1_AUTO",
                undoable_until=NOW + timedelta(minutes=5), undo_preconditions_met=True,
            ),
            "PENDING_ACTION", {"verify_status": "UNDONE"},
        ),
    ],
)
def test_all_23_rules_resolve(rule_no, state, actor, context, target, expected_effects) -> None:
    source = card(state)
    if rule_no in (2, 4):
        pass
    elif rule_no == 5:
        source["escalate_at"] = NOW - timedelta(seconds=1)
    elif rule_no == 6:
        source["escalation_level"] = 1
    elif rule_no == 7:
        source.update(escalation_level=1, fallback_at=NOW - timedelta(seconds=1))
    elif rule_no == 11:
        source["cooldown_until"] = NOW - timedelta(seconds=1)
    elif rule_no == 14:
        source["claim_deadline_at"] = NOW - timedelta(seconds=1)
    elif rule_no in (20, 21):
        source["verify_due_at"] = NOW - timedelta(seconds=1)
    elif rule_no == 16:
        source["evidence_complete"] = True

    resolved = resolve_transition(source, rule_no=rule_no, actor=actor, context=context, target_state=target)
    assert resolved.rule_no == rule_no
    assert resolved.target_state == target
    for key, value in expected_effects.items():
        assert resolved.side_effects[key] == value


def test_takeover_timers_reset_without_downgrading_escalation_level() -> None:
    escalated = resolve_transition(
        card("ESCALATED", escalation_level=1),
        rule_no=6,
        actor=Actor("user", "u-1", "s1_sup"),
        context=TransitionContext(NOW, second_stage_minutes=15),
    )
    assert escalated.side_effects["escalation_level"] == 1
    assert escalated.side_effects["escalate_at"] is None
    assert escalated.side_effects["fallback_at"] == NOW + timedelta(minutes=15)

    managed = resolve_transition(
        card("FALLBACK_TRIGGERED", escalation_level=1),
        rule_no=8,
        actor=Actor("user", "u-2", "gly"),
        context=TransitionContext(NOW),
    )
    assert managed.side_effects["escalation_level"] == 2
    assert managed.side_effects["fallback_at"] == NOW + timedelta(minutes=30)


def test_rule_22_manual_close_requires_note() -> None:
    with pytest.raises(StateMachineError, match="note"):
        resolve_transition(
            card("ESCALATED_RELAPSE"),
            rule_no=22,
            actor=Actor("user", "u-6", "ckjl"),
            context=TransitionContext(NOW),
            target_state="CLOSED_MANUAL",
        )


def test_rule_13_accepts_escalated_and_preserves_fallback_deadline() -> None:
    fallback_at = NOW + timedelta(hours=2)
    resolved = resolve_transition(
        card("ESCALATED", escalation_level=1, fallback_at=fallback_at),
        rule_no=13,
        actor=Actor("user", "u-4", "s1_ldr"),
        context=TransitionContext(NOW),
    )
    assert resolved.target_state == "CLAIMED"
    assert "fallback_at" not in resolved.side_effects


def test_claim_timeout_keeps_second_stage_fallback_alive() -> None:
    fallback_at = NOW + timedelta(minutes=40)
    claimed = resolve_transition(
        card("PENDING_ACTION", fallback_at=fallback_at),
        rule_no=13,
        actor=Actor("user", "u-4", "s1_ldr"),
        context=TransitionContext(NOW),
    )
    assert claimed.target_state == "CLAIMED"
    claimed_card = card("CLAIMED", fallback_at=fallback_at, claim_deadline_at=NOW + timedelta(minutes=30))
    escalated = resolve_transition(
        claimed_card,
        rule_no=14,
        actor=Actor("system", None, "timeout_watcher"),
        context=TransitionContext(NOW + timedelta(minutes=31)),
    )
    assert "fallback_at" not in escalated.side_effects
    fallback = resolve_transition(
        card("ESCALATED", escalation_level=1, fallback_at=fallback_at),
        rule_no=7,
        actor=Actor("system", None, "timeout_watcher"),
        context=TransitionContext(NOW + timedelta(minutes=41)),
    )
    assert fallback.target_state == "FALLBACK_TRIGGERED"


def test_rule_6_takeover_never_downgrades_management_level() -> None:
    with pytest.raises(TransitionConflict, match="禁止降级"):
        resolve_transition(
            card("ESCALATED", escalation_level=2),
            rule_no=6,
            actor=Actor("user", "u-1", "s1_sup"),
            context=TransitionContext(NOW, second_stage_minutes=15),
        )


@pytest.mark.parametrize(
    "rule_no,state,actor,context,error",
    [
        (999, "PENDING_ACTION", SYSTEM, TransitionContext(NOW), StateMachineError),
        (1, None, Actor("system", None, "slow_tick"), TransitionContext(NOW), TransitionConflict),
        (2, "OBSERVING", Actor("system", None, "slow_tick"), TransitionContext(NOW, first_stage_minutes=10, second_stage_minutes=15), TransitionConflict),
        (3, "OBSERVING", Actor("system", None, "slow_tick"), TransitionContext(NOW), TransitionConflict),
        (4, None, SYSTEM, TransitionContext(NOW, threshold_met=True, first_stage_minutes=10, second_stage_minutes=15), TransitionConflict),
        (5, "CLAIMED", Actor("system", None, "timeout_watcher"), TransitionContext(NOW), TransitionConflict),
        (5, "PENDING_ACTION", Actor("system", None, "timeout_watcher"), TransitionContext(NOW), TransitionConflict),
        (7, "ESCALATED", Actor("system", None, "timeout_watcher"), TransitionContext(NOW), TransitionConflict),
        (10, "PENDING_ACTION", Actor("user", "u-3", "s1_ldr"), TransitionContext(NOW), StateMachineError),
        (13, "PENDING_ACTION", Actor("user", "u-4", "s1_sup"), TransitionContext(NOW), StateMachineError),
        (16, "PENDING_ACTION", Actor("user", "u-5", "s1_ldr"), TransitionContext(NOW), TransitionConflict),
        (
            23, "VERIFYING", Actor("user", "u-4", "s1_ldr"),
            TransitionContext(NOW, execution_id="exec-1", undo_risk_level="R2_AUTO", undoable_until=NOW + timedelta(minutes=5)),
            StateMachineError,
        ),
    ],
)
def test_invalid_transitions_fail_closed(rule_no, state, actor, context, error) -> None:
    source = card(state)
    if rule_no == 5 and state == "PENDING_ACTION":
        source["escalate_at"] = NOW + timedelta(minutes=1)
    if rule_no == 7:
        source.update(escalation_level=1, fallback_at=NOW + timedelta(minutes=1))
    with pytest.raises(error):
        resolve_transition(source, rule_no=rule_no, actor=actor, context=context)


def test_idempotency_request_hash_ignores_clock_but_detects_semantic_change() -> None:
    actor = Actor("system", None, "timeout_watcher")
    first = request_hash(
        {"ruleNo": 5, "actor": actor, "context": TransitionContext(NOW), "targetState": "ESCALATED"}
    )
    later = request_hash(
        {"ruleNo": 5, "actor": actor, "context": TransitionContext(NOW + timedelta(seconds=30)), "targetState": "ESCALATED"}
    )
    changed = request_hash(
        {"ruleNo": 7, "actor": actor, "context": TransitionContext(NOW), "targetState": "ESCALATED"}
    )
    assert first == later
    assert first != changed
