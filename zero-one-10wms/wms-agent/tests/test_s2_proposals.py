"""F-131 S2 提案纯函数层：哈希、幂等键、状态机、会签与 live 门禁（离线）。

这里只测确定性逻辑，不连 PG；落库行为在 `test_s2_proposals_pg.py`。
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any

import pytest

from app.s2.proposals import (
    blocker_bucket,
    APPROVAL_ROLES,
    DEDUP_BUCKET_SECONDS,
    LIVE_CONSISTENCY,
    ROLES_ALLOWED_TO_APPROVE,
    TERMINAL_STATES,
    LiveNotAllowed,
    ProposalError,
    ProposalKeyError,
    ProposalStateError,
    assert_can_approve,
    assert_key_limits,
    assert_live_ready,
    assert_new_signature,
    assert_transition,
    assert_veto_clear,
    live_blockers,
    build_proposal,
    can_transition,
    canonical_hash,
    canonical_json,
    dedup_key,
    effective_approval,
    missing_signoffs,
    precondition_hash,
    proposal_id_for,
    vetoes,
)

T0 = datetime(2026, 12, 3, 10, 0, tzinfo=timezone.utc)
HASH = "a" * 64
SUBJECT = {"warehouse": "W01", "bin_id": "B-01-02-03", "goods_id": "G-1", "qty": "12.000"}


def _sig(
    *,
    kind: str,
    role: str,
    actor_id: str = "user-1",
    seq: int = 1,
    revision: int = 1,
    option_id: str | None = "OPT-A",
    superseded: datetime | None = None,
    reason_code: str | None = None,
) -> dict[str, object]:
    return {
        "kind": kind,
        "role": role,
        "actor_id": actor_id,
        "approval_seq": seq,
        "revision": revision,
        "option_id": option_id,
        "superseded_at": superseded,
        "reason_code": reason_code,
    }


def _proposal(**overrides: object) -> dict[str, object]:
    payload: dict[str, object] = build_proposal(
        warehouse="W01",
        scenario="B",
        action_code="RELOCATE_THEN_PUTAWAY",
        owner_role="s1_ldr",
        decision_unit_ids=["u1", "u2"],
        subject=SUBJECT,
        at=T0,
        snapshot_token="snap-1",
        config_hash=HASH,
    )
    payload.update(overrides)
    return payload


# ---------- 规范化与哈希 ----------


def test_canonical_json_ignores_key_order_and_spacing() -> None:
    left = canonical_json({"b": 1, "a": {"y": 2, "x": [1, 2]}})
    right = canonical_json({"a": {"x": [1, 2], "y": 2}, "b": 1})
    assert left == right
    assert " " not in left


def test_canonical_json_renders_datetime_as_utc_z() -> None:
    moment = datetime(2026, 12, 3, 18, 0, tzinfo=timezone(timedelta(hours=8)))
    assert canonical_json({"at": moment}) == '{"at":"2026-12-03T10:00:00Z"}'


def test_canonical_hash_is_sha256_hex_and_sensitive() -> None:
    digest = canonical_hash({"a": 1})
    assert len(digest) == 64 and digest == digest.lower()
    assert canonical_hash({"a": 1}) == digest
    assert canonical_hash({"a": 2}) != digest


def test_precondition_hash_covers_base_and_target() -> None:
    base = {"bin_id": "B-01", "version": 3}
    target = {"bin_id": "B-02", "version": 4}
    combined = precondition_hash(base, target)
    assert len(combined) == 64
    assert combined == precondition_hash({"version": 3, "bin_id": "B-01"}, {"version": 4, "bin_id": "B-02"})
    assert combined != precondition_hash(base, {"bin_id": "B-03", "version": 4})
    assert combined != precondition_hash({"bin_id": "B-09", "version": 3}, target)


def test_precondition_hash_is_not_concatenation_of_halves() -> None:
    base = {"bin": "B-01"}
    target = {"bin": "B-02"}
    left = canonical_hash(base)
    right = canonical_hash(target)
    assert precondition_hash(base, target) != canonical_hash({"base": base, "target": target, "x": 1})
    assert precondition_hash(base, target) not in (left, right)


# ---------- 幂等键与提案号 ----------


def test_dedup_key_is_stable_inside_bucket_and_changes_after() -> None:
    same = dedup_key(SUBJECT, T0 + timedelta(seconds=DEDUP_BUCKET_SECONDS - 1))
    assert dedup_key(SUBJECT, T0) == same
    assert dedup_key(SUBJECT, T0 + timedelta(seconds=DEDUP_BUCKET_SECONDS)) != same


def test_dedup_key_depends_on_subject() -> None:
    other = dict(SUBJECT, bin_id="B-01-02-04")
    assert dedup_key(SUBJECT, T0) != dedup_key(other, T0)


def test_dedup_key_rejects_naive_or_empty_bucket() -> None:
    with pytest.raises(ProposalError):
        dedup_key(SUBJECT, datetime(2026, 12, 3, 10, 0))
    with pytest.raises(ProposalError):
        dedup_key(SUBJECT, T0, bucket_seconds=0)


def test_proposal_id_is_deterministic_bounded_hex() -> None:
    pid = proposal_id_for("W01", "B", "RELOCATE", "d" * 32)
    assert pid == proposal_id_for("W01", "B", "RELOCATE", "d" * 32)
    assert pid.startswith("p2-") and len(pid) <= 64
    assert proposal_id_for("W02", "B", "RELOCATE", "d" * 32) != pid


def test_assert_key_limits_accepts_short_and_rejects_long() -> None:
    assert_key_limits(proposal_id="p2-" + "a" * 40, actor_id="user-1", option_id=None)
    with pytest.raises(ProposalKeyError):
        assert_key_limits(proposal_id="p2-" + "a" * 80)


# ---------- 状态机 ----------


def test_state_machine_allows_only_declared_edges() -> None:
    assert can_transition("PENDING_APPROVAL", "APPROVED")
    assert can_transition("APPROVED", "EXECUTING")
    assert can_transition("PARTIALLY_EXECUTED", "EXECUTED")
    assert not can_transition("PENDING_APPROVAL", "EXECUTED")
    assert not can_transition("APPROVED", "PENDING_APPROVAL")
    for terminal in sorted(TERMINAL_STATES):
        assert not can_transition(terminal, "EXECUTING"), terminal


def test_assert_transition_reports_context() -> None:
    with pytest.raises(ProposalStateError) as excinfo:
        assert_transition("APPROVED", "REJECTED")
    assert "APPROVED" in str(excinfo.value) and "REJECTED" in str(excinfo.value)


# ---------- 会签 ----------


def test_effective_approval_takes_latest_live_seq() -> None:
    signatures = [
        _sig(kind="APPROVE_AS_IS", role="s1_ldr", seq=1, superseded=T0),
        _sig(kind="APPROVE_MODIFIED", role="s1_ldr", seq=2),
    ]
    approval = effective_approval(signatures)
    assert approval is not None and approval["approval_seq"] == 2


def test_effective_approval_ignores_signoffs_and_stale_rows() -> None:
    signatures = [
        _sig(kind="SIGN_OFF", role="s2_qa", seq=1),
        _sig(kind="APPROVE_AS_IS", role="s1_ldr", seq=2, superseded=T0),
    ]
    assert effective_approval(signatures) is None


def test_vetoes_detect_quality_veto() -> None:
    signatures = [_sig(kind="VETO", role="s2_qa", option_id=None, reason_code="QA_RISK")]
    assert len(vetoes(signatures)) == 1
    with pytest.raises(ProposalStateError):
        assert_veto_clear(signatures)


def test_missing_signoffs_dedupes_and_ignores_superseded() -> None:
    signatures = [
        _sig(kind="SIGN_OFF", role="s1_ldr", seq=1),
        _sig(kind="SIGN_OFF", role="s2_qa", seq=2, superseded=T0),
    ]
    assert missing_signoffs(["s1_ldr", "s2_qa"], signatures) == ("s2_qa",)
    assert missing_signoffs(["s1_ldr"], signatures) == ()


def test_can_approve_requires_owner_role_and_signoffs() -> None:
    signatures = [_sig(kind="SIGN_OFF", role="s2_qa", seq=1)]
    assert_can_approve("s1_ldr", ["s2_qa"], signatures, actor_role="s1_ldr")
    with pytest.raises(ProposalStateError):
        assert_can_approve("s1_ldr", ["s2_qa"], signatures, actor_role="s1_sup")
    with pytest.raises(ProposalStateError):
        assert_can_approve("s2_qa", [], signatures, actor_role="s2_qa")
    with pytest.raises(ProposalStateError):
        assert_can_approve("s1_ldr", ["s1_sup"], signatures, actor_role="s1_ldr")


def test_assert_new_signature_rejects_stale_revision_and_terminal_states() -> None:
    proposal = _proposal()
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            proposal, [], kind="SIGN_OFF", role="s2_qa", actor_id="qa-1", revision=2, option_id=None, reason_code=None
        )
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            dict(proposal, state="EXECUTED"),
            [],
            kind="SIGN_OFF",
            role="s2_qa",
            actor_id="qa-1",
            revision=1,
            option_id=None,
            reason_code=None,
        )


def test_assert_new_signature_rejects_executing_state() -> None:
    """执行已开始就只剩执行终态：不允许跳回 VETOED/REJECTED，也不再收会签。"""
    proposal = _proposal(state="EXECUTING")
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            proposal,
            [],
            kind="VETO",
            role="s2_qa",
            actor_id="qa-1",
            revision=1,
            option_id=None,
            reason_code="QA_RISK",
        )
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            proposal,
            [],
            kind="SIGN_OFF",
            role="s2_qa",
            actor_id="qa-1",
            revision=1,
            option_id=None,
            reason_code=None,
        )


def test_state_machine_allows_veto_after_approval() -> None:
    """APPROVED 仍可被质量否决（与 `_state_after_signature` 的 VETO 分支对齐）。"""
    assert can_transition("APPROVED", "VETOED")
    with pytest.raises(ProposalStateError):
        assert_transition("APPROVED", "REJECTED")


def test_missing_signoffs_ignores_earlier_revision() -> None:
    """追加修订后旧修订的会签不算数——否则「内容已改、会签还是上一版」。"""
    signatures = [
        _sig(kind="SIGN_OFF", role="s2_qa", seq=1, revision=1),
        _sig(kind="SIGN_OFF", role="s1_ldr", seq=2, revision=2),
    ]
    assert missing_signoffs(["s2_qa", "s1_ldr"], signatures, current_revision=2) == ("s2_qa",)
    assert missing_signoffs(["s2_qa", "s1_ldr"], signatures, current_revision=1) == ("s1_ldr",)
    assert missing_signoffs(["s2_qa"], signatures) == ()


def test_can_approve_requires_signoff_on_current_revision() -> None:
    signatures = [_sig(kind="SIGN_OFF", role="s2_qa", seq=1, revision=1)]
    with pytest.raises(ProposalStateError):
        assert_can_approve(
            "s1_ldr", ["s2_qa"], signatures, actor_role="s1_ldr", current_revision=2
        )


def test_assert_new_signature_rejects_approval_by_non_owner() -> None:
    proposal = _proposal(owner_role="s1_ldr")
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            proposal, [], kind="APPROVE_AS_IS", role="s1_sup", actor_id="s-1", revision=1, option_id="OPT-A", reason_code=None
        )
    with pytest.raises(ProposalError):
        assert_new_signature(
            proposal, [], kind="APPROVE_AS_IS", role="s1_ldr", actor_id="l-1", revision=1, option_id=None, reason_code=None
        )


def test_assert_new_signature_only_qa_may_veto() -> None:
    proposal = _proposal()
    with pytest.raises(ProposalStateError):
        assert_new_signature(
            proposal, [], kind="VETO", role="s1_sup", actor_id="s-1", revision=1, option_id=None, reason_code="QA_RISK"
        )
    with pytest.raises(ProposalError):
        assert_new_signature(
            proposal, [], kind="VETO", role="s2_qa", actor_id="q-1", revision=1, option_id=None, reason_code=None
        )
    assert_new_signature(
        proposal, [], kind="VETO", role="s2_qa", actor_id="q-1", revision=1, option_id=None, reason_code="QA_RISK"
    )


def test_assert_new_signature_rejects_unknown_role_and_kind() -> None:
    proposal = _proposal()
    with pytest.raises(ProposalError):
        assert_new_signature(
            proposal, [], kind="SIGN_OFF", role="ckjl_v2", actor_id="x", revision=1, option_id=None, reason_code=None
        )
    with pytest.raises(ProposalError):
        assert_new_signature(
            proposal, [], kind="SIGN", role="s1_ldr", actor_id="l-1", revision=1, option_id=None, reason_code=None
        )


def test_approval_role_sets_match_signed_contract() -> None:
    assert APPROVAL_ROLES == {"s1_ops", "s1_ldr", "s1_sup", "ckjl", "gly", "s2_qa"}
    assert ROLES_ALLOWED_TO_APPROVE == {"s1_ops", "s1_ldr", "s1_sup", "ckjl", "gly"}
    assert LIVE_CONSISTENCY == {"STRONG", "BOUNDED_STALE"}


# ---------- live 门禁 ----------


def _approved(**overrides: object) -> dict[str, object]:
    payload = _proposal(
        state="APPROVED",
        selected_option_id="OPT-A",
        selected_revision=1,
        manifest_id="m-1",
        expires_at=T0 + timedelta(hours=2),
    )
    payload.update(overrides)
    return payload


def test_live_ready_passes_for_approved_with_bound_evidence() -> None:
    assert_live_ready(_approved(), [{"consistency": "STRONG"}, {"consistency": "BOUNDED_STALE"}], now=T0)


def test_live_ready_rejects_unapproved_and_missing_manifest() -> None:
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_proposal(), [{"consistency": "STRONG"}], now=T0)
    reasons = excinfo.value.reasons
    assert any(reason.startswith("STATE_NOT_APPROVED") for reason in reasons)
    assert "MANIFEST_MISSING" in reasons
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_approved(manifest_id=None), [{"consistency": "STRONG"}], now=T0)
    assert "MANIFEST_MISSING" in excinfo.value.reasons


def test_live_ready_rejects_unverified_or_empty_evidence() -> None:
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_approved(), [{"consistency": "STRONG"}, {"consistency": "UNVERIFIED"}], now=T0)
    assert "EVIDENCE_UNVERIFIED:1" in excinfo.value.reasons
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_approved(), [], now=T0)
    assert "EVIDENCE_EMPTY" in excinfo.value.reasons


def test_live_ready_rejects_expired() -> None:
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_approved(), [{"consistency": "STRONG"}], now=T0 + timedelta(days=1))
    assert "EXPIRED" in excinfo.value.reasons


# ---------- 提案构造 ----------


def test_build_proposal_fills_defaults_and_ids() -> None:
    proposal = _proposal()
    assert proposal["state"] == "PENDING_APPROVAL"
    assert proposal["current_revision"] == 1
    assert proposal["approval_seq_next"] == 1
    assert proposal["version"] == 1
    assert proposal["proposal_id"].startswith("p2-")
    assert proposal["dedup_key"] == dedup_key(SUBJECT, T0)
    assert proposal["required_signoffs"] == [] and proposal["veto_roles"] == []


def test_build_proposal_validates_scenario_action_and_roles() -> None:
    with pytest.raises(ProposalError):
        build_proposal(
            warehouse="W01",
            scenario="A",
            action_code="RELOCATE_THEN_PUTAWAY",
            owner_role="s1_ldr",
            decision_unit_ids=["u1"],
            subject=SUBJECT,
            at=T0,
            snapshot_token="s",
            config_hash=HASH,
        )
    with pytest.raises(ProposalError):
        build_proposal(
            warehouse="W01",
            scenario="B",
            action_code="DELETE_EVERYTHING",
            owner_role="s1_ldr",
            decision_unit_ids=["u1"],
            subject=SUBJECT,
            at=T0,
            snapshot_token="s",
            config_hash=HASH,
        )
    with pytest.raises(ProposalError):
        build_proposal(
            warehouse="W01",
            scenario="B",
            action_code="RELOCATE_THEN_PUTAWAY",
            owner_role="s2_qa",
            decision_unit_ids=["u1"],
            subject=SUBJECT,
            at=T0,
            snapshot_token="s",
            config_hash=HASH,
        )
    with pytest.raises(ProposalError):
        build_proposal(
            warehouse="W01",
            scenario="B",
            action_code="RELOCATE_THEN_PUTAWAY",
            owner_role="s1_ldr",
            required_signoffs=["nobody"],
            decision_unit_ids=["u1"],
            subject=SUBJECT,
            at=T0,
            snapshot_token="s",
            config_hash=HASH,
        )


# ---------- live 放行预检（F-138） ----------


def _ready_proposal(**overrides: Any) -> dict[str, Any]:
    proposal: dict[str, Any] = {
        "proposal_id": "p2-abc",
        "state": "APPROVED",
        "current_revision": 1,
        "manifest_id": "m-1",
        "required_signoffs": [],
        "expires_at": None,
    }
    proposal.update(overrides)
    return proposal


def _strong_evidence(count: int = 1) -> list[dict[str, Any]]:
    return [{"kind": "java-read", "consistency": "STRONG"} for _ in range(count)]


def test_live_blockers_empty_when_everything_ready() -> None:
    assert live_blockers(_ready_proposal(), _strong_evidence()) == []


def test_live_blockers_names_state_and_manifest_and_evidence() -> None:
    blockers = live_blockers(
        _ready_proposal(state="PENDING_APPROVAL", manifest_id=None),
        [],
    )
    codes = [item["code"] for item in blockers]
    assert codes == ["STATE_NOT_APPROVED:PENDING_APPROVAL", "MANIFEST_MISSING", "EVIDENCE_EMPTY"]


def test_live_blockers_marks_unverified_evidence_by_index() -> None:
    items = [{"consistency": "STRONG"}, {"consistency": "UNVERIFIED"}, {"consistency": "BOUNDED_STALE"}]
    codes = [item["code"] for item in live_blockers(_ready_proposal(), items)]
    assert codes == ["EVIDENCE_UNVERIFIED:1"]


def test_live_blockers_reports_missing_signoffs_and_vetoes() -> None:
    signatures = [
        {"kind": "VETO", "role": "s2_qa", "superseded_at": None},
        {"kind": "SIGN_OFF", "role": "ckjl", "revision": 1, "superseded_at": None},
    ]
    blockers = live_blockers(
        _ready_proposal(state="VETOED", required_signoffs=("ckjl", "s1_ldr")),
        _strong_evidence(),
        signatures=signatures,
    )
    codes = [item["code"] for item in blockers]
    assert "VETOED" in codes
    assert "SIGNOFFS_MISSING:s1_ldr" in codes
    # ckjl 已签且未作废，不能再被算成缺签。
    assert "SIGNOFFS_MISSING:ckjl" not in codes


def test_live_blockers_respects_budget_admission() -> None:
    blockers = live_blockers(
        _ready_proposal(),
        _strong_evidence(),
        budget_admission="DEGRADE",
        budget_state="DEGRADE_C",
    )
    assert [item["code"] for item in blockers] == ["BUDGET_DEGRADE（桶档位 DEGRADE_C）"]


def test_assert_live_ready_still_raises_with_same_codes() -> None:
    with pytest.raises(LiveNotAllowed) as excinfo:
        assert_live_ready(_ready_proposal(manifest_id=None), [])
    assert "MANIFEST_MISSING" in excinfo.value.codes


def test_blocker_bucket_collapses_parameterised_codes():
    assert blocker_bucket("SIGNOFFS_MISSING:s1_ldr") == "SIGNOFFS_MISSING"
    assert blocker_bucket("EVIDENCE_UNVERIFIED:3") == "EVIDENCE_UNVERIFIED"
    assert blocker_bucket("STATE_NOT_APPROVED:PENDING_APPROVAL") == "STATE_NOT_APPROVED"


def test_blocker_bucket_keeps_aggregate_codes():
    assert blocker_bucket("MANIFEST_MISSING") == "MANIFEST_MISSING"
    assert blocker_bucket("BUDGET_DEGRADE") == "BUDGET_DEGRADE"


def test_blocker_bucket_strips_budget_tier_suffix():
    """预算缺口带展示后缀时仍要落回同一个桶，否则档位一变就拆成两个桶、没法聚合。"""
    assert blocker_bucket("BUDGET_DEGRADE（桶档位 DEGRADE_C）") == "BUDGET_DEGRADE"
    assert blocker_bucket("BUDGET_DEGRADE（桶档位 DEGRADED_RULE_ONLY）") == "BUDGET_DEGRADE"
