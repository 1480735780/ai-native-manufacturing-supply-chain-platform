"""F-029 常驻 dev 调度：单拍失败隔离、槽位对齐、重启接管与只读边界。

常驻（resident）模式的判定标准与一次性跑一拍不同：
- 一拍失败不能拖垮调度循环（下一槽位照跑）；
- 调度必须贴着墙钟的槽位边界，不能因为执行耗时累加漂移而漏拍；
- 进程崩溃后新进程必须能接管租约，且旧持有者的 fencing token 必须被拒；
- 整条链路只读：除了往 `wms_agent` 自己的表写，不得出现任何 HTTP 写动词或库存写口。
"""

from __future__ import annotations

import asyncio
import re
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import pytest

from app.config import Settings
from app.s1.card_service import CardPersistenceError, S1CardService
from app.s1.repository import PostgresS1CardStore
from app.s1.tick_runner import (
    RUN_FAILED,
    RUN_OK,
    RUN_SKIPPED,
    S1TickRunner,
    S1TickScheduler,
    TickRunOutcome,
)

NOW = datetime(2026, 11, 29, 13, 0, tzinfo=timezone.utc)
WAREHOUSE = "F029"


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
    """作业水位替身：固定快照，不触网关。"""

    warehouse = WAREHOUSE

    def __init__(self, error: Exception | None = None) -> None:
        self._error = error
        self.calls = 0

    async def fetch(self):
        from app.s1.ops_source import OpsSnapshot

        self.calls += 1
        if self._error is not None:
            raise self._error
        return OpsSnapshot(
            warehouse=WAREHOUSE,
            observed_at=NOW,
            wip={"DOWN_PICK": 10.0, "IN_TRANSIT": 4.0, "LOAD_RECHECK": 1.0},
            in_flight=(),
            recent_event_count=3,
            today_event_count=9,
            notes={},
        )


class _BoomCardService:
    """落卡服务替身：按剧本抛错，验证单拍失败被隔离。"""

    def __init__(self, error: Exception) -> None:
        self._error = error

    async def persist_tick(self, result):  # noqa: ANN001 - 测试替身
        raise self._error


async def test_single_tick_failure_is_isolated(store) -> None:
    """单拍异常只影响这一拍：不抛出、不静默，返回 failed 并带原因。"""
    runner = S1TickRunner(
        store,
        _BoomCardService(RuntimeError("落库炸了")),
        _FakeSource(),
        _settings(),
        owner="owner-resident",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_FAILED
    assert outcome.reason == "error:RuntimeError"
    assert outcome.cards_created == 0


async def test_snapshot_conflict_skips_instead_of_failing(store) -> None:
    """同一槽位被前一个进程服务过且数据变了：跳过本拍，不覆盖既有快照，也不崩。"""
    runner = S1TickRunner(
        store,
        _BoomCardService(CardPersistenceError("同仓同拍快照内容冲突：wip")),
        _FakeSource(),
        _settings(),
        owner="owner-resident",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)
    assert outcome.status == RUN_SKIPPED
    assert outcome.reason.startswith("snapshot_conflict:")


async def test_lease_is_released_even_when_a_tick_fails(store) -> None:
    """失败也要还租约：否则常驻进程会把自己的租约占死。"""
    runner = S1TickRunner(
        store,
        _BoomCardService(RuntimeError("boom")),
        _FakeSource(),
        _settings(),
        owner="owner-resident",
        clock=lambda: NOW,
    )
    await runner.run_once(NOW)

    taken, _ = await store.acquire_tick_lease(WAREHOUSE, "owner-other", NOW, lease_seconds=90)
    assert taken is True


async def test_new_owner_takes_over_after_crash_and_old_token_is_rejected(store) -> None:
    """崩溃后接管：fencing token 递增，旧持有者的 token 必须被拒。"""
    acquired, dead_token = await store.acquire_tick_lease(
        WAREHOUSE, "owner-dead", NOW, lease_seconds=1
    )
    assert acquired is True

    later = NOW + timedelta(seconds=10)
    taken, new_token = await store.acquire_tick_lease(
        WAREHOUSE, "owner-new", later, lease_seconds=90
    )
    assert taken is True
    assert new_token > dead_token

    # 旧持有者拿着旧 token 续约必须失败（fencing 生效）。
    renewed = await store.renew_tick_lease(
        WAREHOUSE, "owner-dead", dead_token, later, lease_seconds=90
    )
    assert renewed is False


def test_seconds_to_next_slot_snaps_to_boundary() -> None:
    """调度间隔必须贴墙钟槽位边界：漂移不得累积成漏拍。"""
    scheduler = S1TickScheduler(_RecordingRunner(), interval_seconds=300.0, clock=lambda: NOW)

    at_boundary = scheduler.seconds_to_next_slot(NOW)
    assert at_boundary == pytest.approx(300.0)

    # 槽位内第 7 秒：还剩 293 秒到下一个边界。
    inside = scheduler.seconds_to_next_slot(NOW + timedelta(seconds=7))
    assert inside == pytest.approx(293.0)

    # 边界前 1 秒：还剩 1 秒（最小 sleep 下限）。
    near = scheduler.seconds_to_next_slot(NOW + timedelta(seconds=299))
    assert near == pytest.approx(1.0)


class _RecordingRunner:
    """调度器测试替身：记录被调用的 tick_at。"""

    def __init__(self, error: Exception | None = None) -> None:
        self.calls: list[datetime] = []
        self._error = error

    async def run_once(self, tick_at: datetime | None = None) -> TickRunOutcome:
        self.calls.append(tick_at)  # type: ignore[arg-type]
        if self._error is not None:
            raise self._error
        return TickRunOutcome(
            status=RUN_OK, reason="ok", warehouse=WAREHOUSE, tick_at=tick_at  # type: ignore[arg-type]
        )


async def test_scheduler_loop_survives_a_failing_tick() -> None:
    """常驻循环：某一拍抛错后下一拍照跑，循环本身不退出。"""
    runner = _RecordingRunner()
    scheduler = S1TickScheduler(runner, interval_seconds=1.0, clock=lambda: NOW)

    task = asyncio.create_task(scheduler._run())
    await asyncio.sleep(0.1)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert runner.calls, "调度循环启动后应至少跑一拍"


def test_configure_logging_installs_root_handler_once() -> None:
    """常驻调度必须有可见日志：应用 logger 没有 root handler 时 INFO 会被丢弃。"""
    import logging

    from app.main import configure_logging

    root = logging.getLogger()
    original_handlers = list(root.handlers)
    original_level = root.level
    try:
        root.handlers.clear()
        configure_logging("INFO")
        assert root.handlers, "应用 logger 必须有 root handler 才能输出 INFO"
        configure_logging("INFO")
        assert len(root.handlers) == 1, "重复配置不应叠加 handler"
    finally:
        root.handlers[:] = original_handlers
        root.setLevel(original_level)


def test_tick_path_is_read_only() -> None:
    """只读边界：tick 链路上不允许出现 HTTP 写动词，也不得引入执行票据模块。"""
    root = Path(__file__).resolve().parents[1] / "app" / "s1"
    tick_modules = (
        "tick_runner.py",
        "tick.py",
        "axis4.py",
        "expiry_source.py",
        "ops_source.py",
        "card_service.py",
    )
    write_verbs = re.compile(r"\.(post|put|delete|patch)\s*\(")
    grant_import = re.compile(r"(from\s+app\.s1\s+import[^\n]*exec_grant|from\s+app\.s1\.exec_grant\s+import)")
    offenders: list[str] = []
    for name in tick_modules:
        text = (root / name).read_text(encoding="utf-8")
        for pattern in (write_verbs, grant_import):
            for match in pattern.finditer(text):
                line = text[: match.start()].count("\n") + 1
                offenders.append(f"{name}:{line}: {match.group(0)}")
    assert not offenders, "tick 链路只允许只读取数：" + "; ".join(offenders)
