"""F-031 TBD-3 抽检协议：真实 PG 落库与端点契约。

这些用例连真实测试库（`WMS_AGENT_TEST_DB_URL`，库名必须含 test），
只写 `wms_agent.agent_s1_audit_*` 审计表，不触碰任何业务库存表。
"""

from __future__ import annotations

import os
from datetime import date, datetime, timedelta, timezone
from typing import Any

import httpx
import psycopg
import pytest
from fastapi import FastAPI
from psycopg.rows import dict_row

from app.config import Settings
from app.s1 import audit, axis4
from app.s1.expiry_source import ExpirySnapshot
from app.s1.repository import PostgresS1CardStore
from app.s1.router import router as s1_router
from app.s1.trust_source import LotTrustSnapshot
from app.security import Principal, require_principal

WAREHOUSE = "F031"
NOW = datetime(2026, 11, 30, 1, 0, tzinfo=timezone.utc)


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        # `init.sh --agent` 不注入 DSN：没有测试库时跳过，而不是把门禁打红。
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库；未设置时跳过真 PG 用例")
    database = dsn.rsplit("/", 1)[-1] if dsn else ""
    if "test" not in database:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    # 迁移未执行时表还不存在；用 to_regclass 先探测，避免首跑就报 UndefinedTable。
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT to_regclass('wms_agent.agent_s1_audit_samples') IS NOT NULL AS present"
        )
        if not cur.fetchone()["present"]:
            return
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_audit_samples WHERE warehouse = %s",
            (WAREHOUSE,),
        )
        cur.execute(
            "DELETE FROM wms_agent.agent_s1_audit_batches WHERE warehouse = %s",
            (WAREHOUSE,),
        )


@pytest.fixture
async def store() -> Any:
    dsn = _dsn()
    _cleanup(dsn)
    value = PostgresS1CardStore(dsn)
    await value.ensure_schema()
    try:
        yield value
    finally:
        _cleanup(dsn)


def _settings(**overrides: Any) -> Settings:
    settings = Settings(_env_file=None)
    settings.scan_warehouses = [WAREHOUSE]
    settings.service_warehouse = WAREHOUSE
    settings.s1_audit_sample_target = 10
    settings.s1_audit_channel_floor = 0.4
    settings.s1_audit_channel_map = {"1250": "JD", "710500": "TMALL"}
    for key, value in overrides.items():
        setattr(settings, key, value)
    return settings


def _lot(
    lot_id: str,
    cus_code: str,
    *,
    remaining_days: float,
    trust: str | None,
    location: str = "KW-A-01",
) -> axis4.ExpiryLot:
    return axis4.ExpiryLot(
        lot_id=lot_id,
        goods_id=f"G-{lot_id}",
        goods_name=f"商品{lot_id}",
        cus_code=cus_code,
        location_code=location,
        pallet_id="P1",
        quantity=1.0,
        expires_at=NOW + timedelta(days=int(remaining_days)),
        remaining_days=float(remaining_days),
        produced_on=date(2026, 1, 1),
        shelf_life_days=360,
        trust_level=trust,
    )


def _pool() -> tuple[axis4.ExpiryLot, ...]:
    """4 个京东 + 2 个猫超 + 4 个其它渠道，覆盖 5 个分层。"""
    lots = [
        _lot(f"JD-{i}", "1250", remaining_days=3 + i, trust=axis4.TRUST_HIGH)
        for i in range(4)
    ]
    lots += [
        _lot(f"TM-{i}", "710500", remaining_days=2 + i, trust=axis4.TRUST_MEDIUM)
        for i in range(2)
    ]
    lots += [
        _lot(f"OT-{i}", "X00001", remaining_days=4 + i, trust=axis4.TRUST_LOW)
        for i in range(4)
    ]
    return tuple(lots)


class _FakeExpiry:
    def __init__(self, lots: tuple[axis4.ExpiryLot, ...]) -> None:
        self.lots = lots
        self.calls = 0

    async def fetch(self, *, now: datetime | None = None) -> ExpirySnapshot:
        self.calls += 1
        return ExpirySnapshot(
            warehouse=WAREHOUSE,
            observed_at=now or NOW,
            lots=self.lots,
            rows_total=len(self.lots),
            skipped_rows=0,
            status="ok",
            notes={},
        )


class _FakeTrust:
    def __init__(self) -> None:
        self.calls: list[list[str]] = []

    async def fetch(
        self, *, cus_codes: Any = (), now: datetime | None = None
    ) -> LotTrustSnapshot:
        self.calls.append(list(cus_codes))
        return LotTrustSnapshot(
            warehouse=WAREHOUSE,
            fetched_at=now or NOW,
            levels={},
            lots_total=0,
        )


def _principal(
    user: str = "sup1",
    *,
    authorities: tuple[str, ...] = ("s1_sup",),
    token_use: str | None = None,
    scope: tuple[str, ...] = (WAREHOUSE,),
) -> Principal:
    return Principal(
        user_id=f"U-{user}",
        user_name=user,
        authorities=list(authorities),
        warehouse_scope=list(scope),
        token_use=token_use,
        warnings=[],
    )


def _holder(user: str = "sup1") -> dict[str, Principal]:
    """可切换当前请求人：双人复核要用不同令牌，但复用同一个 app。"""
    return {"principal": _principal(user)}


def _client(
    store: Any,
    settings: Settings,
    expiry: Any,
    trust: Any,
    holder: dict[str, Principal],
) -> httpx.AsyncClient:
    app = FastAPI()
    app.state.s1_store = store
    app.state.settings = settings
    app.state.s1_expiry_source = expiry
    app.state.s1_trust_source = trust
    app.include_router(s1_router, prefix="/agent")
    app.dependency_overrides[require_principal] = lambda: holder["principal"]
    return httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://agent.test"
    )


async def _create_batch(
    client: httpx.AsyncClient, *, target: int = 10, seed: int = 7
) -> dict[str, Any]:
    response = await client.post(
        "/agent/s1/audit/batches",
        json={"warehouse": WAREHOUSE, "target": target, "seed": seed},
    )
    return response


async def _batch_samples(
    client: httpx.AsyncClient, batch_id: str
) -> list[dict[str, Any]]:
    response = await client.get(
        f"/agent/s1/audit/batches/{batch_id}", params={"warehouse": WAREHOUSE}
    )
    assert response.status_code == 200, response.text
    return response.json()["data"]["samples"]


async def test_create_batch_persists_samples_and_strata(store: Any) -> None:
    settings = _settings()
    expiry, trust = _FakeExpiry(_pool()), _FakeTrust()
    async with _client(store, settings, expiry, trust, _holder()) as client:
        response = await _create_batch(client)
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        assert data["inserted"] == 10
        assert data["sampleStats"]["selected"] == 10
        assert data["sampleStats"]["floorMet"] is True
        assert data["sampleStats"]["shortfall"] == 0
        samples = await _batch_samples(client, data["batchId"])
        assert len(samples) == 10
        assert {row["stratum"] for row in samples} == {
            "JD:high:CLEARANCE_PROPOSAL",
            "TMALL:medium:CLEARANCE_PROPOSAL",
            "OTHER:low:LOW_TRUST_CHECK",
        }


async def test_high_gate_floor_shortfall_falls_back_and_is_reported(store: Any) -> None:
    """高门槛真实单不足下限时按小样本兜底，并把「配比未达」如实写进统计。"""
    settings = _settings()
    few_strict = (
        _lot("JD-0", "1250", remaining_days=3, trust=axis4.TRUST_HIGH),
        _lot("JD-1", "1250", remaining_days=4, trust=axis4.TRUST_HIGH),
        *[
            _lot(f"OT-{i}", "X00001", remaining_days=5 + i, trust=axis4.TRUST_LOW)
            for i in range(6)
        ],
    )
    async with _client(
        store, settings, _FakeExpiry(few_strict), _FakeTrust(), _holder()
    ) as client:
        response = await _create_batch(client, target=8)
        assert response.status_code == 200, response.text
        stats = response.json()["data"]["sampleStats"]
        assert stats["fallbackUsed"] is True
        assert stats["floorMet"] is False
        assert "高门槛渠道样本不足" in stats["fallbackReason"]
        assert "小样本兜底" in stats["fallbackReason"]


async def test_channel_rules_endpoint_exposes_rules_and_rejects_others(
    store: Any,
) -> None:
    """渠道规则只读端点：管理/主管可见，服务令牌与班组拒绝。"""
    settings = _settings()
    holder = _holder()
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), holder
    ) as client:
        response = await client.get("/agent/s1/audit/channel-rules")
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        assert data["source"] == "CONFIG_MAP"
        assert data["ruleCount"] >= 1
        assert data["unmappedPolicy"].startswith("未命中一律 OTHER")

        holder["principal"] = _principal("svc", token_use="agent_service")
        service = await client.get("/agent/s1/audit/channel-rules")
        assert service.status_code == 403
        assert "服务令牌" in service.json()["message"]

        holder["principal"] = _principal("ldr1", authorities=("s1_ldr",))
        leader = await client.get("/agent/s1/audit/channel-rules")
        assert leader.status_code == 403
        assert "仅调度主管或管理层" in leader.json()["message"]


async def test_two_reviewers_record_verdict_and_summary(store: Any) -> None:
    settings = _settings()
    expiry, trust = _FakeExpiry(_pool()), _FakeTrust()
    holder = _holder()
    async with _client(store, settings, expiry, trust, holder) as client:
        created = (await _create_batch(client)).json()["data"]
        batch_id = created["batchId"]
        samples = await _batch_samples(client, batch_id)
        target = next(row for row in samples if row["predicted_level"] == "high")

        first = await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "low"},
        )
        assert first.status_code == 200, first.text
        assert first.json()["data"]["sample"]["verdict"] == audit.VERDICT_PENDING

        repeat = await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "low"},
        )
        assert repeat.status_code == 400
        assert "必须由不同的人完成" in repeat.json()["message"]

        holder["principal"] = _principal("sup2")
        second = await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "low"},
        )
        assert second.status_code == 200, second.text
        body = second.json()["data"]
        assert body["sample"]["verdict"] == audit.VERDICT_MISMATCH
        assert body["summary"]["reviewed"] == 1
        assert body["summary"]["accuracy"] == 0.0
        assert body["summary"]["severeMiss"] == 1
        # 样本不足时仍可能因为「严重漏保护」硬失败：这是刻意的优先级（硬失败优先）。
        assert body["summary"]["status"] == audit.STATUS_FAIL


async def test_conflict_requires_third_party_adjudication(store: Any) -> None:
    settings = _settings()
    holder = _holder()
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), holder
    ) as client:
        created = (await _create_batch(client)).json()["data"]
        samples = await _batch_samples(client, created["batchId"])
        target = next(row for row in samples if row["predicted_level"] == "high")

        await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "high"},
        )
        holder["principal"] = _principal("sup2")
        conflict = await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "low"},
        )
        assert conflict.json()["data"]["sample"]["verdict"] == audit.VERDICT_CONFLICT

        holder["principal"] = _principal("sup3")
        adjudicated = await client.post(
            f"/agent/s1/audit/samples/{target['sample_id']}/review",
            json={"level": "high", "adjudicate": True},
        )
        assert adjudicated.status_code == 200, adjudicated.text
        sample = adjudicated.json()["data"]["sample"]
        assert sample["verdict"] == audit.VERDICT_MATCH
        assert sample["consensus_level"] == "high"


async def test_audit_endpoints_reject_service_token_and_wrong_role(store: Any) -> None:
    settings = _settings()
    service = _principal("svc", authorities=("insp_read",), token_use="agent_service")
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), {"principal": service}
    ) as client:
        response = await _create_batch(client)
        assert response.status_code == 403
        assert "服务令牌" in response.json()["message"]

    leader = _principal("ldr", authorities=("s1_ldr",))
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), {"principal": leader}
    ) as client:
        response = await _create_batch(client)
        assert response.status_code == 403
        assert "仅调度主管或管理层" in response.json()["message"]

    out_of_scope = _principal("sup9", scope=("W99",))
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), {"principal": out_of_scope}
    ) as client:
        response = await _create_batch(client)
        assert response.status_code == 403
        assert "令牌仓库范围不包含" in response.json()["message"]


async def test_shadow_window_reports_insufficient_for_single_day(store: Any) -> None:
    settings = _settings()
    holder = _holder()
    async with _client(
        store, settings, _FakeExpiry(_pool()), _FakeTrust(), holder
    ) as client:
        created = (await _create_batch(client)).json()["data"]
        samples = await _batch_samples(client, created["batchId"])
        for row in samples[:2]:
            holder["principal"] = _principal("sup1")
            await client.post(
                f"/agent/s1/audit/samples/{row['sample_id']}/review",
                json={"level": row["predicted_level"]},
            )
            holder["principal"] = _principal("sup2")
            await client.post(
                f"/agent/s1/audit/samples/{row['sample_id']}/review",
                json={"level": row["predicted_level"]},
            )
        response = await client.get(
            "/agent/s1/audit/shadow-window",
            params={"warehouse": WAREHOUSE, "days": 7},
        )
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        assert data["observedDays"] == 1
        assert data["status"] == audit.STATUS_INSUFFICIENT


async def test_duplicate_batch_id_is_rejected(store: Any) -> None:
    candidates = audit.build_candidates(
        _pool(), channel_map={"1250": "JD", "710500": "TMALL"}, now=NOW
    )
    samples, _stats = audit.stratified_sample(candidates, target=10, seed=3)
    await store.create_audit_batch(
        batch_id="AUD-F031-DUP",
        warehouse=WAREHOUSE,
        policy_version="v1",
        sample_target=10,
        seed=3,
        channel_floor=0.4,
        created_by="tester",
        attributes={"warnings": []},
        samples=samples,
    )
    with pytest.raises(Exception) as captured:
        await store.create_audit_batch(
            batch_id="AUD-F031-DUP",
            warehouse=WAREHOUSE,
            policy_version="v1",
            sample_target=10,
            seed=3,
            channel_floor=0.4,
            created_by="tester",
            attributes={"warnings": []},
            samples=samples,
        )
    assert "抽检批次已存在" in str(captured.value)
