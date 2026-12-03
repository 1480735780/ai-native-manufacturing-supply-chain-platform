"""降级总闸的真实 PG 读写、tick 自动滞回与只读端点用例。"""

from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest.mock import AsyncMock

import psycopg
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from psycopg.rows import dict_row

from app.config import Settings
from app.s1.guard import GuardThresholds
from app.s1.repository import PostgresS1CardStore
from app.s1.router import router as s1_router
from app.s1.tick_runner import RUN_DEGRADED, RUN_OK, S1TickRunner
from app.security import Principal, require_principal

WAREHOUSE = "F032"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        # `init.sh --agent` 不注入 DSN：没有测试库时跳过，而不是把门禁打红。
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向真实测试库；未设置时跳过真 PG 用例")
    if "test" not in dsn:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    with psycopg.connect(dsn) as conn:
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_runtime_guard WHERE warehouse = %s", (WAREHOUSE,)
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_cards WHERE warehouse = %s", (WAREHOUSE,)
        )
        conn.commit()


@pytest.fixture()
async def store() -> PostgresS1CardStore:
    dsn = _dsn()
    _cleanup(dsn)
    instance = PostgresS1CardStore(dsn)
    await instance.ensure_schema()
    yield instance
    _cleanup(dsn)


def _settings() -> Settings:
    settings = Settings(_env_file=None)
    settings.s1_tick_enabled = True
    settings.s1_tick_interval_seconds = 300
    settings.s1_tick_lease_seconds = 90
    settings.s1_tick_heartbeat_seconds = 30
    settings.s1_tick_budget_seconds = 15.0
    settings.s1_tick_headcount_by_stage = {"DOWN_PICK": 5, "IN_TRANSIT": 1, "LOAD_RECHECK": 5}
    settings.s1_tick_base_rate_per_minute = 1.0
    settings.s1_tick_policy_version = "v1"
    settings.s1_tick_cold_start = True
    return settings


class _FakeSource:
    warehouse = WAREHOUSE

    async def fetch(self):
        return SimpleNamespace(
            warehouse=WAREHOUSE,
            observed_at=datetime.now(timezone.utc),
            wip={"DOWN_PICK": 10.0, "IN_TRANSIT": 2.0, "LOAD_RECHECK": 1.0},
            in_flight=(),
            recent_event_count=0,
            today_event_count=0,
            notes={},
        )


def _fake_store(**overrides):
    store = SimpleNamespace(
        load_capability_switches=AsyncMock(
            return_value={
                "axis1_cutoff": "dry_run",
                "axis2_bottleneck": "dry_run",
                "axis3_soft_heartbeat": "dry_run",
                "axis4_expiry": "disabled",
            }
        ),
        load_runtime_guard=AsyncMock(return_value=None),
        acquire_tick_lease=AsyncMock(return_value=(True, 3)),
        renew_tick_lease=AsyncMock(return_value=True),
        release_tick_lease=AsyncMock(return_value=True),
        list_alert_minutes=AsyncMock(return_value={}),
        count_open_cards=AsyncMock(return_value=0),
        save_runtime_guard=AsyncMock(return_value={}),
        save_snapshot=AsyncMock(return_value={}),
    )
    for key, value in overrides.items():
        setattr(store, key, value)
    return store


def _runner(store, card_service=None) -> S1TickRunner:
    service = card_service or SimpleNamespace(
        persist_tick=AsyncMock(return_value=SimpleNamespace(cards=(), blocked=(), warnings=(), snapshot=None))
    )
    return S1TickRunner(store, service, _FakeSource(), _settings(), owner="f032-acceptance")


@pytest.mark.asyncio
async def test_runtime_guard_round_trip(store: PostgresS1CardStore) -> None:
    first = await store.save_runtime_guard(WAREHOUSE, degraded=True, reason="连续 2 分钟越限")
    assert first["degraded"] is True
    assert first["degrade_reason"] == "连续 2 分钟越限"
    assert first["degraded_at"] is not None
    assert first["recovered_at"] is None

    tripped_at = first["degraded_at"]
    second = await store.save_runtime_guard(WAREHOUSE, degraded=True, reason="仍在降级；已连续 3/10 分钟回落")
    assert second["degraded_at"] == tripped_at  # 同一轮降级不刷新起点
    assert "3/10" in second["degrade_reason"]

    recovered = await store.save_runtime_guard(WAREHOUSE, degraded=False, reason=None)
    assert recovered["degraded"] is False
    assert recovered["degrade_reason"] is None
    assert recovered["degraded_at"] is None
    assert recovered["recovered_at"] is not None


@pytest.mark.asyncio
async def test_guard_thresholds_survive_round_trip(store: PostgresS1CardStore) -> None:
    await store.save_runtime_guard(WAREHOUSE, degraded=False, reason=None)
    row = await store.load_runtime_guard(WAREHOUSE)
    thresholds = GuardThresholds.from_guard_row(row)
    assert thresholds.as_dict() == {
        "alertRatePerMinute": 30,
        "queueBacklog": 100,
        "recoverRatePerMinute": 10,
        "recoverQueueBacklog": 30,
        "tripMinutes": 2,
        "recoverHoldMinutes": 10,
    }


@pytest.mark.asyncio
async def test_alert_minutes_and_backlog_are_empty_for_fresh_warehouse(
    store: PostgresS1CardStore,
) -> None:
    since = datetime.now(timezone.utc) - timedelta(minutes=30)
    assert await store.list_alert_minutes(WAREHOUSE, since=since) == {}
    assert await store.count_open_cards(WAREHOUSE) == 0


@pytest.mark.asyncio
async def test_tick_trips_guard_when_alerts_exceed_threshold() -> None:
    now = datetime.now(timezone.utc).replace(second=0, microsecond=0)
    minute_rows = {now: 31, now - timedelta(minutes=1): 35}
    store = _fake_store(
        list_alert_minutes=AsyncMock(return_value=minute_rows),
        count_open_cards=AsyncMock(return_value=20),
    )
    runner = _runner(store)

    outcome = await runner.run_once(now)

    assert outcome.status == RUN_DEGRADED
    store.save_runtime_guard.assert_awaited()
    kwargs = store.save_runtime_guard.await_args.kwargs
    assert kwargs["degraded"] is True
    assert "连续 2 分钟越限" in (kwargs["reason"] or "")
    assert any("降级总闸拉响" in warning for warning in outcome.warnings)
    store.save_snapshot.assert_awaited()  # 只采不推：快照照落


@pytest.mark.asyncio
async def test_tick_recovers_guard_after_ten_quiet_minutes() -> None:
    now = datetime.now(timezone.utc).replace(second=0, microsecond=0)
    store = _fake_store(
        load_runtime_guard=AsyncMock(
            return_value={
                "warehouse": WAREHOUSE,
                "degraded": True,
                "degrade_reason": "过载",
                "degraded_at": now - timedelta(minutes=11),
                "alert_rate_threshold": 30,
                "queue_backlog_threshold": 100,
                "recover_rate_threshold": 10,
                "recover_backlog_threshold": 30,
                "recover_hold_minutes": 10,
            }
        ),
        list_alert_minutes=AsyncMock(return_value={}),
        count_open_cards=AsyncMock(return_value=3),
    )
    runner = _runner(store)

    outcome = await runner.run_once(now)

    assert outcome.status == RUN_OK  # 自动解除后本拍即恢复出卡链路
    kwargs = store.save_runtime_guard.await_args.kwargs
    assert kwargs["degraded"] is False
    assert kwargs["reason"] is None
    assert any("降级总闸解除" in warning for warning in outcome.warnings)


def _app(store) -> FastAPI:
    app = FastAPI()
    app.include_router(s1_router, prefix="/agent")
    app.state.settings = SimpleNamespace(scan_warehouses=["W01", WAREHOUSE])
    app.state.s1_store = store
    app.dependency_overrides[require_principal] = lambda: Principal(
        user_id="u-1", user_name="s1_sup_acc", authorities=("s1_sup",), warehouse_scope=(WAREHOUSE,)
    )
    return app


def test_guard_endpoint_reports_thresholds_and_series() -> None:
    now = datetime.now(timezone.utc).replace(second=0, microsecond=0)
    store = _fake_store(
        load_runtime_guard=AsyncMock(
            return_value={
                "degraded": True,
                "degrade_reason": "过载",
                "degraded_at": now - timedelta(minutes=5),
                "recovered_at": None,
                "updated_at": now,
            }
        ),
        count_open_cards=AsyncMock(return_value=42),
        list_alert_minutes=AsyncMock(return_value={now - timedelta(minutes=1): 7}),
    )
    client = TestClient(_app(store))
    response = client.get(f"/agent/s1/runtime/guard?warehouse={WAREHOUSE}&minutes=6")

    assert response.status_code == 200
    data = response.json()["data"]
    assert data["degraded"] is True
    assert data["reason"] == "过载"
    assert data["backlog"] == 42
    assert data["thresholds"]["tripMinutes"] == 2
    assert len(data["samples"]) == 6
    assert data["samples"][-2]["alerts"] == 7


def test_guard_endpoint_rejects_service_token_and_team_role() -> None:
    store = _fake_store()
    client = TestClient(_app(store))

    client.app.dependency_overrides[require_principal] = lambda: Principal(
        user_id="svc", user_name="agent-inspector", authorities=("insp_read",), token_use="agent_service"
    )
    assert client.get(f"/agent/s1/runtime/guard?warehouse={WAREHOUSE}").status_code == 403

    client.app.dependency_overrides[require_principal] = lambda: Principal(
        user_id="u-2", user_name="s1_ldr_acc", authorities=("s1_ldr",), warehouse_scope=(WAREHOUSE,)
    )
    response = client.get(f"/agent/s1/runtime/guard?warehouse={WAREHOUSE}")
    assert response.status_code == 403
    assert "仅调度主管或管理层" in response.json()["message"]


@pytest.mark.asyncio
async def test_tick_keeps_running_when_thresholds_are_invalid() -> None:
    store = _fake_store(
        load_runtime_guard=AsyncMock(
            return_value={
                "warehouse": WAREHOUSE,
                "degraded": False,
                "degrade_reason": None,
                # 恢复队列阈值 (30) 高于告警队列阈值 (5)：滞回方向反了，属于配置错误。
                "alert_rate_threshold": 30,
                "queue_backlog_threshold": 5,
                "recover_rate_threshold": 10,
                "recover_backlog_threshold": 30,
                "recover_hold_minutes": 10,
            }
        )
    )
    runner = _runner(store)

    outcome = await runner.run_once(datetime.now(timezone.utc))

    assert outcome.status == RUN_OK  # 配置错不该让每一拍都失败
    assert any("阈值不可用" in warning for warning in outcome.warnings)
    store.save_runtime_guard.assert_not_awaited()


@pytest.mark.asyncio
async def test_recovery_only_counts_minutes_after_degradation() -> None:
    now = datetime.now(timezone.utc).replace(second=0, microsecond=0)
    store = _fake_store(
        load_runtime_guard=AsyncMock(
            return_value={
                "warehouse": WAREHOUSE,
                "degraded": True,
                "degrade_reason": "过载",
                "degraded_at": now - timedelta(minutes=2),
                "alert_rate_threshold": 30,
                "queue_backlog_threshold": 100,
                "recover_rate_threshold": 10,
                "recover_backlog_threshold": 30,
                "recover_hold_minutes": 10,
            }
        ),
        list_alert_minutes=AsyncMock(return_value={}),
        count_open_cards=AsyncMock(return_value=0),
    )
    runner = _runner(store)

    outcome = await runner.run_once(now)

    assert outcome.status == RUN_DEGRADED  # 只回落 3 分钟，不够 10 分钟
    kwargs = store.save_runtime_guard.await_args.kwargs
    assert kwargs["degraded"] is True
    assert "3/10" in (kwargs["reason"] or "")
