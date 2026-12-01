"""能力开关写入路径：变更留审计、live 有 ready 兜底、无变更不写审计。"""

from __future__ import annotations

import asyncio
import os

import psycopg
import pytest

from app.s1.capability_switch import (
    ERROR_NO_CHANGE,
    ERROR_SWITCH_MISSING,
    ERROR_UNKNOWN_MODE,
    ERROR_UNKNOWN_OPERATOR,
    PostgresCapabilitySwitchStore,
    SwitchChangeError,
)

WH = "s1-cap-wh-02"
KEY = "ttl_release"
PREFIX = "s1-cap-"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "").strip()
    if not dsn:
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库")
    if "test" not in dsn.rsplit("/", 1)[-1]:
        pytest.fail("WMS_AGENT_TEST_DB_URL 必须指向测试库（库名需含 test）")
    return dsn


@pytest.fixture(autouse=True)
def _cleanup():
    _purge()
    yield
    _purge()


def _purge() -> None:
    with psycopg.connect(_dsn()) as conn, conn.cursor() as cur:
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_capability_switch_audits WHERE warehouse LIKE %s",
            (PREFIX + "%",),
        )
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_capability_switches WHERE warehouse LIKE %s",
            (PREFIX + "%",),
        )
        conn.commit()


def _seed(mode: str = "disabled", stage: str = "shadow") -> None:
    with psycopg.connect(_dsn()) as conn, conn.cursor() as cur:
        cur.execute(
            "INSERT INTO wms_agent.agent_s1_capability_switches"
            " (warehouse, capability_key, maturity_stage, execution_mode)"
            " VALUES (%s, %s, %s, %s)",
            (WH, KEY, stage, mode),
        )
        conn.commit()


def _store() -> PostgresCapabilitySwitchStore:
    return PostgresCapabilitySwitchStore(_dsn())


def test_promotion_writes_audit_with_before_and_after():
    _seed("disabled", "shadow")
    change = asyncio.run(
        _store().set_mode(
            warehouse=WH, capability_key=KEY, execution_mode="dry_run",
            operator_type="human", operator_user_id="u-1", operator_role="s1_sup",
            reason="评审通过，先演练",
        )
    )
    assert change.changed and change.audit_id
    assert (change.before_mode, change.after_mode) == ("disabled", "dry_run")

    audits = asyncio.run(_store().audits(warehouse=WH, capability_key=KEY))
    assert len(audits) == 1
    assert audits[0]["before_state"]["execution_mode"] == "disabled"
    assert audits[0]["after_state"]["execution_mode"] == "dry_run"
    assert audits[0]["operator_user_id"] == "u-1"
    assert audits[0]["operator_role"] == "s1_sup"
    assert audits[0]["reason"] == "评审通过，先演练"


def test_live_without_ready_is_rejected_and_leaves_no_audit():
    _seed("dry_run", "cold_start")
    with pytest.raises(psycopg.errors.CheckViolation):
        asyncio.run(
            _store().set_mode(warehouse=WH, capability_key=KEY, execution_mode="live")
        )
    assert asyncio.run(_store().audits(warehouse=WH, capability_key=KEY)) == []


def test_live_with_ready_in_one_step_is_allowed():
    _seed("dry_run", "cold_start")
    change = asyncio.run(
        _store().set_mode(
            warehouse=WH, capability_key=KEY, execution_mode="live", maturity_stage="ready",
            operator_type="dba", operator_user_id="dba-1", exit_evidence_hash="a" * 64,
            reason="安全评审签署",
        )
    )
    assert change.after_stage == "ready" and change.after_mode == "live"
    audits = asyncio.run(_store().audits(warehouse=WH, capability_key=KEY))
    assert audits[0]["exit_evidence_hash"] == "a" * 64


def test_unchanged_is_not_audited():
    _seed("dry_run", "shadow")
    change = asyncio.run(
        _store().set_mode(warehouse=WH, capability_key=KEY, execution_mode="dry_run")
    )
    assert not change.changed and change.audit_id is None
    assert asyncio.run(_store().audits(warehouse=WH, capability_key=KEY)) == []


def test_unknown_values_rejected_before_touching_db():
    _seed("disabled", "shadow")
    store = _store()
    with pytest.raises(SwitchChangeError) as bad_mode:
        asyncio.run(store.set_mode(warehouse=WH, capability_key=KEY, execution_mode="LIVE"))
    assert bad_mode.value.code == ERROR_UNKNOWN_MODE
    with pytest.raises(SwitchChangeError) as bad_operator:
        asyncio.run(store.set_mode(warehouse=WH, capability_key=KEY, execution_mode="dry_run",
                                   operator_type="robot"))
    assert bad_operator.value.code == ERROR_UNKNOWN_OPERATOR
    assert asyncio.run(store.audits(warehouse=WH, capability_key=KEY)) == []


def test_missing_switch_is_reported():
    with pytest.raises(SwitchChangeError) as missing:
        asyncio.run(_store().set_mode(warehouse=WH, capability_key=KEY, execution_mode="dry_run"))
    assert missing.value.code == ERROR_SWITCH_MISSING
