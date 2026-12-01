"""F-077：恢复台的只读步骤视图（`GET /agent/s1/executions/{id}/steps`）。

这里不连 PG：被测的是路由的判定与序列化。真库读写路径已由
`tests/test_s1_execution_steps.py`（F-054）覆盖，本文件只钉「谁能看、看不到时说什么、
字段怎么出」。
"""

from __future__ import annotations

from types import SimpleNamespace

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.s1 import router as s1_router
from app.s1.execution_steps import StepRow
from app.security import Principal, require_principal

PATH = "/agent/s1/executions/EX-1/steps"


class _FakeStore:
    def __init__(self, rows=None, error: Exception | None = None) -> None:
        self.rows = list(rows or [])
        self.error = error
        self.calls: list[str] = []

    async def steps(self, execution_id: str):
        self.calls.append(execution_id)
        if self.error is not None:
            raise self.error
        return list(self.rows)


def _row(seq: int, status: str = "SUCCEEDED", *, code: str | None = None) -> StepRow:
    return StepRow(
        execution_id="EX-1",
        step_seq=seq,
        action_code=f"STEP_{seq}",
        status=status,
        idempotency_key=f"S1:{seq}",
        error_code=code,
        error_message=None if code is None else "boom",
    )


def _client(store, principal: Principal | None = None, *, warehouses=("W01",)) -> TestClient:
    app = FastAPI()
    app.include_router(s1_router.router, prefix="/agent")
    app.state.s1_execution_step_store = store
    app.state.settings = SimpleNamespace(scan_warehouses=list(warehouses))
    app.dependency_overrides[require_principal] = lambda: principal or Principal(
        user_id="u1", user_name="sup", authorities=("s1_sup",), warehouse_scope=("W01",)
    )
    return TestClient(app)


def test_returns_steps_in_camel_case() -> None:
    store = _FakeStore([_row(1), _row(2, "FAILED", code="E_TIMEOUT")])
    with _client(store) as client:
        resp = client.get(PATH)
    assert resp.status_code == 200
    body = resp.json()
    assert body["code"] == 10000
    data = body["data"]
    assert data["executionId"] == "EX-1"
    assert data["stepCount"] == 2
    assert [item["stepSeq"] for item in data["steps"]] == [1, 2]
    assert data["steps"][0]["actionCode"] == "STEP_1"
    assert data["steps"][0]["idempotencyKey"] == "S1:1"
    assert data["steps"][0]["errorCode"] is None
    assert data["steps"][1]["errorCode"] == "E_TIMEOUT"
    assert data["steps"][1]["errorMessage"] == "boom"
    assert store.calls == ["EX-1"]


def test_empty_steps_is_not_missing_execution() -> None:
    with _client(_FakeStore([])) as client:
        resp = client.get(PATH)
    assert resp.status_code == 200
    assert resp.json()["data"] == {"executionId": "EX-1", "stepCount": 0, "steps": []}


def test_service_token_is_rejected() -> None:
    principal = Principal(
        user_id="agent", user_name="agent", authorities=("s1_sup",), token_use="agent_service"
    )
    with _client(_FakeStore(), principal) as client:
        resp = client.get(PATH)
    assert resp.status_code == 403
    assert resp.json()["code"] == 9997


def test_non_audit_role_is_rejected() -> None:
    principal = Principal(
        user_id="ops", user_name="ops", authorities=("s1_ops",), warehouse_scope=("W01",)
    )
    with _client(_FakeStore(), principal) as client:
        resp = client.get(PATH)
    assert resp.status_code == 403


def test_store_missing_returns_503() -> None:
    app = FastAPI()
    app.include_router(s1_router.router, prefix="/agent")
    app.state.s1_execution_step_store = None
    app.state.settings = SimpleNamespace(scan_warehouses=["W01"])
    app.dependency_overrides[require_principal] = lambda: Principal(
        user_id="u1", user_name="sup", authorities=("s1_sup",), warehouse_scope=("W01",)
    )
    with TestClient(app) as client:
        resp = client.get(PATH)
    assert resp.status_code == 503
    assert resp.json()["code"] == 9998


def test_store_failure_returns_503_without_leaking_sql() -> None:
    store = _FakeStore(error=RuntimeError("SELECT * FROM secret_table"))
    with _client(store) as client:
        resp = client.get(PATH)
    assert resp.status_code == 503
    message = resp.json()["message"]
    assert "RuntimeError" in message
    assert "secret_table" not in message


def test_warehouse_scope_is_enforced() -> None:
    principal = Principal(
        user_id="u1", user_name="sup", authorities=("s1_sup",), warehouse_scope=("W02",)
    )
    with _client(_FakeStore(), principal) as client:
        resp = client.get(PATH, params={"warehouse": "W01"})
    assert resp.status_code == 403
