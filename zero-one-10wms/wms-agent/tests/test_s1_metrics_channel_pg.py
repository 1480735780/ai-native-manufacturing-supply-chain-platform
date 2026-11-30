"""F-037：抽检渠道留痕进入每日 rollup 的真实 PG 用例。"""

from __future__ import annotations

import os
from datetime import date, datetime, timezone
from types import SimpleNamespace
from typing import Any

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from app.config import Settings
from app.s1.repository import PostgresS1CardStore
from app.s1.router import router as s1_router
from app.security import Principal, require_principal

WAREHOUSE = "F037"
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
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_metric_daily WHERE warehouse = %s", (WAREHOUSE,)
        )
        conn.execute(
            "DELETE FROM wms_agent.agent_s1_audit_batches WHERE warehouse = %s", (WAREHOUSE,)
        )
        conn.execute("DELETE FROM wms_agent.agent_s1_cards WHERE warehouse = %s", (WAREHOUSE,))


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


def _app(store: PostgresS1CardStore, principal: Principal) -> FastAPI:
    app = FastAPI()
    app.include_router(s1_router, prefix="/agent")
    app.state.s1_store = store
    app.state.settings = _settings()
    app.dependency_overrides[require_principal] = lambda: principal
    return app


def _client(app: FastAPI) -> AsyncClient:
    return AsyncClient(transport=ASGITransport(app=app), base_url="http://test")


def _principal(roles: list[str]) -> Principal:
    return Principal(
        user_id="acc-user",
        user_name="acc",
        authorities=tuple(roles),
        warehouse_scope=(WAREHOUSE,),
    )


def _seed_audit(store: PostgresS1CardStore) -> None:
    """种一个抽检批次 + 6 条样本：4 条规则命中、2 条未映射、3 条高门槛。"""
    import psycopg
    from psycopg.rows import dict_row
    from psycopg.types.json import Jsonb

    created = datetime(2026, 11, 29, 3, 0, tzinfo=timezone.utc)
    with psycopg.connect(store._dsn, row_factory=dict_row) as conn, conn.transaction():
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_audit_batches
                (batch_id, warehouse, policy_version, sample_target, seed, channel_floor,
                 created_by, created_at)
            VALUES ('F037-AUD-1', %s, 'v1', 6, 7, 0.400, 's1_sup_acc', %s)
            """,
            (WAREHOUSE, created),
        )
        rows = [
            ("F037-AUD-1-E1", "RULE", "MATCH", True),
            ("F037-AUD-1-E2", "RULE", "MATCH", True),
            ("F037-AUD-1-E3", "RULE", "PENDING", True),
            ("F037-AUD-1-E4", "RULE", "PENDING", False),
            ("F037-AUD-1-E5", "UNKNOWN_SOURCE", "PENDING", False),
            ("F037-AUD-1-E6", "UNKNOWN_SOURCE", "PENDING", False),
        ]
        for entity_key, source, verdict, high_gate in rows:
            conn.execute(
                """
                INSERT INTO wms_agent.agent_s1_audit_samples
                    (batch_id, warehouse, stratum, channel, channel_source, entity_key,
                     card_type, predicted_level, is_high_gate, severity, observed_at,
                     reviewer_a, reviewer_a_level, reviewer_a_at, reviewer_b,
                     reviewer_b_level, reviewer_b_at, consensus_level, verdict,
                     attributes, created_at)
                VALUES ('F037-AUD-1', %s, %s, %s, %s, %s, 'LOW_TRUST_CHECK',
                        'low', %s, %s, %s, %s, %s, %s, %s, %s, %s,
                        %s, %s, %s, %s)
                """,
                (
                    WAREHOUSE,
                    f"JD:low:{entity_key}",
                    "JD" if high_gate else "OTHER",
                    source,
                    entity_key,
                    high_gate,
                    "HIGH_GATE" if high_gate else "NORMAL",
                    created,
                    "s1_sup_acc" if verdict != "PENDING" else None,
                    "low" if verdict != "PENDING" else None,
                    created if verdict != "PENDING" else None,
                    "admin" if verdict == "MATCH" else None,
                    "low" if verdict == "MATCH" else None,
                    created if verdict == "MATCH" else None,
                    "low" if verdict == "MATCH" else None,
                    verdict,
                    Jsonb(
                        {
                            "ruleId": "R-1" if source == "RULE" else None,
                            "channelSource": source,
                        }
                    ),
                    created,
                ),
            )


async def test_collect_day_counts_includes_audit_channel_traces(
    store: PostgresS1CardStore,
) -> None:
    _seed_audit(store)
    start = datetime(2026, 11, 29, 0, 0, tzinfo=timezone.utc)
    end = datetime(2026, 11, 30, 0, 0, tzinfo=timezone.utc)
    counts = await store.collect_day_counts(warehouse=WAREHOUSE, day_start=start, day_end=end)
    assert counts["audit_samples"] == 6
    assert counts["audit_batches"] == 1
    assert counts["audit_rule_evaluated_samples"] == 4
    assert counts["audit_unmapped_samples"] == 2
    assert counts["audit_high_gate_samples"] == 3
    assert counts["audit_reviewed_samples"] == 2


async def test_rollup_writes_channel_mapping_observation(
    store: PostgresS1CardStore,
) -> None:
    _seed_audit(store)
    async with _client(_app(store, _principal(["s1_sup"]))) as client:
        response = await client.post(
            "/agent/s1/metrics/daily/rollup",
            json={"warehouse": WAREHOUSE, "metric_date": DAY.isoformat()},
        )
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    # 12 项设计 KPI 一个不能少，也不能被观测键污染。
    assert len([key for key in data["row"]["metrics"] if key != "observations"]) == 12
    mapping = data["row"]["observations"]["channelMapping"]
    assert mapping["samples"] == 6
    assert mapping["unmapped"] == 2
    assert mapping["unknownRatio"] == pytest.approx(0.333333, abs=1e-6)
    assert mapping["ruleEvaluated"] == 4
    assert mapping["configMapEvaluated"] == 2
    assert mapping["highGateSamples"] == 3
    assert mapping["reviewed"] == 2
    assert mapping["status"] == "OK"

    rows = await store.load_metric_daily(warehouse=WAREHOUSE, date_from=DAY, date_to=DAY)
    # 库里按内部 snake_case 存，API 才转 camelCase。
    assert rows[0]["metrics"]["observations"]["channel_mapping"]["samples"] == 6


async def test_list_metrics_exposes_observation_namespace(store: PostgresS1CardStore) -> None:
    _seed_audit(store)
    async with _client(_app(store, _principal(["s1_sup"]))) as client:
        await client.post(
            "/agent/s1/metrics/daily/rollup",
            json={"warehouse": WAREHOUSE, "metric_date": DAY.isoformat()},
        )
        listing = await client.get(
            "/agent/s1/metrics/daily", params={"warehouse": WAREHOUSE, "days": 30}
        )
    assert listing.status_code == 200
    row = listing.json()["data"]["rows"][0]
    assert row["observations"]["channelMapping"]["unknownRatio"] == pytest.approx(
        0.333333, abs=1e-6
    )
    assert row["observations"]["channelMapping"]["target"].startswith("≤ 10%")
