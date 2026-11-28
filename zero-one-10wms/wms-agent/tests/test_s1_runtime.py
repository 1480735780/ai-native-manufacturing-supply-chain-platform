"""F-023 tick 运行链路的基础设施契约：租约 CAS、能力开关、运行熔断闸。"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
from typing import Any

import pytest

from app.s1.repository import PostgresS1CardStore

NOW = datetime(2026, 11, 28, 13, 0, tzinfo=timezone.utc)
WAREHOUSE = "F023"


def _dsn() -> str:
    import os

    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 租约契约")
    if "test" not in dsn.rsplit("/", 1)[-1].split("?")[0].lower():
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test")
    return dsn


def _exec(dsn: str, sql: str, params: tuple[Any, ...] = ()) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn:
        conn.execute(sql, params)


def _cleanup(dsn: str) -> None:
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


async def test_lease_acquire_is_exclusive(store) -> None:
    acquired, token = await store.acquire_tick_lease(WAREHOUSE, "owner-a", NOW, lease_seconds=90)
    assert acquired is True
    assert token >= 1

    other, other_token = await store.acquire_tick_lease(
        WAREHOUSE, "owner-b", NOW, lease_seconds=90
    )
    assert other is False
    assert other_token == 0


async def test_expired_lease_is_taken_over_with_bigger_fencing_token(store) -> None:
    acquired, token = await store.acquire_tick_lease(WAREHOUSE, "owner-a", NOW, lease_seconds=1)
    assert acquired is True

    # 租约过期（模拟持租进程崩溃）：另一个 worker 可以接管，且 fencing_token 必须更大。
    taken, next_token = await store.acquire_tick_lease(
        WAREHOUSE, "owner-b", NOW + timedelta(seconds=5), lease_seconds=90
    )
    assert taken is True
    assert next_token > token


async def test_renew_requires_matching_owner_and_fencing_token(store) -> None:
    _, token = await store.acquire_tick_lease(WAREHOUSE, "owner-a", NOW, lease_seconds=90)
    assert await store.renew_tick_lease(
        WAREHOUSE, "owner-a", token, NOW, lease_seconds=90
    ) is True
    # 换 owner 续约失败。
    assert await store.renew_tick_lease(
        WAREHOUSE, "owner-b", token, NOW, lease_seconds=90
    ) is False
    # 旧 fencing_token 续约失败（防止被接管后继续写）。
    assert await store.renew_tick_lease(
        WAREHOUSE, "owner-a", token + 1, NOW, lease_seconds=90
    ) is False


async def test_release_requires_owner_and_token_then_allows_takeover(store) -> None:
    _, token = await store.acquire_tick_lease(WAREHOUSE, "owner-a", NOW, lease_seconds=90)
    assert await store.release_tick_lease(WAREHOUSE, "owner-b", token, NOW) is False
    assert await store.release_tick_lease(WAREHOUSE, "owner-a", token, NOW) is True

    taken, _ = await store.acquire_tick_lease(WAREHOUSE, "owner-b", NOW, lease_seconds=90)
    assert taken is True


async def test_capability_switches_are_loaded_per_warehouse(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(
        _exec,
        dsn,
        "INSERT INTO wms_agent.agent_s1_capability_switches "
        "(warehouse, capability_key, maturity_stage, execution_mode) "
        "VALUES (%s, 'axis1_cutoff', 'cold_start', 'dry_run'), "
        "(%s, 'axis2_bottleneck', 'shadow', 'dry_run')",
        (WAREHOUSE, WAREHOUSE),
    )
    switches = await store.load_capability_switches(WAREHOUSE)
    assert switches == {"axis1_cutoff": "dry_run", "axis2_bottleneck": "dry_run"}
    assert await store.load_capability_switches("F023-OTHER") == {}


async def test_runtime_guard_exposes_degraded_flag(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(
        _exec,
        dsn,
        "INSERT INTO wms_agent.agent_s1_runtime_guard (warehouse, degraded, degrade_reason) "
        "VALUES (%s, TRUE, %s)",
        (WAREHOUSE, "告警速率超阈"),
    )
    guard = await store.load_runtime_guard(WAREHOUSE)
    assert guard is not None
    assert guard["degraded"] is True
    assert guard["degrade_reason"] == "告警速率超阈"
    assert await store.load_runtime_guard("F023-OTHER") is None
