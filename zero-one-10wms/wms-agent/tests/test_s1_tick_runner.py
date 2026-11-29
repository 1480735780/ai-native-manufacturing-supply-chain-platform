"""F-023 tick 运行链路：真实数据源 → 租约 → 落卡 → 幂等与停发。"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
from typing import Any

import httpx
import pytest

from app.config import Settings
from app.s1.card_service import S1CardService
from app.s1.ops_source import (
    OPS_SNAPSHOT_PATH,
    OpsSnapshot,
    OpsSnapshotSource,
    OpsSourceUnavailable,
    parse_ops_snapshot,
)
from app.s1.repository import PostgresS1CardStore
from app.s1.tick_runner import (
    RUN_DEGRADED,
    RUN_OK,
    RUN_SKIPPED,
    S1TickRunner,
    S1TickScheduler,
    TickRunOutcome,
)

NOW = datetime(2026, 11, 28, 13, 0, tzinfo=timezone.utc)
WAREHOUSE = "F023"


def _dsn() -> str:
    import os

    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG tick 链路")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return dsn


def _exec(dsn: str, sql: str, params: tuple[Any, ...] = ()) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(sql, params)


def _cleanup(dsn: str) -> None:
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_execution_steps WHERE execution_id IN "
        "(SELECT execution_id FROM wms_agent.agent_s1_executions WHERE card_id IN "
        "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s))",
        (WAREHOUSE,),
    )
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_executions WHERE card_id IN "
        "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
        (WAREHOUSE,),
    )
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_evidence_slices WHERE card_id IN "
        "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
        (WAREHOUSE,),
    )
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_card_events WHERE card_id IN "
        "(SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)",
        (WAREHOUSE,),
    )
    _exec(dsn, "DELETE FROM wms_agent.agent_s1_cards WHERE warehouse = %s", (WAREHOUSE,))
    _exec(dsn, "DELETE FROM wms_agent.agent_s1_snapshots WHERE warehouse = %s", (WAREHOUSE,))
    _exec(dsn, "DELETE FROM wms_agent.agent_s1_tick_leases WHERE warehouse = %s", (WAREHOUSE,))
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_capability_switches WHERE warehouse = %s",
        (WAREHOUSE,),
    )
    _exec(
        dsn,
        "DELETE FROM wms_agent.agent_s1_runtime_guard WHERE warehouse = %s",
        (WAREHOUSE,),
    )


@pytest.fixture
async def store():
    dsn = _dsn()
    value = PostgresS1CardStore(dsn)
    await value.ensure_schema()
    await asyncio.to_thread(_cleanup, dsn)
    try:
        yield value
    finally:
        await asyncio.to_thread(_cleanup, dsn)


def _settings() -> Settings:
    settings = Settings(_env_file=None)
    settings.s1_tick_enabled = True
    settings.s1_tick_interval_seconds = 300
    settings.s1_tick_lease_seconds = 90
    settings.s1_tick_heartbeat_seconds = 30
    settings.s1_tick_budget_seconds = 15.0
    settings.s1_tick_headcount_by_stage = {"DOWN_PICK": 3, "IN_TRANSIT": 2, "LOAD_RECHECK": 2}
    settings.s1_tick_base_rate_per_minute = 1.0
    settings.s1_tick_policy_version = "v1"
    settings.s1_tick_cold_start = True
    return settings


class _FakeSource:
    """作业水位数据源替身：只回固定快照或抛不可用异常。"""

    def __init__(
        self,
        *,
        warehouse: str = WAREHOUSE,
        wip: dict[str, float] | None = None,
        error: Exception | None = None,
    ) -> None:
        self._warehouse = warehouse
        self._wip = wip or {"DOWN_PICK": 10.0, "IN_TRANSIT": 4.0, "LOAD_RECHECK": 1.0}
        self._error = error
        self.calls = 0

    @property
    def warehouse(self) -> str:
        return self._warehouse

    async def fetch(self) -> OpsSnapshot:
        self.calls += 1
        if self._error is not None:
            raise self._error
        return OpsSnapshot(
            warehouse=self._warehouse,
            observed_at=NOW,
            wip=dict(self._wip),
            in_flight=(),
            recent_event_count=3,
            today_event_count=9,
            notes={"source": OPS_SNAPSHOT_PATH},
        )


def _enable_axis1(dsn: str) -> None:
    _exec(
        dsn,
        "INSERT INTO wms_agent.agent_s1_capability_switches "
        "(warehouse, capability_key, maturity_stage, execution_mode) "
        "VALUES (%s, 'axis1_cutoff', 'cold_start', 'dry_run')",
        (WAREHOUSE,),
    )


def _card_count(dsn: str) -> int:
    import psycopg
    from psycopg.rows import dict_row

    with psycopg.connect(dsn, row_factory=dict_row) as conn:
        row = conn.execute(
            "SELECT count(*) AS total FROM wms_agent.agent_s1_cards WHERE warehouse = %s",
            (WAREHOUSE,),
        ).fetchone()
    return int(row["total"])


def _snapshot_count(dsn: str) -> int:
    import psycopg
    from psycopg.rows import dict_row

    with psycopg.connect(dsn, row_factory=dict_row) as conn:
        row = conn.execute(
            "SELECT count(*) AS total FROM wms_agent.agent_s1_snapshots WHERE warehouse = %s",
            (WAREHOUSE,),
        ).fetchone()
    return int(row["total"])


async def test_two_consecutive_ticks_create_one_card_then_replay(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )

    first = await runner.run_once(NOW)
    assert first.status == RUN_OK
    assert first.cards_created == 1
    assert first.cards_replayed == 0
    assert first.snapshot_saved is True

    # 下一拍：同一指纹的活动卡还在 → 追加证据、不再新建。
    second = await runner.run_once(NOW + timedelta(minutes=5))
    assert second.status == RUN_OK
    assert second.cards_created == 0
    assert second.cards_replayed == 1

    assert await asyncio.to_thread(_card_count, dsn) == 1
    assert await asyncio.to_thread(_snapshot_count, dsn) == 2


async def test_repeated_same_tick_does_not_duplicate_card(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )

    first = await runner.run_once(NOW)
    second = await runner.run_once(NOW)
    assert first.cards_created == 1
    assert second.cards_created == 0
    assert second.cards_replayed == 1
    assert await asyncio.to_thread(_card_count, dsn) == 1


async def test_degraded_guard_stops_new_cards_but_keeps_snapshot(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    await asyncio.to_thread(
        _exec,
        dsn,
        "INSERT INTO wms_agent.agent_s1_runtime_guard (warehouse, degraded, degrade_reason) "
        "VALUES (%s, TRUE, %s)",
        (WAREHOUSE, "告警速率超阈"),
    )
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_DEGRADED
    assert outcome.reason.startswith("告警速率超阈")  # 未满 10 分钟回落，原因后追加「已连续 n/10 分钟回落」
    assert outcome.cards_created == 0
    assert outcome.snapshot_saved is True
    # 只采不推：快照落了，卡片一张都不建。
    assert await asyncio.to_thread(_card_count, dsn) == 0
    assert await asyncio.to_thread(_snapshot_count, dsn) == 1

    # 解除熔断后同拍即可正常发卡。
    await asyncio.to_thread(
        _exec,
        dsn,
        "UPDATE wms_agent.agent_s1_runtime_guard SET degraded = FALSE, degrade_reason = NULL "
        "WHERE warehouse = %s",
        (WAREHOUSE,),
    )
    resumed = await runner.run_once(NOW + timedelta(minutes=5))
    assert resumed.status == RUN_OK
    assert resumed.cards_created == 1
    assert await asyncio.to_thread(_card_count, dsn) == 1


async def test_tick_is_skipped_when_another_worker_holds_the_lease(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    # 另一个 worker 持着未过期的租约。
    await store.acquire_tick_lease(WAREHOUSE, "owner-other", NOW, lease_seconds=90)
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_SKIPPED
    assert outcome.reason == "lease_held_by_other_worker"
    assert outcome.cards_created == 0
    assert await asyncio.to_thread(_card_count, dsn) == 0


async def test_runner_takes_over_expired_lease_after_restart(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    # 旧进程只拿了租约就崩溃：租约过期后新进程必须能接管并继续跑。
    await store.acquire_tick_lease(WAREHOUSE, "owner-dead", NOW, lease_seconds=1)
    later = NOW + timedelta(seconds=10)
    runner = S1TickRunner(
        store,
        S1CardService(store),
        _FakeSource(),
        _settings(),
        owner="owner-new",
        clock=lambda: later,
    )

    outcome = await runner.run_once(later)
    assert outcome.status == RUN_OK
    assert outcome.cards_created == 1
    assert await asyncio.to_thread(_card_count, dsn) == 1


async def test_lease_is_released_after_the_tick(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )
    await runner.run_once(NOW)

    # 拍完即释放：另一个 worker 可以立刻接管（重启恢复的前提）。
    taken, _ = await store.acquire_tick_lease(WAREHOUSE, "owner-b", NOW, lease_seconds=90)
    assert taken is True


async def test_source_unavailable_skips_tick_without_cards(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_enable_axis1, dsn)
    source = _FakeSource(error=OpsSourceUnavailable("gateway:timeout"))
    runner = S1TickRunner(
        store, S1CardService(store), source, _settings(), owner="owner-a", clock=lambda: NOW
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_SKIPPED
    assert outcome.reason == "ops_source_unavailable:gateway:timeout"
    assert outcome.cards_created == 0
    assert await asyncio.to_thread(_card_count, dsn) == 0
    assert await asyncio.to_thread(_snapshot_count, dsn) == 0


async def test_disabled_axes_produce_no_cards(store) -> None:
    dsn = _dsn()
    # 没有配能力开关 → 三轴都按 disabled 处理，本拍不出卡。
    runner = S1TickRunner(
        store, S1CardService(store), _FakeSource(), _settings(), owner="owner-a", clock=lambda: NOW
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_OK
    assert outcome.cards_created == 0
    assert any("能力开关为 disabled" in text for text in outcome.warnings)
    assert await asyncio.to_thread(_card_count, dsn) == 0


class _RecordingRunner:
    """调度器测试替身：只记录被调用的 tick_at。"""

    def __init__(self) -> None:
        self.calls: list[datetime] = []

    async def run_once(self, tick_at: datetime | None = None) -> TickRunOutcome:
        self.calls.append(tick_at)  # type: ignore[arg-type]
        return TickRunOutcome(
            status=RUN_OK, reason="ok", warehouse=WAREHOUSE, tick_at=tick_at  # type: ignore[arg-type]
        )


async def test_scheduler_runs_each_slot_only_once() -> None:
    runner = _RecordingRunner()
    scheduler = S1TickScheduler(runner, interval_seconds=300.0, clock=lambda: NOW)

    first = await scheduler.run_slot(NOW)
    second = await scheduler.run_slot(NOW + timedelta(seconds=10))
    assert first is not None
    assert second is None
    assert len(runner.calls) == 1
    assert runner.calls[0] == datetime(2026, 11, 28, 13, 0, tzinfo=timezone.utc)


async def test_scheduler_slot_start_is_aligned_and_stable_after_restart() -> None:
    runner = _RecordingRunner()
    scheduler = S1TickScheduler(runner, interval_seconds=300.0, clock=lambda: NOW)

    moment = datetime(2026, 11, 28, 13, 3, 20, tzinfo=timezone.utc)
    await scheduler.run_slot(moment)
    assert runner.calls[0] == datetime(2026, 11, 28, 13, 0, tzinfo=timezone.utc)

    # 重启后落在同一槽位：tick_at 相同 → 快照与卡片自然幂等。
    restarted = S1TickScheduler(_RecordingRunner(), interval_seconds=300.0, clock=lambda: moment)
    await restarted.run_slot(moment)
    assert restarted._runner.calls[0] == runner.calls[0]


async def test_scheduler_triggers_again_in_the_next_slot() -> None:
    runner = _RecordingRunner()
    scheduler = S1TickScheduler(runner, interval_seconds=300.0, clock=lambda: NOW)

    await scheduler.run_slot(NOW)
    await scheduler.run_slot(NOW + timedelta(minutes=5))
    assert len(runner.calls) == 2
    assert runner.calls[1] == datetime(2026, 11, 28, 13, 5, tzinfo=timezone.utc)


def test_parse_ops_snapshot_maps_queues_to_stages() -> None:
    payload = {
        "code": 10000,
        "data": {
            "warehouseCode": "W01",
            "observedAt": "2026-11-28T13:00:00",
            "pendingDownPick": {"count": 3, "totalQty": 30},
            "inTransit": {"count": 2, "totalQty": 12},
            "pendingLoadRecheck": {"count": 1, "totalQty": 0},
            "recentEventCount": 4,
            "todayEventCount": 11,
            "lastEventAt": "2026-11-28T12:59:00",
        },
    }
    snapshot = parse_ops_snapshot(payload)
    assert snapshot.warehouse == "W01"
    assert snapshot.wip == {"DOWN_PICK": 30.0, "IN_TRANSIT": 12.0, "LOAD_RECHECK": 1.0}
    assert len(snapshot.in_flight) == 2
    assert snapshot.in_flight[0].stage == "IN_TRANSIT"
    # Java LocalDateTime 不带时区，按 Asia/Shanghai 补齐。
    assert snapshot.observed_at is not None
    assert snapshot.observed_at.tzinfo is not None
    assert snapshot.observed_at.utcoffset() == timedelta(hours=8)
    assert snapshot.recent_event_count == 4
    assert snapshot.today_event_count == 11


def test_parse_ops_snapshot_rejects_incomplete_payload() -> None:
    with pytest.raises(OpsSourceUnavailable) as excinfo:
        parse_ops_snapshot({"code": 10000})
    assert excinfo.value.reason == "missing_data"

    with pytest.raises(OpsSourceUnavailable) as excinfo:
        parse_ops_snapshot({"code": 10000, "data": {"warehouseCode": "W01"}})
    assert excinfo.value.reason == "missing_queue:pendingDownPick"


async def test_ops_source_calls_gateway_and_maps_payload(monkeypatch) -> None:
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["path"] = request.url.path
        seen["params"] = dict(request.url.params)
        seen["auth"] = request.headers.get("Authorization")
        return httpx.Response(
            200,
            json={
                "code": 10000,
                "data": {
                    "warehouseCode": "W01",
                    "observedAt": "2026-11-28T13:00:00",
                    "pendingDownPick": {"count": 3, "totalQty": 30},
                    "inTransit": {"count": 2, "totalQty": 12},
                    "pendingLoadRecheck": {"count": 1, "totalQty": 0},
                    "recentEventCount": 4,
                    "todayEventCount": 11,
                },
            },
        )

    async def fake_token(settings, warehouse):  # noqa: ANN001 - 测试替身
        return "token-abc"

    monkeypatch.setattr("app.s1.ops_source.acquire_service_token", fake_token)

    from app.tools.gateway_client import GatewayClient

    client = GatewayClient("http://gateway.test", transport=httpx.MockTransport(handler))
    source = OpsSnapshotSource(client, _settings(), warehouse="W01")

    snapshot = await source.fetch()
    assert seen["path"] == OPS_SNAPSHOT_PATH
    assert seen["params"] == {"warehouseCode": "W01"}
    assert seen["auth"] == "Bearer token-abc"
    assert snapshot.wip == {"DOWN_PICK": 30.0, "IN_TRANSIT": 12.0, "LOAD_RECHECK": 1.0}


async def test_ops_source_reports_gateway_failure(monkeypatch) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, json={"code": 500, "message": "boom"})

    async def fake_token(settings, warehouse):  # noqa: ANN001 - 测试替身
        return "token-abc"

    monkeypatch.setattr("app.s1.ops_source.acquire_service_token", fake_token)

    from app.tools.gateway_client import GatewayClient

    client = GatewayClient("http://gateway.test", transport=httpx.MockTransport(handler))
    source = OpsSnapshotSource(client, _settings(), warehouse="W01")

    with pytest.raises(OpsSourceUnavailable) as excinfo:
        await source.fetch()
    assert excinfo.value.reason.startswith("gateway:")


def test_main_wires_tick_scheduler_only_when_explicitly_enabled(monkeypatch) -> None:
    """默认不装配节拍调度：只有显式开启才接上，避免误发新卡。"""
    from app import main

    settings = _settings()
    settings.store_backend = "postgres"
    settings.db_url = _dsn()
    settings.s1_tick_enabled = False
    monkeypatch.setattr(main, "get_settings", lambda: settings)

    app = main.create_app()
    assert app.state.s1_tick_scheduler is None
    assert app.state.s1_tick_runner is None

    settings.s1_tick_enabled = True
    app = main.create_app()
    assert app.state.s1_tick_scheduler is not None
    assert app.state.s1_tick_runner is not None
    assert app.state.s1_tick_runner.warehouse == settings.scan_warehouses[0]
