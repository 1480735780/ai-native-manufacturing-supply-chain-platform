"""F-131 S2 端点：401/403/409/503 契约与五角色权限边界（FastAPI TestClient + 真 PG）。

只覆盖 Python 侧 `wms-agent` 的 S2 端点：
- `GET  /agent/s2/manifests`、`GET /agent/s2/manifests/{id}`（V024 只读）；
- `POST /agent/s2/proposals`、`GET /agent/s2/proposals`、`GET /agent/s2/proposals/{id}`；
- `POST /agent/s2/proposals/{id}/revisions`、`POST /agent/s2/proposals/{id}/signatures`。

不切 live、不触发执行。鉴权走 `require_principal` 覆盖（真实 JWT 解析已由既有用例覆盖）。
"""

from __future__ import annotations

import os
from collections.abc import Iterator
from datetime import datetime, timedelta, timezone
from typing import Any

import psycopg
import pytest
from fastapi.testclient import TestClient
from psycopg.rows import dict_row

from app.main import create_app
from app.scan.migrations.runner import apply_migrations_sync
from app.s2.manifest_store import PostgresS2ManifestStore
from app.s2.manifests import build_manifest
from app.s2.proposal_store import PostgresS2ProposalStore
from app.security import Principal, require_principal

WAREHOUSE = "F131T"
SCENARIO = "B"
HASH = "a" * 64
TICK = datetime(2026, 12, 3, 2, 0, tzinfo=timezone.utc)
REFS = [
    {"kind": "java-read", "ref": "GET /stock/s1/reconcile/status", "sha256": "b" * 64, "rows": 7},
    {"kind": "mysql-snapshot", "ref": "wm_to_up_goods@2026-12-03", "sha256": "c" * 64},
]


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        # 未设置 DSN 属于「本机没有测试库」，跳过而不是失败：`init.sh --agent` 不注入该变量。
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库；未设置时跳过真 PG 用例")
    database = dsn.rsplit("/", 1)[-1] if dsn else ""
    if "test" not in database:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT to_regclass('wms_agent.agent_s2_proposals') IS NOT NULL AS present"
        )
        if cur.fetchone()["present"]:
            # 子表有 ON DELETE CASCADE，删父行即可。
            cur.execute(
                "DELETE FROM wms_agent.agent_s2_proposals WHERE warehouse = %s", (WAREHOUSE,)
            )
        cur.execute(
            "SELECT to_regclass('wms_agent.agent_s2_snapshot_manifests') IS NOT NULL AS present"
        )
        if cur.fetchone()["present"]:
            cur.execute(
                "DELETE FROM wms_agent.agent_s2_snapshot_manifests WHERE warehouse = %s",
                (WAREHOUSE,),
            )


@pytest.fixture(scope="module")
def dsn() -> str:
    value = _dsn()
    apply_migrations_sync(value)
    return value


@pytest.fixture(autouse=True)
def _isolate(dsn: str) -> Iterator[None]:
    _cleanup(dsn)
    yield
    _cleanup(dsn)


@pytest.fixture()
def stores(dsn: str) -> tuple[PostgresS2ManifestStore, PostgresS2ProposalStore]:
    return PostgresS2ManifestStore(dsn), PostgresS2ProposalStore(dsn)


def _principal(*roles: str, token_use: str | None = None) -> Principal:
    return Principal(
        user_id=f"user-{roles[0] if roles else 'anon'}",
        user_name="tester",
        authorities=roles,
        token_use=token_use,
    )


def _app(
    stores: tuple[PostgresS2ManifestStore, PostgresS2ProposalStore] | None,
    roles: tuple[str, ...] | None,
):
    app = create_app()
    if roles is not None:
        app.dependency_overrides[require_principal] = lambda: _principal(*roles)
    if stores is not None:
        app.state.s2_manifest_store, app.state.s2_proposal_store = stores
    return app


def _revision(**overrides: Any) -> dict[str, Any]:
    body: dict[str, Any] = {
        "options": [{
            "option_id": "OPT-A",
            "label": "标准上架",
            "target_preconditions": {"bin_id": "B-01-03"},
        }],
        "option_count": 1,
        "fallback_plan": {"mode": "reject_return"},
        "base_preconditions": {"bin_id": "B-01-02", "version": 3},
        "base_precondition_hash": "b" * 64,
        "evidence_items": [{"kind": "java-read", "consistency": "STRONG", "ref": "GET /stock/x"}],
        "rule_hits": [{"code": "B-06"}],
        "rationale": "主渠道不达标但存在可售渠道",
        "candidate_set_hash": "c" * 64,
        "config_hash": HASH,
    }
    body.update(overrides)
    return body


def _proposal_body(**overrides: Any) -> dict[str, Any]:
    body: dict[str, Any] = {
        "warehouse": WAREHOUSE,
        "scenario": SCENARIO,
        "action_code": "SPECIAL_ACCEPT",
        "owner_role": "s1_ops",
        "decision_unit_ids": ["du-1"],
        "subject": {"lot": "L-2026-12-03", "goods": "G1"},
        "snapshot_token": "snap-1",
        "config_hash": HASH,
        "manifest_id": "m-1",
        "required_signoffs": ["ckjl"],
        "veto_roles": ["s2_qa"],
        "revision": _revision(),
    }
    body.update(overrides)
    return body


def _create(client: TestClient, **overrides: Any) -> dict[str, Any]:
    response = client.post("/agent/s2/proposals", json=_proposal_body(**overrides))
    assert response.status_code == 201, response.text
    return response.json()["data"]["proposal"]


# ---------- 401 / 403 / 503 ----------


def test_missing_token_returns_401(stores) -> None:
    client = TestClient(_app(stores, roles=None))
    response = client.get("/agent/s2/proposals", params={"warehouse": WAREHOUSE, "scenario": SCENARIO})
    assert response.status_code == 401
    assert response.json()["code"] == 401


def test_token_without_s2_role_returns_403(stores) -> None:
    client = TestClient(_app(stores, roles=("insp_read",)))
    response = client.get("/agent/s2/proposals", params={"warehouse": WAREHOUSE, "scenario": SCENARIO})
    assert response.status_code == 403
    assert response.json()["code"] == 9997


def test_unconfigured_store_returns_503() -> None:
    app = _app(None, roles=("s1_ops",))
    # `create_app()` 会在 postgres 后端下建好 store；这里显式清空模拟内存后端。
    app.state.s2_manifest_store = None
    app.state.s2_proposal_store = None
    client = TestClient(app)
    response = client.get("/agent/s2/proposals", params={"warehouse": WAREHOUSE, "scenario": SCENARIO})
    assert response.status_code == 503
    assert response.json()["code"] == 9998


# ---------- 建单与幂等 ----------


def test_create_proposal_201_then_replay_200(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    first = client.post("/agent/s2/proposals", json=_proposal_body())
    assert first.status_code == 201, first.text
    data = first.json()["data"]
    assert data["replayed"] is False
    assert data["proposal"]["state"] == "PENDING_APPROVAL"
    assert data["proposal"]["owner_role"] == "s1_ops"

    second = client.post("/agent/s2/proposals", json=_proposal_body())
    assert second.status_code == 200, second.text
    assert second.json()["data"]["replayed"] is True
    assert second.json()["data"]["proposal"]["proposal_id"] == data["proposal"]["proposal_id"]


def test_create_requires_owner_role_in_token(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ldr",)))
    response = client.post("/agent/s2/proposals", json=_proposal_body(owner_role="s1_ops"))
    assert response.status_code == 403
    assert response.json()["code"] == 9997


def test_create_rejects_unknown_action_code(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    response = client.post("/agent/s2/proposals", json=_proposal_body(action_code="RELOCATE"))
    assert response.status_code == 400
    assert response.json()["code"] == 9994


# ---------- 五角色：s2_qa 只能会签/否决 ----------


def test_s2_qa_cannot_approve(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(client)
    qa = TestClient(_app(stores, roles=("s2_qa",)))
    response = qa.post(
        f"/agent/s2/proposals/{proposal['proposal_id']}/signatures",
        json={"kind": "APPROVE_AS_IS", "option_id": "OPT-A"},
    )
    assert response.status_code == 403, response.text
    assert response.json()["code"] == 9997

    # 越权尝试不能留下任何签章，提案仍是待审批。
    detail = client.get(f"/agent/s2/proposals/{proposal['proposal_id']}").json()["data"]
    assert detail["proposal"]["state"] == "PENDING_APPROVAL"
    assert detail["signatures"] == []


def test_non_qa_cannot_veto(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(client)
    supervisor = TestClient(_app(stores, roles=("s1_sup",)))
    response = supervisor.post(
        f"/agent/s2/proposals/{proposal['proposal_id']}/signatures",
        json={"kind": "VETO", "reason_code": "QA_RISK"},
    )
    assert response.status_code == 403, response.text
    assert response.json()["code"] == 9997


def test_veto_by_qa_finalizes_then_signature_conflicts(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(owner)
    pid = proposal["proposal_id"]

    qa = TestClient(_app(stores, roles=("s2_qa",)))
    veto = qa.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "VETO", "reason_code": "QA_RISK", "reason_detail": "温控超限"},
    )
    assert veto.status_code == 201, veto.text
    assert veto.json()["data"]["proposal"]["state"] == "VETOED"

    later = qa.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "SIGN_OFF"},
    )
    assert later.status_code == 409, later.text
    assert later.json()["code"] == 9996


def test_approve_requires_registered_signoffs(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(owner)
    pid = proposal["proposal_id"]

    # 批准只能由提案 owner 角色落章；ckjl 在 Q7 清单里是会签角色。
    approved = owner.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "APPROVE_AS_IS", "option_id": "OPT-A"},
    )
    assert approved.status_code == 201, approved.text
    # Q7 会签未齐前不能变 APPROVED。
    assert approved.json()["data"]["proposal"]["state"] == "PENDING_APPROVAL"

    # 会签角色来自 required_signoffs=['ckjl']，必须由 ckjl 落 SIGN_OFF 才能变 APPROVED。
    manager = TestClient(_app(stores, roles=("ckjl",)))
    signoff = manager.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "SIGN_OFF"},
    )
    assert signoff.status_code == 201, signoff.text
    assert signoff.json()["data"]["proposal"]["state"] == "APPROVED"
    assert signoff.json()["data"]["proposal"]["selected_option_id"] == "OPT-A"


# ---------- 修订与查询 ----------


def test_add_revision_requires_fresh_signoff(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(owner)
    pid = proposal["proposal_id"]

    revision = owner.post(
        f"/agent/s2/proposals/{pid}/revisions",
        json=_revision(
                options=[
                    {
                        "option_id": "OPT-B",
                        "label": "拆批上架",
                        "target_preconditions": {"bin_id": "B-01-04"},
                    }
                ]
            ),
    )
    assert revision.status_code == 201, revision.text
    assert revision.json()["data"]["proposal"]["current_revision"] == 2
    assert revision.json()["data"]["proposal"]["state"] == "PENDING_APPROVAL"


def test_signature_on_missing_proposal_404(stores) -> None:
    client = TestClient(_app(stores, roles=("s2_qa",)))
    response = client.post(
        "/agent/s2/proposals/p2-missing/signatures",
        json={"kind": "VETO", "reason_code": "QA_RISK"},
    )
    assert response.status_code == 404
    assert response.json()["code"] == 9999


def test_list_proposals_filters_state(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    _create(owner)
    response = owner.get(
        "/agent/s2/proposals",
        params={"warehouse": WAREHOUSE, "scenario": SCENARIO, "state": "PENDING_APPROVAL"},
    )
    assert response.status_code == 200, response.text
    assert response.json()["data"]["count"] >= 1

    bad = owner.get(
        "/agent/s2/proposals",
        params={"warehouse": WAREHOUSE, "scenario": SCENARIO, "state": "NOPE"},
    )
    assert bad.status_code == 400


# ---------- V024 Manifest 只读 ----------


def test_manifest_list_and_detail_are_read_only(stores) -> None:
    manifest = build_manifest(
        warehouse=WAREHOUSE,
        scenario="B",
        tick_at=TICK,
        policy_version="v0.1.0-draft",
        policy_hash=HASH,
        source_refs=REFS,
        captured_by="pytest",
    )
    # 存储层只暴露异步 API；端点用例只关心读取，落一行直接用 psycopg，避免和 store 的
    # asyncio 线程池混用。
    with psycopg.connect(_dsn(), row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "INSERT INTO wms_agent.agent_s2_snapshot_manifests"
            " (manifest_id, warehouse, scenario, tick_at, policy_version, policy_hash,"
            "  source_refs, source_count, index_hash, captured_by)"
            " VALUES (%(manifest_id)s, %(warehouse)s, %(scenario)s, %(tick_at)s,"
            " %(policy_version)s, %(policy_hash)s, %(source_refs)s::jsonb, %(source_count)s,"
            " %(index_hash)s, %(captured_by)s)",
            {**manifest, "source_refs": psycopg.types.json.Jsonb(manifest["source_refs"])},
        )

    client = TestClient(_app(stores, roles=("ckjl",)))
    listing = client.get(
        "/agent/s2/manifests",
        params={"warehouse": WAREHOUSE, "scenario": "B", "limit": 10},
    )
    assert listing.status_code == 200, listing.text
    assert listing.json()["data"]["count"] == 1
    assert listing.json()["data"]["items"][0]["manifest_id"] == manifest["manifest_id"]

    detail = client.get(f"/agent/s2/manifests/{manifest['manifest_id']}")
    assert detail.status_code == 200, detail.text
    assert detail.json()["data"]["index_hash"] == manifest["index_hash"]

    missing = client.get("/agent/s2/manifests/m-not-there")
    assert missing.status_code == 404
    assert missing.json()["code"] == 9999


def test_manifest_tick_is_recent_enough_for_listing() -> None:
    # 保证用例里的 TICK 不会因为时间窗过滤而消失（list_recent 不带时间窗）。
    assert datetime.now(timezone.utc) - TICK < timedelta(days=365)


# ---------- 复核补：权限边界与服务端组合哈希 ----------


def test_service_token_cannot_sign(stores, token_factory):
    app = _app(stores, None)
    app.dependency_overrides[require_principal] = lambda: _principal(
        "s1_ops", token_use="agent_service"
    )
    client = TestClient(app)
    response = client.post(
        "/agent/s2/proposals/p2-missing/signatures",
        json={"kind": "APPROVE_AS_IS", "option_id": "OPT-A"},
    )
    assert response.status_code == 403
    assert response.json()["code"] == 9997


def test_service_token_cannot_add_revision(stores):
    app = _app(stores, None)
    app.dependency_overrides[require_principal] = lambda: _principal(
        "s1_ops", token_use="agent_service"
    )
    client = TestClient(app)
    response = client.post(
        "/agent/s2/proposals/p2-missing/revisions", json=_revision()
    )
    assert response.status_code == 403


def test_s2_qa_cannot_add_revision(stores):
    client = TestClient(_app(stores, ("s2_qa",)))
    response = client.post(
        "/agent/s2/proposals/p2-missing/revisions", json=_revision()
    )
    assert response.status_code == 403
    assert "改写" in response.json()["message"]


def test_approval_records_server_side_precondition_hash(stores):
    client = TestClient(_app(stores, ("s1_ops",)))
    created = client.post(
        "/agent/s2/proposals", json=_proposal_body(required_signoffs=[], veto_roles=[])
    )
    assert created.status_code == 201, created.text
    proposal_id = created.json()["data"]["proposal"]["proposal_id"]

    signed = client.post(
        f"/agent/s2/proposals/{proposal_id}/signatures",
        json={"kind": "APPROVE_AS_IS", "option_id": "OPT-A"},
    )
    assert signed.status_code == 201, signed.text
    data = signed.json()["data"]
    assert data["proposal"]["state"] == "APPROVED"
    assert data["signature"]["precondition_hash"] is not None
    assert len(data["signature"]["precondition_hash"]) == 64


def test_manifest_scenario_c_reads_empty(stores):
    client = TestClient(_app(stores, ("s1_sup",)))
    response = client.get(
        "/agent/s2/manifests", params={"warehouse": WAREHOUSE, "scenario": "C"}
    )
    assert response.status_code == 200
    assert response.json()["data"]["items"] == []


# ---------- F-133：预算熔断桶只读端点 ----------


def test_budget_guard_returns_buckets_and_thresholds(dsn: str) -> None:
    import asyncio

    from app.s2.budget_store import PostgresS2BudgetStore

    store = PostgresS2BudgetStore(dsn)
    asyncio.run(
        store.ensure(
            "SCENARIO_DAY", "W0BUD", "B", datetime(2026, 12, 4, 9, tzinfo=timezone.utc)
        )
    )

    app = _app(None, ("s1_ops",))
    app.state.s2_budget_store = store
    client = TestClient(app)
    response = client.get("/agent/s2/budget/guard", params={"warehouse": "W0BUD"})
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert data["count"] >= 1
    assert data["items"][0]["scope_kind"] == "SCENARIO_DAY"
    assert data["thresholds"]["warn"] == 0.80
    assert data["thresholds"]["degrade_scenario_c"] == 0.95
    assert data["thresholds"]["exhausted"] == 1.00


def test_budget_guard_requires_s2_role(stores) -> None:
    client = TestClient(_app(stores, ("s1_cs",)))
    response = client.get("/agent/s2/budget/guard")
    assert response.status_code == 403
    assert response.json()["code"] == 9997


def test_budget_guard_unavailable_without_store(stores) -> None:
    app = _app(stores, ("s1_ops",))
    app.state.s2_budget_store = None
    client = TestClient(app)
    response = client.get("/agent/s2/budget/guard")
    assert response.status_code == 503
    assert response.json()["code"] == 9998


# ---------- live 放行预检（F-138） ----------


def test_readiness_reports_blockers_for_pending_proposal(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    proposal = _create(client)
    pid = proposal["proposal_id"]

    response = client.get(f"/agent/s2/proposals/{pid}/readiness")

    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert data["ready"] is False
    codes = {item["code"] for item in data["blockers"]}
    # 还没批、会签也没齐：两条都必须被点名，而不是只回一句「不行」。
    assert "STATE_NOT_APPROVED:PENDING_APPROVAL" in codes
    assert "SIGNOFFS_MISSING:ckjl" in codes
    assert all(item["message"] for item in data["blockers"])
    # 只读：预检不得改动提案。
    detail = client.get(f"/agent/s2/proposals/{pid}").json()["data"]["proposal"]
    assert detail["state"] == "PENDING_APPROVAL"
    assert detail["version"] == 1


def test_readiness_ready_after_approval_and_signoff(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    pid = _create(owner)["proposal_id"]
    owner.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "APPROVE_AS_IS", "option_id": "OPT-A"},
    )
    manager = TestClient(_app(stores, roles=("ckjl",)))
    manager.post(f"/agent/s2/proposals/{pid}/signatures", json={"kind": "SIGN_OFF"})

    response = owner.get(f"/agent/s2/proposals/{pid}/readiness")

    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert data["ready"] is True, data["blockers"]
    assert data["blockers"] == []
    assert data["proposal"]["state"] == "APPROVED"
    assert data["proposal"]["manifest_id"] == "m-1"


def test_readiness_flags_vetoed_proposal(stores) -> None:
    owner = TestClient(_app(stores, roles=("s1_ops",)))
    pid = _create(owner)["proposal_id"]
    qa = TestClient(_app(stores, roles=("s2_qa",)))
    veto = qa.post(
        f"/agent/s2/proposals/{pid}/signatures",
        json={"kind": "VETO", "reason_code": "QUALITY_RISK"},
    )
    assert veto.status_code == 201, veto.text

    data = owner.get(f"/agent/s2/proposals/{pid}/readiness").json()["data"]

    assert data["ready"] is False
    codes = {item["code"] for item in data["blockers"]}
    assert "VETOED" in codes
    assert "STATE_NOT_APPROVED:VETOED" in codes


def test_readiness_missing_proposal_404(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))

    response = client.get("/agent/s2/proposals/p2-doesnotexist/readiness")

    assert response.status_code == 404
    assert response.json()["code"] == 9999


def test_readiness_requires_s2_role(stores) -> None:
    client = TestClient(_app(stores, roles=("insp_read",)))

    response = client.get("/agent/s2/proposals/p2-any/readiness")

    assert response.status_code == 403
    assert response.json()["code"] == 9997

def test_readiness_summary_aggregates_blockers(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))
    first = _create(client)["proposal_id"]
    second = _create(client, subject={"mode": "other"})["proposal_id"]

    response = client.get(
        f"/agent/s2/readiness/summary?warehouse={WAREHOUSE}&scenario={SCENARIO}"
    )

    assert response.status_code == 200, response.text
    data = response.json()["data"]
    # 契约形状：前端就绪页（F-142）按这组键渲染；键名或类型一变，页面就会整块渲染错。
    assert set(data) == {
        "warehouse", "scenario", "evaluated", "ready", "blocked", "stale_active",
        "counts", "blocked_examples", "budget",
    }
    assert all(set(item) == {"code", "proposals"} for item in data["counts"])
    assert all(set(item) == {"proposal_id", "state", "buckets"} for item in data["blocked_examples"])
    assert data["budget"] == {"state": None, "admission": None}
    assert data["evaluated"] == 2, data
    assert data["ready"] == 0
    assert data["blocked"] == 2
    codes = {item["code"] for item in data["counts"]}
    # 桶必须折叠掉角色/状态参数，否则每个角色各占一列，组合视图就没法看了。
    assert "SIGNOFFS_MISSING" in codes
    assert "STATE_NOT_APPROVED" in codes
    assert not any(":" in code for code in codes)
    assert all(item["proposals"] >= 1 for item in data["counts"])
    examples = {item["proposal_id"] for item in data["blocked_examples"]}
    assert examples == {first, second}
    assert all(item["buckets"] for item in data["blocked_examples"])
    # 只读：预检不得推进任何提案。
    for pid in (first, second):
        detail = client.get(f"/agent/s2/proposals/{pid}").json()["data"]["proposal"]
        assert detail["state"] == "PENDING_APPROVAL"
        assert detail["version"] == 1


def test_readiness_summary_rejects_unknown_scenario(stores) -> None:
    client = TestClient(_app(stores, roles=("s1_ops",)))

    response = client.get(f"/agent/s2/readiness/summary?warehouse={WAREHOUSE}&scenario=A1")

    assert response.status_code == 400, response.text
    assert response.json()["code"] == 9994


def test_readiness_summary_requires_s2_role(stores) -> None:
    client = TestClient(_app(stores, roles=("insp_read",)))

    response = client.get(f"/agent/s2/readiness/summary?warehouse={WAREHOUSE}&scenario={SCENARIO}")

    assert response.status_code == 403, response.text
    assert response.json()["code"] == 9997


def _drop_today_budget(dsn: str) -> None:
    """删掉测试仓库的当日场景桶；用例前后各跑一次，免得上次中断留下的桶影响其它预检用例。"""
    from app.s2.budget import guard_id_for, period_key, utcnow

    guard_id = guard_id_for("SCENARIO_DAY", WAREHOUSE, SCENARIO, period_key("SCENARIO_DAY", utcnow()))
    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute("DELETE FROM wms_agent.agent_s2_budget_guard WHERE guard_id = %s", (guard_id,))


def _client_with_real_budget(dsn: str) -> TestClient:
    """预检端点挂上真实的预算存储（V027），其余 store 与鉴权覆盖同其它用例。"""
    from app.s2.budget_store import PostgresS2BudgetStore

    app = _app((PostgresS2ManifestStore(dsn), PostgresS2ProposalStore(dsn)), ("s1_ops",))
    app.state.s2_budget_store = PostgresS2BudgetStore(dsn)
    return TestClient(app)


def test_readiness_open_bucket_at_allow_tier_adds_no_budget_blocker(dsn: str) -> None:
    """回归：两处预检路由曾把 {B, C} 两场景的准入字典整本传给按字符串判断的 `live_blockers`。

    后果是只要当天开过桶——哪怕档位 NORMAL、准入全是 ALLOW——B 场景提案也全部被判
    「预算不放行」，组合视图里还会多出 ``BUDGET_{'B'`` 这种无法聚合的畸形桶。
    """
    import asyncio

    from app.s2.budget import utcnow

    _drop_today_budget(dsn)
    try:
        from app.s2.budget_store import PostgresS2BudgetStore

        budget = PostgresS2BudgetStore(dsn)
        snapshot = asyncio.run(budget.ensure("SCENARIO_DAY", WAREHOUSE, SCENARIO, utcnow())).snapshot
        snapshot = asyncio.run(budget.consume(snapshot.guard_id, 500))
        assert snapshot.state == "NORMAL"

        client = _client_with_real_budget(dsn)
        proposal_id = _create(client)["proposal_id"]

        summary = client.get(f"/agent/s2/readiness/summary?warehouse={WAREHOUSE}&scenario={SCENARIO}")
        assert summary.status_code == 200, summary.text
        data = summary.json()["data"]
        assert data["budget"] == {"state": "NORMAL", "admission": "ALLOW"}
        assert not any(str(item["code"]).startswith("BUDGET_") for item in data["counts"]), data["counts"]

        detail = client.get(f"/agent/s2/proposals/{proposal_id}/readiness")
        assert detail.status_code == 200, detail.text
        payload = detail.json()["data"]
        assert payload["budget"] == {"state": "NORMAL", "admission": "ALLOW"}
        assert not any(str(item["code"]).startswith("BUDGET_") for item in payload["blockers"]), payload["blockers"]
    finally:
        _drop_today_budget(dsn)


def test_readiness_open_bucket_at_exhausted_tier_lands_clean_budget_degrade_bucket(dsn: str) -> None:
    """打满后缺口码必须是可以按桶聚合的 `BUDGET_DEGRADE…`，不能把准入字典拼进桶名。"""
    import asyncio

    from app.s2.budget import utcnow
    from app.s2.budget_store import PostgresS2BudgetStore

    _drop_today_budget(dsn)
    try:
        budget = PostgresS2BudgetStore(dsn)
        snapshot = asyncio.run(budget.ensure("SCENARIO_DAY", WAREHOUSE, SCENARIO, utcnow())).snapshot
        snapshot = asyncio.run(budget.consume(snapshot.guard_id, snapshot.token_limit))
        assert snapshot.state == "DEGRADED_RULE_ONLY"

        client = _client_with_real_budget(dsn)
        proposal_id = _create(client)["proposal_id"]

        summary = client.get(f"/agent/s2/readiness/summary?warehouse={WAREHOUSE}&scenario={SCENARIO}")
        assert summary.status_code == 200, summary.text
        data = summary.json()["data"]
        assert data["budget"] == {"state": "DEGRADED_RULE_ONLY", "admission": "DEGRADE"}
        budget_counts = [item for item in data["counts"] if item["code"] == "BUDGET_DEGRADE"]
        assert budget_counts == [{"code": "BUDGET_DEGRADE", "proposals": data["evaluated"]}], data["counts"]
        assert all("BUDGET_DEGRADE" in item["buckets"] for item in data["blocked_examples"])
        assert not any("{" in str(item["code"]) for item in data["counts"])

        detail = client.get(f"/agent/s2/proposals/{proposal_id}/readiness")
        assert detail.status_code == 200, detail.text
        codes = [item["code"] for item in detail.json()["data"]["blockers"] if str(item["code"]).startswith("BUDGET_")]
        assert codes == ["BUDGET_DEGRADE（桶档位 DEGRADED_RULE_ONLY）"]
    finally:
        _drop_today_budget(dsn)
