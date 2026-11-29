"""TBD-1 退出证据：真实 PG + 端点集成测试。"""

from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from app.config import Settings
from app.s1.repository import PostgresS1CardStore
from app.s1.router import router as s1_router
from app.security import Principal, require_principal

WAREHOUSE = "F035"
BASE = datetime(2026, 11, 1, 4, 0, tzinfo=timezone.utc)


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn or "test" not in dsn:
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库")
    return dsn


def _cleanup(dsn: str) -> None:
    import psycopg

    with psycopg.connect(dsn) as conn, conn.transaction():
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_backtest_samples WHERE warehouse = %s", (WAREHOUSE,)
        )


@pytest.fixture()
async def store() -> Any:
    dsn = _dsn()
    instance = PostgresS1CardStore(dsn)
    await instance.ensure_schema()
    _cleanup(dsn)
    yield instance
    _cleanup(dsn)


def _seed(store: PostgresS1CardStore, *, multiplier: float = 1.1, per_bucket: int = 120) -> None:
    """15 天 × 3 桶 × 120 条；全部 EXPLICIT_SCAN（V018 约束：只有显式扫描才允许有实测时长）；
    2 个峰值日；MAPE 由 multiplier 控制。"""
    import psycopg

    with psycopg.connect(store._dsn) as conn, conn.transaction():
        for bucket in ("SIMPLE", "NORMAL", "COMPLEX"):
            for i in range(per_bucket):
                actual = 100.0 + i
                conn.execute(
                    """
                    INSERT INTO wms_agent.agent_s1_backtest_samples
                        (warehouse, entity_type, entity_id, stage, attempt_seq, complexity_bucket,
                         predicted_duration_sec, actual_duration_sec, is_peak_day, start_source,
                         occurred_at)
                    VALUES (%s, 'task', %s, 'DOWN_PICK', 1, %s, %s, %s, %s, %s, %s)
                    """,
                    (
                        WAREHOUSE,
                        f"{bucket}-{i}",
                        bucket,
                        actual * multiplier,
                        actual,
                        (i % 15) in (0, 10),
                        # 约束 chk_s1_backtest_actual_requires_explicit_scan 要求实测时长只能来自显式扫描
                        "EXPLICIT_SCAN",
                        BASE + timedelta(days=i % 15),
                    ),
                )


def _principal(
    roles: list[str] | None = None,
    *,
    warehouse_scope: list[str] | None = None,
    token_use: str | None = None,
) -> Principal:
    return Principal(
        user_id="u-f035",
        user_name="s1_sup_acc",
        authorities=roles or ["s1_sup"],
        warehouse_scope=[WAREHOUSE] if warehouse_scope is None else warehouse_scope,
        token_use=token_use,
    )


def _app(store: PostgresS1CardStore, principal: Principal) -> FastAPI:
    app = FastAPI()
    app.include_router(s1_router, prefix="/agent")
    app.state.settings = Settings(_env_file=None)
    app.state.settings.scan_warehouses = [WAREHOUSE]
    app.state.s1_store = store
    app.dependency_overrides[require_principal] = lambda: principal
    return app


def _client(app: FastAPI) -> AsyncClient:
    return AsyncClient(transport=ASGITransport(app=app), base_url="http://test")


async def test_empty_table_reports_insufficient(store: PostgresS1CardStore) -> None:
    async with _client(_app(store, _principal())) as client:
        response = await client.get("/agent/s1/backtest/exit-evidence", params={"warehouse": WAREHOUSE})

    body = response.json()
    assert response.status_code == 200, body
    data = body["data"]
    assert data["status"] == "INSUFFICIENT"
    assert data["samples"] == 0
    assert any("没有带预测与实际时长的样本" in reason for reason in data["reasons"])


async def test_healthy_samples_reach_exit_evidence(store: PostgresS1CardStore) -> None:
    _seed(store)
    async with _client(_app(store, _principal())) as client:
        response = await client.get("/agent/s1/backtest/exit-evidence", params={"warehouse": WAREHOUSE})

    data = response.json()["data"]
    assert data["status"] == "OK", data["reasons"]
    assert data["samples"] == 360
    assert data["spanDays"] == 15
    assert data["peakDays"] == 2
    assert data["explicitScanRatio"] == pytest.approx(1.0)
    assert [bucket["samples"] for bucket in data["buckets"]] == [120, 120, 120]
    assert all(bucket["mape"] == pytest.approx(0.1, abs=1e-3) for bucket in data["buckets"])


async def test_biased_predictions_fail(store: PostgresS1CardStore) -> None:
    _seed(store, multiplier=3.0)
    async with _client(_app(store, _principal())) as client:
        response = await client.get("/agent/s1/backtest/exit-evidence", params={"warehouse": WAREHOUSE})

    data = response.json()["data"]
    assert data["status"] == "FAIL"
    assert any("MAPE" in reason for reason in data["reasons"])


async def test_endpoint_rejects_unprivileged_callers(store: PostgresS1CardStore) -> None:
    cases = (
        (_principal(["s1_ldr"]), WAREHOUSE, "仅调度主管或管理层"),
        (_principal(["agent_service"], token_use="agent_service"), WAREHOUSE, "服务令牌"),
        # check_warehouse_scope 先判配置范围，再判令牌范围
        (_principal(warehouse_scope=["W99"]), "W99", "仓库 W99 不在允许范围内"),
        (_principal(warehouse_scope=["W99"]), WAREHOUSE, "令牌仓库范围不包含 F035"),
    )
    for principal, requested, message in cases:
        async with _client(_app(store, principal)) as client:
            response = await client.get(
                "/agent/s1/backtest/exit-evidence", params={"warehouse": requested}
            )
        assert response.status_code in (200, 403), response.text
        assert response.json()["message"].startswith(message), response.json()
