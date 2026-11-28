"""S1 抽屉 feed 鉴权、范围与 serverNow 契约。"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest.mock import AsyncMock

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.s1.router import get_s1_store, router
from app.security import Principal, require_principal

NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)


def _app(principal: Principal, store):
    app = FastAPI()
    app.state.settings = SimpleNamespace(scan_warehouses=["W02"])
    app.include_router(router, prefix="/agent")
    app.dependency_overrides[require_principal] = lambda: principal
    app.dependency_overrides[get_s1_store] = lambda: store
    return app


def _store(cards=None):
    return SimpleNamespace(
        scoped_team_codes=AsyncMock(return_value=["TEAM-1"]),
        scoped_customer_codes=AsyncMock(return_value=["C001"]),
        list_drawer_cards=AsyncMock(return_value=(cards or [], NOW)),
    )


def _card():
    return {
        "card_id": "card-1",
        "warehouse": "W02",
        "state": "PENDING_ACTION",
        "escalate_at": NOW + timedelta(seconds=90),
        "fallback_at": NOW + timedelta(seconds=240),
        "claim_deadline_at": NOW - timedelta(seconds=1),
        "verify_due_at": None,
        "formula_trace": ["line-1"],
        "snapshot_summary": {
            "tickAt": NOW.isoformat(),
            "policyVersion": "v1",
            "wip": {"PICK": 999},
            "headcountByStage": {"PICK": 99},
        },
    }


def test_main_app_registers_drawer_feed() -> None:
    from app.main import create_app

    app = create_app()
    assert "/agent/s1/drawer/feed" in app.openapi()["paths"]


def test_management_feed_returns_server_now_and_countdowns() -> None:
    store = _store([_card()])
    principal = Principal("u-1", "manager", ("gly",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 200
    body = response.json()
    assert body["code"] == 10000
    assert body["data"]["serverNow"] == NOW.isoformat()
    assert body["data"]["cards"][0]["sla"] == {
        "escalateInSeconds": 90,
        "fallbackInSeconds": 240,
        "claimInSeconds": 0,
        "verifyInSeconds": None,
    }
    assert body["data"]["cards"][0]["snapshotSummary"]["wip"] == {"PICK": 999}
    store.list_drawer_cards.assert_awaited_once_with(
        warehouse="W02", team_codes=None, cus_codes=None, card_types=None,
        states=["FALLBACK_TRIGGERED", "ESCALATED_RELAPSE"], limit=50, offset=0
    )


def test_team_role_is_filtered_by_team_scope() -> None:
    store = _store()
    principal = Principal("u-2", "leader", ("s1_ldr",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 200
    store.scoped_team_codes.assert_awaited_once_with("u-2", "W02")
    assert store.list_drawer_cards.await_args.kwargs["team_codes"] == ["TEAM-1"]
    assert store.list_drawer_cards.await_args.kwargs["card_types"] == ["STALL_LEADER", "LOW_TRUST_CHECK"]


def test_customer_role_is_filtered_by_customer_scope() -> None:
    store = _store()
    principal = Principal("u-3", "ops", ("s1_ops",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 200
    store.scoped_customer_codes.assert_awaited_once_with("u-3", "W02", "s1_ops")
    assert store.list_drawer_cards.await_args.kwargs["cus_codes"] == ["C001"]
    assert store.list_drawer_cards.await_args.kwargs["card_types"] == [
        "ECON_GRAY", "TTL_NOTICE", "CLEARANCE_PROPOSAL"
    ]


def test_team_feed_redacts_warehouse_snapshot_summary() -> None:
    store = _store([_card()])
    principal = Principal("u-2", "leader", ("s1_ldr",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    summary = response.json()["data"]["cards"][0]["snapshotSummary"]
    assert summary == {"tickAt": NOW.isoformat(), "policyVersion": "v1"}


def test_supervisor_card_type_matrix_is_passed_to_store() -> None:
    store = _store()
    principal = Principal("u-5", "supervisor", ("s1_sup",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 200
    assert store.list_drawer_cards.await_args.kwargs["card_types"] == [
        "STALL_LEADER", "STALL_SUP", "STALL_IT_ESCALATE", "ECON_CUTOFF",
        "ORDER_SPLIT", "WIP_TRAFFIC_LIGHT",
    ]


def test_service_token_is_physically_rejected_before_query() -> None:
    store = _store()
    principal = Principal("agent", "agent-inspector", ("insp_read",), ("W02",), "agent_service")
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 403
    assert response.json()["code"] == 9997
    store.list_drawer_cards.assert_not_awaited()


def test_unknown_role_is_rejected() -> None:
    store = _store()
    principal = Principal("u-4", "finance", ("cw",), ("W02",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 403
    store.list_drawer_cards.assert_not_awaited()


def test_warehouse_scope_mismatch_is_rejected() -> None:
    store = _store()
    principal = Principal("u-1", "manager", ("gly",), ("W01",))
    with TestClient(_app(principal, store)) as client:
        response = client.get("/agent/s1/drawer/feed", params={"warehouse": "W02"})
    assert response.status_code == 403
    store.list_drawer_cards.assert_not_awaited()


def test_missing_store_returns_503() -> None:
    principal = Principal("u-1", "manager", ("gly",), ("W02",))
    with TestClient(_app(principal, None)) as client:
        response = client.get("/agent/s1/drawer/feed")
    assert response.status_code == 503
    assert response.json()["code"] == 9998
