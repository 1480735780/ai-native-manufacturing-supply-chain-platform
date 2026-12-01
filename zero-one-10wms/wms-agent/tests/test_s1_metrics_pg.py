"""每日 12 项 KPI 的真实 PG + 端点集成测试（§4.3）。"""

from __future__ import annotations

import os
from datetime import date, datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from app.config import Settings
from app.s1.repository import PostgresS1CardStore
from app.s1.router import router as s1_router
from app.security import Principal, require_principal

WAREHOUSE = "F033"
DAY = date(2026, 11, 29)


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn or "test" not in dsn:
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库")
    return dsn


def _cleanup(dsn: str) -> None:
    import psycopg
    from psycopg.rows import dict_row

    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.transaction():
        conn.execute("DELETE FROM wms_agent.agent_s1_metric_daily WHERE warehouse = %s", (WAREHOUSE,))
        conn.execute(
            """
            DELETE FROM wms_agent.agent_s1_card_events
             WHERE card_id IN (SELECT card_id FROM wms_agent.agent_s1_cards WHERE warehouse = %s)
            """,
            (WAREHOUSE,),
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE warehouse = %s", (WAREHOUSE,))
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_verify_samples WHERE warehouse = %s", (WAREHOUSE,)
        )


@pytest.fixture()
async def store() -> Any:
    dsn = _dsn()
    instance = PostgresS1CardStore(dsn)
    await instance.ensure_schema()
    _cleanup(dsn)
    yield instance
    _cleanup(dsn)


def _settings() -> Settings:
    settings = Settings(_env_file=None)
    settings.scan_warehouses = [WAREHOUSE]
    return settings


def _seed(store: PostgresS1CardStore) -> None:
    """直接落卡与事件：本测试只验证聚合口径，不验证状态机。"""
    import psycopg
    from psycopg.rows import dict_row
    from psycopg.types.json import Jsonb

    created = datetime(2026, 11, 29, 2, 0, tzinfo=timezone.utc)
    with psycopg.connect(store._dsn, row_factory=dict_row) as conn, conn.transaction():
        rows = [
            ("F033-P0-1", "P0", "R3", "CLOSED_HEALED", created),
            ("F033-P0-2", "P0", "R2", "OBSERVING", created + timedelta(hours=1)),
            ("F033-P1-1", "P1", "R3", "PENDING_ACTION", created + timedelta(hours=2)),
        ]
        for card_id, risk, priority, state, at in rows:
            conn.execute(
                """
                INSERT INTO wms_agent.agent_s1_cards
                    (card_id, snapshot_id, warehouse, axis, card_type, priority, risk_level,
                     state, version, fingerprint, plans, created_at, updated_at)
                VALUES (%s, 'F033-SNAP', %s, 'AXIS1', 'WIP_TRAFFIC_LIGHT', %s, %s, %s, 1, %s,
                        '[]'::jsonb, %s, %s)
                """,
                (card_id, WAREHOUSE, priority, risk, state, f"fp-{card_id}", at, at),
            )
        later = {row[0]: row[4] for row in rows}
        events = [
            ("F033-P0-1", 16, "PENDING_ACTION", "CLAIMED", later["F033-P0-1"] + timedelta(seconds=120), {}),
            ("F033-P0-1", 20, "EXECUTING", "VERIFYING", later["F033-P0-1"] + timedelta(seconds=700), {}),
            ("F033-P0-1", 22, "VERIFYING", "CLOSED_HEALED", later["F033-P0-1"] + timedelta(seconds=900), {}),
            ("F033-P0-2", 13, "OBSERVING", "CLAIMED", later["F033-P0-2"] + timedelta(seconds=200), {}),
            ("F033-P1-1", 10, "OBSERVING", "CLOSED_MANUAL", later["F033-P1-1"] + timedelta(seconds=60),
             {"causes": ["DATA_ERROR", "SITE_SPECIAL"]}),
            ("F033-P1-1", 5, "PENDING_ACTION", "FALLBACK_TRIGGERED", later["F033-P1-1"] + timedelta(seconds=600), {}),
            ("F033-P1-1", 15, "FALLBACK_TRIGGERED", "VERIFYING", later["F033-P1-1"] + timedelta(seconds=700), {}),
        ]
        for card_id, rule_no, from_state, to_state, at, extra in events:
            conn.execute(
                """
                INSERT INTO wms_agent.agent_s1_card_events
                    (card_id, from_state, to_state, actor_type, actor_role,
                     idempotency_token, site_causes, created_at)
                VALUES (%s, %s, %s, 'system', 'tick_engine', %s, %s, %s)
                """,
                (
                    card_id,
                    from_state,
                    to_state,
                    f"seed-{card_id}-{rule_no}",
                    Jsonb({"ruleNo": rule_no, **extra}),
                    at,
                ),
            )
        # 对照组样本：SIMPLE 组干预 20 恢复 16、对照 20 恢复 10
        for index in range(40):
            intervened = index < 20
            recovered = (intervened and index % 5 != 0) or (not intervened and index % 2 == 0)
            conn.execute(
                """
                INSERT INTO wms_agent.agent_s1_verify_samples
                    (warehouse, cohort_key, source_ref_id, axis, rule_type, stage, shift,
                     complexity_bucket, load_band, policy_version, intervened, recovered_20m, observed_at)
                VALUES (%s, 'SIMPLE', %s, 'AXIS1', 'WIP', 'DOWN_PICK', 'D', 'SIMPLE', 'NORMAL',
                        'v1', %s, %s, %s)
                """,
                (WAREHOUSE, f"seed-{index}", intervened, recovered, created + timedelta(minutes=index)),
            )


def _app(store: PostgresS1CardStore, principal: Principal) -> FastAPI:
    app = FastAPI()
    app.include_router(s1_router, prefix="/agent")
    app.state.s1_store = store
    app.state.settings = _settings()
    app.dependency_overrides[require_principal] = lambda: principal
    return app


def _client(app: FastAPI) -> AsyncClient:
    return AsyncClient(transport=ASGITransport(app=app), base_url="http://test")


def _principal(
    roles: list[str],
    warehouse_scope: list[str] | None = None,
    token_use: str | None = None,
) -> Principal:
    return Principal(
        user_id="acc-user",
        user_name="acc",
        authorities=tuple(roles),
        token_use=token_use,
        warehouse_scope=tuple(warehouse_scope if warehouse_scope is not None else [WAREHOUSE]),
    )


async def test_collect_day_counts_reads_real_rows(store: PostgresS1CardStore) -> None:
    _seed(store)
    start, end = (
        datetime(2026, 11, 29, 0, 0, tzinfo=timezone.utc),
        datetime(2026, 11, 30, 0, 0, tzinfo=timezone.utc),
    )
    counts = await store.collect_day_counts(warehouse=WAREHOUSE, day_start=start, day_end=end)
    assert counts["cards_total"] == 3
    assert counts["r3_cards"] == 2
    assert counts["fallback_cards"] == 1
    assert counts["verifying_cards"] == 2
    assert counts["approve_events"] == 1
    assert counts["reject_events"] == 1
    assert counts["reject_categories"] == {"DATA_ERROR": 1, "SITE_SPECIAL": 1}
    assert counts["p0_mtta_samples"] == [120.0, 200.0]
    assert counts["p0_mttr_samples"] == [900.0]
    assert counts["control_cohorts"]["SIMPLE"] == (20, 16, 20, 10)


async def test_rollup_writes_all_twelve_keys_and_is_idempotent(
    store: PostgresS1CardStore,
) -> None:
    _seed(store)
    app = _app(store, _principal(["s1_sup"]))
    async with _client(app) as client:
        response = await client.post(
            "/agent/s1/metrics/daily/rollup",
            json={"warehouse": WAREHOUSE, "metric_date": DAY.isoformat()},
        )
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert data["summary"]["measured"] >= 4
    metrics_payload = data["row"]["metrics"]
    # 12 项设计 KPI 之外，metrics 里还带一个 observations 命名空间（F-037）。
    assert len([key for key in metrics_payload if key != "observations"]) == 12
    assert data["row"]["observations"]["channelMapping"]["status"] == "INSUFFICIENT"
    assert metrics_payload["p0_mtta_sec"]["value"] == 160.0
    assert metrics_payload["r3_timeout_fallback_ratio"]["value"] == pytest.approx(0.5)
    assert metrics_payload["net_heal_rate"]["status"] == "OK"

    async with _client(app) as client:
        again = await client.post(
            "/agent/s1/metrics/daily/rollup",
            json={"warehouse": WAREHOUSE, "metric_date": DAY.isoformat()},
        )
    assert again.status_code == 200
    rows = await store.load_metric_daily(
        warehouse=WAREHOUSE, date_from=DAY, date_to=DAY
    )
    assert len(rows) == 1
    assert rows[0]["metric_date"] == DAY


async def test_list_metrics_returns_rows_and_authz(store: PostgresS1CardStore) -> None:
    _seed(store)
    async with _client(_app(store, _principal(["s1_sup"]))) as client:
        await client.post(
            "/agent/s1/metrics/daily/rollup",
            json={"warehouse": WAREHOUSE, "metric_date": DAY.isoformat()},
        )
        listing = await client.get(
            "/agent/s1/metrics/daily", params={"warehouse": WAREHOUSE, "days": 30}
        )
        assert listing.status_code == 200
        body = listing.json()["data"]
        assert body["warehouse"] == WAREHOUSE
        assert body["rows"][0]["metricDate"] == DAY.isoformat()

    async with _client(_app(store, _principal(["s1_ldr"]))) as client:
        denied = await client.get("/agent/s1/metrics/daily", params={"warehouse": WAREHOUSE})
    assert denied.status_code == 403
    assert denied.json()["message"] == "仅调度主管或管理层可查看 KPI 面板"

    async with _client(_app(store, _principal(["s1_sup"]))) as client:
        cross = await client.get("/agent/s1/metrics/daily", params={"warehouse": "W99"})
    assert cross.status_code == 403


async def test_service_token_cannot_rollup(store: PostgresS1CardStore) -> None:
    app = _app(store, _principal(["insp_read"], warehouse_scope=["W01"], token_use="agent_service"))
    async with _client(app) as client:
        response = await client.post("/agent/s1/metrics/daily/rollup", json={})
    assert response.status_code == 403
    assert response.json()["message"] == "服务令牌不可触发 KPI 聚合"


async def test_bad_date_returns_9994(store: PostgresS1CardStore) -> None:
    app = _app(store, _principal(["s1_sup"]))
    async with _client(app) as client:
        response = await client.post(
            "/agent/s1/metrics/daily/rollup", json={"warehouse": WAREHOUSE, "metric_date": "11-29"}
        )
    assert response.status_code == 400
    assert response.json()["code"] == 9994
