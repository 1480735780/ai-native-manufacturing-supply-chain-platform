"""F-131 S2 提案落库：V025 迁移、幂等重放、签章序号、部分唯一索引与版本守卫（真 PG）。

连真实测试库（`WMS_AGENT_TEST_DB_URL`，库名必须含 test）；建表只走版本化迁移 V025。
"""

from __future__ import annotations

import os
import uuid
from datetime import datetime, timedelta, timezone
from typing import Any

import psycopg
import pytest
from psycopg.rows import dict_row

from app.scan.migrations.runner import apply_migrations_sync
from app.s2.proposal_store import (
    PostgresS2ProposalStore,
    ProposalConflict,
    ProposalNotFound,
    ProposalStateError,
    S2ProposalStoreUnavailableError,
)
from app.s2.proposals import build_proposal, dedup_key, precondition_hash

WAREHOUSE = "F131"
HASH = "a" * 64
NOW = datetime(2026, 12, 3, 10, 0, tzinfo=timezone.utc)
SUBJECT = {"warehouse": WAREHOUSE, "bin_id": "B-01-02", "goods_id": "G-1", "qty": "12.000"}


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        # 未设置 DSN 属于「本机没有测试库」，跳过而不是失败：`init.sh --agent` 不注入该变量。
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库；未设置时跳过真 PG 用例")
    database = dsn.rsplit("/", 1)[-1] if dsn else ""
    if "test" not in database:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT to_regclass('wms_agent.agent_s2_proposals') IS NOT NULL AS present"
        )
        if not cur.fetchone()["present"]:
            return
        # 两张子表都有 ON DELETE CASCADE，删父行即可。
        cur.execute(
            "DELETE FROM wms_agent.agent_s2_proposals WHERE warehouse = %s", (WAREHOUSE,)
        )
        conn.commit()


def _proposal(*, at: datetime = NOW, subject: dict[str, Any] | None = None, **overrides: Any) -> dict[str, Any]:
    payload: dict[str, Any] = build_proposal(
        warehouse=WAREHOUSE,
        scenario="B",
        action_code="RELOCATE_THEN_PUTAWAY",
        owner_role="s1_ldr",
        decision_unit_ids=["u1"],
        subject=subject or SUBJECT,
        at=at,
        snapshot_token="snap-1",
        config_hash=HASH,
        manifest_id="m-1",
    )
    payload.update(overrides)
    return payload


def _revision(*, revision: int | None = None, **overrides: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "options": [
            {
                "option_id": "OPT-A",
                "label": "标准上架",
                "target_preconditions": {"bin_id": "B-01-03"},
            },
        ],
        "option_count": 1,
        "fallback_plan": {"mode": "reject_return", "detail": "无"},
        "base_preconditions": {"bin_id": "B-01-02", "version": 3},
        "base_precondition_hash": "b" * 64,
        "evidence_items": [{"kind": "java-read", "consistency": "STRONG", "ref": "GET /stock/x"}],
        "rule_hits": [{"code": "B-06"}],
        "rationale": "主渠道不达标但存在可售渠道",
        "candidate_set_hash": "c" * 64,
        "config_hash": HASH,
        "created_by": "pytest",
    }
    payload.update(overrides)
    return payload


def _signature(kind: str, role: str, **overrides: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "signature_id": str(uuid.uuid4()),
        "kind": kind,
        "role": role,
        "actor_id": f"{role}-actor",
        "revision": 1,
        "option_id": "OPT-A" if kind.startswith("APPROVE") else None,
        "reason_code": "QA_RISK" if kind == "VETO" else ("OUT_OF_POLICY" if kind == "REJECT" else None),
        "reason_detail": None,
        "precondition_hash": "d" * 64,
        "grant_jti": None,
    }
    payload.update(overrides)
    return payload


@pytest.fixture
async def store() -> Any:
    dsn = _dsn()
    apply_migrations_sync(dsn)
    _cleanup(dsn)
    value = PostgresS2ProposalStore(dsn)
    try:
        yield value
    finally:
        _cleanup(dsn)


async def _create(store: PostgresS2ProposalStore, **overrides: Any) -> dict[str, Any]:
    proposal = _proposal(**overrides)
    result = await store.create(proposal, _revision())
    return result.proposal


# ---------- 迁移 ----------


async def test_migration_creates_three_tables_and_partial_index(store):
    assert await store.table_present() is True
    with psycopg.connect(_dsn(), row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT TABLE_NAME FROM information_schema.TABLES"
            " WHERE TABLE_SCHEMA = 'wms_agent' AND TABLE_NAME LIKE 'agent_s2_proposal%%'"
            " ORDER BY TABLE_NAME"
        )
        names = [row["table_name"] for row in cur.fetchall()]
        assert names == [
            "agent_s2_proposal_revisions",
            "agent_s2_proposal_signatures",
            "agent_s2_proposals",
        ]
        cur.execute(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'wms_agent'"
            " AND indexname = 'uq_s2_proposal_dedup'"
        )
        indexdef = cur.fetchone()["indexdef"]
    assert "UNIQUE" in indexdef
    assert "WHERE" in indexdef and "PENDING_APPROVAL" in indexdef


async def test_migration_is_rerunnable(store):
    apply_migrations_sync(_dsn())
    assert await store.table_present() is True


# ---------- 建提案 ----------


async def test_create_and_get_roundtrip(store):
    proposal = await _create(store)
    assert proposal["state"] == "PENDING_APPROVAL"
    assert proposal["current_revision"] == 1
    assert proposal["approval_seq_next"] == 1
    assert proposal["version"] == 1
    fetched = await store.get(proposal["proposal_id"])
    assert fetched is not None and fetched["dedup_key"] == proposal["dedup_key"]


async def test_same_dedup_replays_without_new_row(store):
    first = await store.create(_proposal(), _revision())
    second = await store.create(_proposal(), _revision())
    assert first.replayed is False
    assert second.replayed is True
    assert second.proposal["proposal_id"] == first.proposal["proposal_id"]
    rows = await store.list_proposals(warehouse=WAREHOUSE, scenario="B")
    assert len(rows) == 1


async def test_conflicting_config_hash_raises(store):
    await store.create(_proposal(), _revision())
    with pytest.raises(ProposalConflict):
        await store.create(_proposal(config_hash="e" * 64), _revision())


async def test_terminal_state_frees_dedup_key(store):
    proposal = await _create(store)
    await store.sign(proposal["proposal_id"], _signature("REJECT", "s1_ldr"))
    again = await store.create(_proposal(), _revision())
    assert again.replayed is False
    assert again.proposal["proposal_id"] != proposal["proposal_id"]
    assert again.proposal["dedup_key"] == proposal["dedup_key"]


# ---------- 修订 ----------


async def test_add_revision_bumps_version_and_supersedes_approval(store):
    proposal = await _create(store)
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    assert approved.proposal["state"] == "APPROVED"
    updated = await store.add_revision(
        proposal["proposal_id"], _revision(
            options=[{"option_id": "OPT-B", "target_preconditions": {"bin_id": "B-01-04"}}],
            option_count=1,
        )
    )
    # 内容改了就回到待审：状态机本身没有 APPROVED -> PENDING_APPROVAL 这条边，
    # 由仓库层在追加修订时显式重置（见 proposals.REVISION_RESET_STATES 注释）。
    assert updated["state"] == "PENDING_APPROVAL"
    assert updated["current_revision"] == 2
    assert updated["version"] == approved.proposal["version"] + 1
    assert updated["selected_option_id"] is None and updated["selected_revision"] is None
    signatures = await store.signatures(proposal["proposal_id"])
    approvals = [row for row in signatures if row["kind"] == "APPROVE_AS_IS"]
    assert approvals and approvals[0]["superseded_at"] is not None
    final = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr", revision=2, option_id="OPT-B"))
    assert final.proposal["state"] == "APPROVED"
    assert final.proposal["selected_revision"] == 2


async def test_add_revision_requires_expected_version(store):
    proposal = await _create(store)
    with pytest.raises(ProposalConflict):
        await store.add_revision(proposal["proposal_id"], _revision(), expected_version=99)


async def test_add_revision_rejected_once_executing(store):
    proposal = await _create(store)
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    await store.transition(proposal["proposal_id"], approved.proposal["version"], "EXECUTING")
    with pytest.raises(ProposalStateError):
        await store.add_revision(proposal["proposal_id"], _revision())


# ---------- 签章 ----------


async def test_approval_allocates_monotonic_sequence(store):
    proposal = await _create(store, required_signoffs=["s2_qa"])
    first = await store.sign(proposal["proposal_id"], _signature("SIGN_OFF", "s2_qa"))
    second = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    assert first.signature["approval_seq"] == 1
    assert second.signature["approval_seq"] == 2
    assert second.proposal["state"] == "APPROVED"
    assert second.proposal["selected_option_id"] == "OPT-A"


async def test_approval_waits_for_required_signoffs(store):
    proposal = await _create(store, required_signoffs=["s2_qa"])
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    assert approved.proposal["state"] == "PENDING_APPROVAL"
    final = await store.sign(proposal["proposal_id"], _signature("SIGN_OFF", "s2_qa"))
    assert final.proposal["state"] == "APPROVED"


async def test_revision_change_requires_fresh_signoff(store):
    """Rev1 会签 → 追加 Rev2 → 旧会签失效，必须对新修订重签才能批准。"""
    proposal = await _create(store, required_signoffs=["s2_qa"])
    first_signoff = await store.sign(proposal["proposal_id"], _signature("SIGN_OFF", "s2_qa"))
    assert first_signoff.proposal["state"] == "PENDING_APPROVAL"

    bumped = await store.add_revision(
        proposal["proposal_id"], _revision(
            options=[{"option_id": "OPT-B", "target_preconditions": {"bin_id": "B-01-04"}}],
            option_count=1,
        )
    )
    # 追加修订必须把旧修订的会签一并 supersede，否则「签的是上一版内容」看不出来。
    old_rows = [
        row
        for row in await store.signatures(proposal["proposal_id"])
        if row["kind"] == "SIGN_OFF"
    ]
    assert old_rows and all(row["superseded_at"] is not None for row in old_rows)

    approved = await store.sign(
        proposal["proposal_id"],
        _signature(
            "APPROVE_AS_IS",
            "s1_ldr",
            revision=bumped["current_revision"],
            option_id="OPT-B",
        ),
    )
    assert approved.proposal["state"] == "PENDING_APPROVAL", "旧会签不该让新修订直接可批"

    fresh = await store.sign(
        proposal["proposal_id"], _signature("SIGN_OFF", "s2_qa", revision=bumped["current_revision"])
    )
    assert fresh.proposal["state"] == "APPROVED"
    assert fresh.proposal["selected_revision"] == bumped["current_revision"]


async def test_executing_rejects_further_signatures(store):
    proposal = await _create(store)
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    executing = await store.transition(
        proposal["proposal_id"], approved.proposal["version"], "EXECUTING"
    )
    assert executing["state"] == "EXECUTING"
    with pytest.raises(ProposalStateError):
        await store.sign(proposal["proposal_id"], _signature("VETO", "s2_qa"))


async def test_duplicate_signature_replays_without_bumping_seq(store):
    proposal = await _create(store)
    first = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    again = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    assert first.replayed is False and again.replayed is True
    assert again.signature["approval_seq"] == first.signature["approval_seq"]
    assert (await store.get(proposal["proposal_id"]))["approval_seq_next"] == 2


async def test_veto_terminates_and_blocks_execution(store):
    proposal = await _create(store)
    vetoed = await store.sign(proposal["proposal_id"], _signature("VETO", "s2_qa"))
    assert vetoed.proposal["state"] == "VETOED"
    with pytest.raises(ProposalStateError):
        await store.transition(proposal["proposal_id"], vetoed.proposal["version"], "EXECUTING")
    with pytest.raises(ProposalStateError):
        await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))


async def test_partial_unique_index_blocks_second_live_approval(store):
    proposal = await _create(store)
    await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    with psycopg.connect(_dsn()) as conn:
        with pytest.raises(psycopg.errors.UniqueViolation):
            conn.execute(
                "INSERT INTO wms_agent.agent_s2_proposal_signatures"
                " (signature_id, proposal_id, revision, option_id, kind, role, actor_id, approval_seq)"
                " VALUES (%s, %s, 1, 'OPT-A', 'APPROVE_MODIFIED', 's1_ldr', 'other', 90)",
                (str(uuid.uuid4()), proposal["proposal_id"]),
            )
        conn.rollback()


# ---------- 状态跃迁 ----------


async def test_transition_happy_path_and_version_guard(store):
    proposal = await _create(store)
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    executing = await store.transition(
        proposal["proposal_id"], approved.proposal["version"], "EXECUTING"
    )
    assert executing["state"] == "EXECUTING"
    with pytest.raises(ProposalConflict):
        await store.transition(proposal["proposal_id"], approved.proposal["version"], "EXECUTED")
    executed = await store.transition(proposal["proposal_id"], executing["version"], "EXECUTED")
    assert executed["state"] == "EXECUTED"


async def test_illegal_edge_is_state_error_not_conflict(store):
    proposal = await _create(store)
    with pytest.raises(ProposalStateError):
        await store.transition(proposal["proposal_id"], proposal["version"], "EXECUTING")
    with pytest.raises(ProposalNotFound):
        await store.transition("p2-missing", 1, "EXECUTING")


async def test_list_filters_by_state(store):
    proposal = await _create(store)
    await store.sign(proposal["proposal_id"], _signature("REJECT", "s1_ldr"))
    rejected = await store.list_proposals(warehouse=WAREHOUSE, scenario="B", state="REJECTED")
    pending = await store.list_proposals(warehouse=WAREHOUSE, scenario="B", state="PENDING_APPROVAL")
    assert [row["proposal_id"] for row in rejected] == [proposal["proposal_id"]]
    assert pending == []


# ---------- 失败关闭 ----------


async def test_unreachable_database_fails_closed():
    store = PostgresS2ProposalStore("postgresql://postgres:pw@127.0.0.1:1/none_test", connect_timeout=1)
    with pytest.raises(S2ProposalStoreUnavailableError):
        await store.table_present()


async def test_dedup_key_stability_across_store(store):
    proposal = await _create(store)
    assert proposal["dedup_key"] == dedup_key(SUBJECT, NOW)
    later = NOW + timedelta(seconds=301)
    other = await store.create(_proposal(at=later), _revision())
    assert other.proposal["dedup_key"] != proposal["dedup_key"]


# ---------- Q1 组合哈希（复核补） ----------


def _approval_row(dsn: str, proposal_id: str) -> dict[str, Any]:
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT * FROM wms_agent.agent_s2_proposal_signatures"
            " WHERE proposal_id = %s AND kind = 'APPROVE_AS_IS'"
            " ORDER BY approval_seq DESC LIMIT 1",
            (proposal_id,),
        )
        return dict(cur.fetchone())


async def test_approval_records_combined_precondition_hash(store):
    proposal = await _create(store)
    approved = await store.sign(proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
    assert approved.proposal["state"] == "APPROVED"

    row = _approval_row(_dsn(), proposal["proposal_id"])
    expected = precondition_hash(
        {"bin_id": "B-01-02", "version": 3}, {"bin_id": "B-01-03"}
    )
    assert row["precondition_hash"] == expected
    # 不能被调用方传入的占位哈希覆盖
    assert row["precondition_hash"] != "d" * 64


async def test_approval_rejects_mismatched_expected_hash(store):
    proposal = await _create(store)
    with pytest.raises(ProposalConflict):
        await store.sign(
            proposal["proposal_id"],
            _signature("APPROVE_AS_IS", "s1_ldr", expected_precondition_hash="e" * 64),
        )


async def test_approval_requires_target_preconditions(store):
    result = await store.create(
        _proposal(), _revision(options=[{"option_id": "OPT-A"}], option_count=1)
    )
    with pytest.raises(ProposalConflict):
        await store.sign(result.proposal["proposal_id"], _signature("APPROVE_AS_IS", "s1_ldr"))
