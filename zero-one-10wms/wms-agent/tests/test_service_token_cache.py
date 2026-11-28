from __future__ import annotations

import asyncio

import httpx
import pytest

from app.config import Settings
from app import service_token as service_token_module
from app.scan.worker import validate_slot_principal
from app.security import Principal
from app.service_token import ServiceTokenCache, reset_service_token_cache


def _settings() -> Settings:
    return Settings(
        _env_file=None,
        **{
            "WMS_AGENT_SERVICE_API_KEY": "insp-key",
            "WMS_AGENT_SERVICE_KEY_ID": "insp-k1",
            "WMS_AGENT_S1_AUTO_API_KEY": "auto-key",
            "WMS_AGENT_S1_AUTO_KEY_ID": "auto-k1",
            "WMS_AGENT_S1_FALLBACK_API_KEY": "fallback-key",
            "WMS_AGENT_S1_FALLBACK_KEY_ID": "fallback-k1",
            "WMS_AGENT_SERVICE_TOKEN_URL": "http://svc.test/login/service-token",
        },
    )


def _response(token: str, jti: str, expires_in: int = 1800) -> httpx.Response:
    return httpx.Response(200, json={
        "code": 10000,
        "data": {"token": token, "jti": jti, "expiresIn": expires_in},
    })


def _client(transport: httpx.AsyncBaseTransport):
    real = httpx.AsyncClient

    class Client(real):
        def __init__(self, **kwargs):
            kwargs.pop("transport", None)
            super().__init__(transport=transport, **kwargs)

    return Client


@pytest.fixture(autouse=True)
def _reset_cache():
    reset_service_token_cache()
    yield
    reset_service_token_cache()


def test_cache_reuses_token_per_slot_and_warehouse(monkeypatch: pytest.MonkeyPatch):
    calls = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return _response("insp-token", "insp-jti")

    monkeypatch.setattr(httpx, "AsyncClient", _client(httpx.MockTransport(handler)))
    cache = ServiceTokenCache()

    first = asyncio.run(cache.get("insp", _settings(), "W01"))
    second = asyncio.run(cache.get("insp", _settings(), "W01"))

    assert first == second == "insp-token"
    assert len(calls) == 1


def test_slots_use_independent_credentials(monkeypatch: pytest.MonkeyPatch):
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        slot = request.headers["X-Agent-Key-Id"]
        seen[slot] = request.headers["X-Agent-Api-Key"]
        return _response(f"token-{slot}", f"jti-{slot}")

    monkeypatch.setattr(httpx, "AsyncClient", _client(httpx.MockTransport(handler)))
    cache = ServiceTokenCache()
    settings = _settings()

    asyncio.run(cache.get("insp", settings, "W01"))
    asyncio.run(cache.get("auto", settings, "W01"))
    asyncio.run(cache.get("fallback", settings, "W01"))

    assert seen == {
        "insp-k1": "insp-key",
        "auto-k1": "auto-key",
        "fallback-k1": "fallback-key",
    }


def test_concurrent_gets_share_one_refresh(monkeypatch: pytest.MonkeyPatch):
    calls = 0

    async def handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        await asyncio.sleep(0.01)
        return _response("insp-token", "insp-jti")

    monkeypatch.setattr(httpx, "AsyncClient", _client(httpx.MockTransport(handler)))
    cache = ServiceTokenCache()

    async def run():
        return await asyncio.gather(
            cache.get("insp", _settings(), "W01"),
            cache.get("insp", _settings(), "W01"),
            cache.get("insp", _settings(), "W01"),
        )

    assert asyncio.run(run()) == ["insp-token"] * 3
    assert calls == 1


def test_near_expiry_refreshes_and_rotates_jti(monkeypatch: pytest.MonkeyPatch):
    responses = iter([_response("old", "jti-old", 1), _response("new", "jti-new")])
    monkeypatch.setattr(
        httpx, "AsyncClient", _client(httpx.MockTransport(lambda request: next(responses)))
    )
    cache = ServiceTokenCache(refresh_skew_seconds=300)

    assert asyncio.run(cache.get("insp", _settings(), "W01")) == "old"
    assert asyncio.run(cache.get("insp", _settings(), "W01")) == "new"


def test_refresh_failure_retains_unexpired_token(monkeypatch: pytest.MonkeyPatch):
    calls = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        return _response("old", "jti-old") if calls == 1 else httpx.Response(503, text="")

    monkeypatch.setattr(service_token_module, "SERVICE_TOKEN_RETRY_BASE_SECONDS", 0)
    monkeypatch.setattr(httpx, "AsyncClient", _client(httpx.MockTransport(handler)))
    cache = ServiceTokenCache(refresh_skew_seconds=3600)

    assert asyncio.run(cache.get("insp", _settings(), "W01")) == "old"
    assert asyncio.run(cache.get("insp", _settings(), "W01")) == "old"


def test_slot_principal_validation():
    settings = _settings()
    base = dict(user_id="u", user_name="agent-inspector", warehouse_scope=("W01",))

    assert validate_slot_principal(
        Principal(authorities=("s1_auto",), token_use="agent_auto_exec", **base),
        settings, "auto", "W01",
    ) is None
    assert validate_slot_principal(
        Principal(authorities=("s1_fallback",), token_use="agent_fallback_exec", **base),
        settings, "fallback", "W01",
    ) is None
    assert validate_slot_principal(
        Principal(authorities=("s1_auto",), token_use="agent_auto_exec", **base),
        settings, "insp", "W01",
    ) == "auth_failed:token_use"
