"""F-030 底座 A 批次可信度来源：映射、合并与 tick 影子联动。

三层断言：

1. 纯函数（归一化 / 聚合口径 / 批次合并）——不碰网络也不碰库；
2. 取数（MockTransport 喂网关响应，含业务错误码与脏数据）；
3. 联动（真实 PG 跑一拍：可信度到时出低可信卡，拉不到时只降级不误判）。
"""

from __future__ import annotations

import asyncio
from datetime import date, datetime, timedelta, timezone
from typing import Any

import httpx
import pytest

from app.config import Settings
from app.s1 import axis4
from app.s1.card_service import S1CardService
from app.s1.expiry_source import (
    ExpiryLot,
    ExpirySnapshot,
    ExpirySourceUnavailable,
    apply_lot_trust,
    parse_expiry_rows,
)
from app.s1.ops_source import OpsSnapshot
from app.s1.repository import PostgresS1CardStore
from app.s1.tick_runner import RUN_OK, RUN_SKIPPED, S1TickRunner
from app.s1 import trust_source
from app.s1.trust_source import (
    TRUST_ENDPOINT,
    LotTrustSnapshot,
    LotTrustSource,
    LotTrustSourceUnavailable,
    lot_key,
    normalize_pro_date,
    parse_lot_trust,
)
from app.tools.gateway_client import GatewayClient

NOW = datetime(2026, 11, 30, 10, 0, tzinfo=timezone.utc)
WAREHOUSE = "F030"


# ---------------------------------------------------------------- 纯函数


def test_normalize_pro_date_handles_datetime_and_text() -> None:
    assert normalize_pro_date(datetime(2025, 12, 1, 13, 30)) == "2025-12-01"
    assert normalize_pro_date("2025-12-01T00:00:00") == "2025-12-01"
    assert normalize_pro_date("2025-12-01 08:00:00") == "2025-12-01"
    assert normalize_pro_date(" 2025-12-01 ") == "2025-12-01"
    assert normalize_pro_date(None) == ""
    assert normalize_pro_date("") == ""


def test_parse_lot_trust_maps_levels_and_drops_unknown() -> None:
    rows = [
        {"cusCode": "1250", "goodsId": "123456789", "proData": "2025-12-01", "lotTrustLevel": "HIGH"},
        {"cusCode": "1250", "goodsId": "123456789", "proData": "2026-01-01", "lotTrustLevel": "LOW"},
        {"cusCode": "710500", "goodsId": "RL001", "proData": "2026-03-01", "lotTrustLevel": "UNKNOWN"},
        {"cusCode": "710500", "goodsId": "RL001", "proData": "2025-11-01", "lotTrustLevel": "medium"},
    ]

    levels, unusable = parse_lot_trust(rows)

    assert levels[("1250", "123456789", "2025-12-01")] == axis4.TRUST_HIGH
    assert levels[("1250", "123456789", "2026-01-01")] == axis4.TRUST_LOW
    assert levels[("710500", "RL001", "2025-11-01")] == axis4.TRUST_MEDIUM
    # UNKNOWN 不入表：没有依据的批次不能被当成任何一档。
    assert ("710500", "RL001", "2026-03-01") not in levels
    assert unusable == 0


def test_parse_lot_trust_counts_unusable_rows() -> None:
    rows = [
        {"cusCode": "", "goodsId": "G1", "proData": "2025-12-01", "lotTrustLevel": "HIGH"},
        {"cusCode": "1250", "goodsId": "G1", "proData": "", "lotTrustLevel": "HIGH"},
        {"cusCode": "1250", "goodsId": "G1", "proData": "2025-12-01", "lotTrustLevel": "SOMETHING"},
    ]

    levels, unusable = parse_lot_trust(rows)

    assert levels == {}
    assert unusable == 3


def _lot(*, lot_id: str = "L-1", pro_date: date | None = date(2025, 12, 1), trust: str | None = None) -> ExpiryLot:
    return ExpiryLot(
        lot_id=lot_id,
        goods_id="123456789",
        goods_name="小蓝管",
        cus_code="1250",
        location_code="KW-A-01",
        pallet_id="BIN-A01",
        quantity=10.0,
        expires_at=NOW + timedelta(hours=6),
        remaining_days=0,
        produced_on=pro_date,
        trust_level=trust,
        source_ref="/stock/expiry-warning/query-all",
    )


def test_apply_lot_trust_enriches_matching_lots() -> None:
    lots = (_lot(), _lot(lot_id="L-2", pro_date=date(2026, 1, 1)))

    enriched, matched, unknown = apply_lot_trust(
        lots, {("1250", "123456789", "2025-12-01"): axis4.TRUST_LOW}
    )

    assert matched == 1
    assert unknown == 1
    assert enriched[0].trust_level == axis4.TRUST_LOW
    assert enriched[1].trust_level is None
    # 原批次不被就地修改，避免调用方拿到被悄悄改过的快照。
    assert lots[0].trust_level is None


def test_apply_lot_trust_without_levels_keeps_everything_unknown() -> None:
    lots = (_lot(),)

    enriched, matched, unknown = apply_lot_trust(lots, {})

    assert enriched == lots
    assert matched == 0
    assert unknown == 1


def test_lot_key_normalizes_production_date() -> None:
    assert lot_key(" 1250 ", "123456789", "2025-12-01T00:00:00") == ("1250", "123456789", "2025-12-01")


# ---------------------------------------------------------------- 取数


def _settings() -> Settings:
    settings = Settings(_env_file=None)
    settings.gateway_url = "http://gateway.local"
    return settings


def _client(handler) -> GatewayClient:
    return GatewayClient("http://gateway.local", timeout_seconds=1.0, transport=httpx.MockTransport(handler))


@pytest.fixture(autouse=True)
def _stub_service_token(monkeypatch: pytest.MonkeyPatch) -> None:
    async def _token(settings: Settings, warehouse: str) -> str:
        return "token-abc"

    monkeypatch.setattr(trust_source, "acquire_service_token", _token)


async def test_trust_source_requests_gateway_and_parses() -> None:
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["path"] = request.url.path
        seen["params"] = dict(request.url.params)
        seen["auth"] = request.headers.get("Authorization")
        return httpx.Response(
            200,
            json={
                "code": 10000,
                "message": "ok",
                "data": [
                    {
                        "cusCode": "1250",
                        "goodsId": "123456789",
                        "proData": "2025-12-01",
                        "lotTrustLevel": "HIGH",
                        "rowCount": 2,
                        "sources": "QC,SCAN",
                    }
                ],
            },
        )

    source = LotTrustSource(  # type: ignore[arg-type]
        _client(handler), _settings(), warehouse=WAREHOUSE
    )
    snapshot = await source.fetch(cus_codes=["1250"], now=NOW)

    assert seen["path"] == TRUST_ENDPOINT
    assert seen["params"] == {"cusCode": "1250"}
    assert seen["auth"] == "Bearer token-abc"
    assert snapshot.levels == {("1250", "123456789", "2025-12-01"): axis4.TRUST_HIGH}
    assert snapshot.lots_total == 1
    assert snapshot.warehouse == WAREHOUSE


async def test_trust_source_reports_business_error() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"code": 9999, "message": "boom", "data": None})

    source = LotTrustSource(_client(handler), _settings(), warehouse=WAREHOUSE)  # type: ignore[arg-type]

    with pytest.raises(LotTrustSourceUnavailable) as excinfo:
        await source.fetch(now=NOW)
    assert excinfo.value.reason == "biz_code:9999"


async def test_trust_source_rejects_bad_data() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"code": 10000, "message": "ok", "data": "not-a-list"})

    source = LotTrustSource(_client(handler), _settings(), warehouse=WAREHOUSE)  # type: ignore[arg-type]

    with pytest.raises(LotTrustSourceUnavailable) as excinfo:
        await source.fetch(now=NOW)
    assert excinfo.value.reason == "bad_data"


async def test_trust_source_reports_gateway_failure() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(503, text="upstream down")

    source = LotTrustSource(_client(handler), _settings(), warehouse=WAREHOUSE)  # type: ignore[arg-type]

    with pytest.raises(LotTrustSourceUnavailable) as excinfo:
        await source.fetch(now=NOW)
    assert excinfo.value.reason.startswith("gateway:")


# ---------------------------------------------------------------- 联动（真实 PG）


def _dsn() -> str:
    import os

    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 联动")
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
    _exec(dsn, "DELETE FROM wms_agent.agent_s1_capability_switches WHERE warehouse = %s", (WAREHOUSE,))
    _exec(dsn, "DELETE FROM wms_agent.agent_s1_runtime_guard WHERE warehouse = %s", (WAREHOUSE,))


def _set_axis4(dsn: str, mode: str) -> None:
    _exec(
        dsn,
        "INSERT INTO wms_agent.agent_s1_capability_switches "
        "(warehouse, capability_key, maturity_stage, execution_mode) "
        "VALUES (%s, 'axis4_expiry', 'cold_start', %s) "
        "ON CONFLICT (warehouse, capability_key) DO UPDATE SET execution_mode = EXCLUDED.execution_mode",
        (WAREHOUSE, mode),
    )


def _card_types(dsn: str) -> list[str]:
    import psycopg
    from psycopg.rows import dict_row

    with psycopg.connect(dsn, row_factory=dict_row) as conn:
        rows = conn.execute(
            "SELECT card_type FROM wms_agent.agent_s1_cards WHERE warehouse = %s ORDER BY card_type",
            (WAREHOUSE,),
        ).fetchall()
    return [str(row["card_type"]) for row in rows]


def _tick_settings() -> Settings:
    settings = Settings(_env_file=None)
    settings.s1_tick_enabled = True
    settings.s1_tick_lease_seconds = 90
    settings.s1_tick_heartbeat_seconds = 30
    settings.s1_tick_budget_seconds = 15.0
    settings.s1_tick_headcount_by_stage = {"DOWN_PICK": 3, "IN_TRANSIT": 2, "LOAD_RECHECK": 2}
    settings.s1_tick_base_rate_per_minute = 1.0
    settings.s1_tick_policy_version = "v1"
    settings.s1_tick_cold_start = False
    return settings


class _FakeOps:
    def __init__(self) -> None:
        self.calls = 0

    @property
    def warehouse(self) -> str:
        return WAREHOUSE

    async def fetch(self) -> OpsSnapshot:
        self.calls += 1
        return OpsSnapshot(
            warehouse=WAREHOUSE,
            observed_at=NOW,
            wip={"DOWN_PICK": 10.0, "IN_TRANSIT": 4.0, "LOAD_RECHECK": 1.0},
            in_flight=(),
            recent_event_count=3,
            today_event_count=9,
            notes={},
        )


class _FakeExpiry:
    def __init__(self, *, lots: tuple[ExpiryLot, ...]) -> None:
        self._lots = lots
        self.calls = 0

    @property
    def warehouse(self) -> str:
        return WAREHOUSE

    async def fetch(self, *, now: datetime | None = None) -> ExpirySnapshot:
        self.calls += 1
        return ExpirySnapshot(
            warehouse=WAREHOUSE,
            observed_at=NOW,
            lots=self._lots,
            rows_total=len(self._lots),
            skipped_rows=0,
            status="ok",
            notes={},
        )


class _FakeTrust:
    def __init__(self, *, levels: dict[tuple[str, str, str], str] | None = None, error: Exception | None = None) -> None:
        self._levels = levels or {}
        self._error = error
        self.calls = 0
        self.cus_codes: list[list[str]] = []

    @property
    def warehouse(self) -> str:
        return WAREHOUSE

    async def fetch(
        self, *, cus_codes: Any = (), now: datetime | None = None
    ) -> LotTrustSnapshot:
        self.calls += 1
        self.cus_codes.append(list(cus_codes))
        if self._error is not None:
            raise self._error
        return LotTrustSnapshot(
            warehouse=WAREHOUSE,
            fetched_at=NOW,
            levels=dict(self._levels),
            lots_total=len(self._levels),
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


async def test_runner_emits_low_trust_card_when_source_matched(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_set_axis4, dsn, "dry_run")
    expiry = _FakeExpiry(lots=(_lot(),))
    trust = _FakeTrust(levels={("1250", "123456789", "2025-12-01"): axis4.TRUST_LOW})
    runner = S1TickRunner(
        store,
        S1CardService(store),
        _FakeOps(),  # type: ignore[arg-type]
        _tick_settings(),
        expiry_source=expiry,  # type: ignore[arg-type]
        trust_source=trust,  # type: ignore[arg-type]
        owner="owner-f030",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)

    assert outcome.status == RUN_OK
    assert trust.calls == 1
    assert trust.cus_codes == [["1250"]]
    types = await asyncio.to_thread(_card_types, dsn)
    assert "TTL_NOTICE" in types
    assert "LOW_TRUST_CHECK" in types


async def test_runner_keeps_cardless_low_trust_when_source_unavailable(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_set_axis4, dsn, "dry_run")
    trust = _FakeTrust(error=LotTrustSourceUnavailable("gateway:http_503"))
    runner = S1TickRunner(
        store,
        S1CardService(store),
        _FakeOps(),  # type: ignore[arg-type]
        _tick_settings(),
        expiry_source=_FakeExpiry(lots=(_lot(),)),  # type: ignore[arg-type]
        trust_source=trust,  # type: ignore[arg-type]
        owner="owner-f030",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)

    assert outcome.status == RUN_OK
    types = await asyncio.to_thread(_card_types, dsn)
    # 到期提醒照出（有真实到期日），低可信卡不出（没有来源依据）。
    assert "TTL_NOTICE" in types
    assert "LOW_TRUST_CHECK" not in types
    assert any("可信度数据源不可用" in warning for warning in outcome.warnings)


async def test_runner_skips_axis4_sources_when_switch_disabled(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_set_axis4, dsn, "disabled")
    expiry = _FakeExpiry(lots=(_lot(),))
    trust = _FakeTrust(levels={("1250", "123456789", "2025-12-01"): axis4.TRUST_LOW})
    runner = S1TickRunner(
        store,
        S1CardService(store),
        _FakeOps(),  # type: ignore[arg-type]
        _tick_settings(),
        expiry_source=expiry,  # type: ignore[arg-type]
        trust_source=trust,  # type: ignore[arg-type]
        owner="owner-f030",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)

    assert outcome.status == RUN_OK
    # 开关关着就不该为影子付两次网关调用。
    assert expiry.calls == 0
    assert trust.calls == 0
    types = await asyncio.to_thread(_card_types, dsn)
    assert "TTL_NOTICE" not in types
    assert "LOW_TRUST_CHECK" not in types


async def test_runner_survives_expiry_source_failure(store) -> None:
    dsn = _dsn()
    await asyncio.to_thread(_set_axis4, dsn, "dry_run")
    trust = _FakeTrust()

    class _BrokenExpiry(_FakeExpiry):
        async def fetch(self, *, now: datetime | None = None) -> ExpirySnapshot:  # type: ignore[override]
            self.calls += 1
            raise ExpirySourceUnavailable("source:error:http_503")

    runner = S1TickRunner(
        store,
        S1CardService(store),
        _FakeOps(),  # type: ignore[arg-type]
        _tick_settings(),
        expiry_source=_BrokenExpiry(lots=()),  # type: ignore[arg-type]
        trust_source=trust,  # type: ignore[arg-type]
        owner="owner-f030",
        clock=lambda: NOW,
    )

    outcome = await runner.run_once(NOW)

    assert outcome.status == RUN_OK
    assert trust.calls == 0
    types = await asyncio.to_thread(_card_types, dsn)
    assert types == []
    assert any("效期数据源不可用" in warning for warning in outcome.warnings)


def test_parse_expiry_rows_leaves_trust_unknown() -> None:
    rows = [
        {
            "id": "HIS-STOCK-001",
            "cusCode": "1250",
            "goodsId": "123456789",
            "shpMingCheng": "小蓝管",
            "kuWeiBianMa": "KW-A-01",
            "binId": "BIN-A01",
            "baseGoodscount": 120,
            "dqr": "2026-11-26",
            "resDate": -3,
            "goodsProData": "2025-12-01",
            "bzhiQi": 360,
        }
    ]

    lots, skipped = parse_expiry_rows(rows, today=date(2026, 11, 29))

    assert skipped == 0
    assert lots[0].trust_level is None
    assert lots[0].produced_on == date(2025, 12, 1)
