from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass
from typing import Any

import httpx
import jwt

from app.config import Settings

logger = logging.getLogger(__name__)

SLOT_INSP = "insp"
SLOT_AUTO = "auto"
SLOT_FALLBACK = "fallback"
SUPPORTED_SLOTS = frozenset({SLOT_INSP, SLOT_AUTO, SLOT_FALLBACK})
SERVICE_TOKEN_ATTEMPTS = 3
SERVICE_TOKEN_RETRY_BASE_SECONDS = 0.5


class ServiceTokenError(RuntimeError):
    """服务令牌获取失败。"""


@dataclass(frozen=True)
class CachedServiceToken:
    token: str
    jti: str | None
    expires_at: float
    slot: str
    warehouse: str
    # 该令牌实际生效的提前刷新窗口：短寿命令牌不能用全局 300s 窗口判死，
    # 否则每次调用都认为它「快过期了」，退化成每拍都去换令牌。
    refresh_skew_seconds: float | None = None


class ServiceTokenCache:
    def __init__(self, *, refresh_skew_seconds: int = 300, fallback_ttl_seconds: int = 1800):
        self.refresh_skew_seconds = refresh_skew_seconds
        self.fallback_ttl_seconds = fallback_ttl_seconds
        self._entries: dict[tuple[str, str, str], CachedServiceToken] = {}
        self._locks: dict[tuple[str, str, str], asyncio.Lock] = {}
        self._task: asyncio.Task | None = None

    def credentials(self, settings: Settings, slot: str) -> tuple[str, str] | None:
        if slot == SLOT_INSP:
            key, key_id = settings.service_api_key, settings.service_key_id
        elif slot == SLOT_AUTO:
            key, key_id = settings.s1_auto_api_key, settings.s1_auto_key_id
        elif slot == SLOT_FALLBACK:
            key, key_id = settings.s1_fallback_api_key, settings.s1_fallback_key_id
        else:
            raise ServiceTokenError(f"unknown_slot:{slot}")
        return (key, key_id) if key and key_id else None

    def configured_slots(self, settings: Settings) -> list[str]:
        return [slot for slot in (SLOT_INSP, SLOT_AUTO, SLOT_FALLBACK)
                if self.credentials(settings, slot) is not None]

    def _skew_for(self, entry: CachedServiceToken) -> float:
        if entry.refresh_skew_seconds is not None:
            return entry.refresh_skew_seconds
        # 未标注窗口的条目（例如外部注入的缓存）按「寿命一半」兜底，避免短寿命令牌
        # 因为全局 300s 窗口每次都判死、退化成每拍换令牌。
        lifetime = entry.expires_at - time.time()
        return min(float(self.refresh_skew_seconds), max(1.0, lifetime / 2))

    def _is_fresh(self, entry: CachedServiceToken | None, now: float) -> bool:
        return entry is not None and entry.expires_at - now > self._skew_for(entry)

    async def get(self, slot: str, settings: Settings, warehouse: str | None) -> str:
        if slot not in SUPPORTED_SLOTS:
            raise ServiceTokenError(f"unknown_slot:{slot}")
        credentials = self.credentials(settings, slot)
        if credentials is None:
            raise ServiceTokenError(f"api_key_or_key_id_missing:{slot}")
        if not warehouse:
            raise ServiceTokenError("warehouse_required")
        key = (slot, credentials[1], warehouse)
        now = time.time()
        entry = self._entries.get(key)
        if self._is_fresh(entry, now):
            return entry.token

        lock = self._locks.setdefault(key, asyncio.Lock())
        async with lock:
            now = time.time()
            entry = self._entries.get(key)
            if self._is_fresh(entry, now):
                return entry.token
            try:
                refreshed = await self._fetch(settings, slot, warehouse, credentials)
            except ServiceTokenError:
                if entry is not None and entry.expires_at > now:
                    logger.warning("service token refresh failed, retaining unexpired token: slot=%s", slot)
                    return entry.token
                raise
            self._entries[key] = refreshed
            return refreshed.token

    async def _fetch(
        self,
        settings: Settings,
        slot: str,
        warehouse: str,
        credentials: tuple[str, str],
    ) -> CachedServiceToken:
        headers = {
            "X-Agent-Api-Key": credentials[0],
            "X-Agent-Key-Id": credentials[1],
            "X-Agent-Warehouse": warehouse,
        }
        last_error: ServiceTokenError | None = None
        for attempt in range(1, SERVICE_TOKEN_ATTEMPTS + 1):
            try:
                async with httpx.AsyncClient(timeout=3.0, trust_env=False) as client:
                    response = await client.post(settings.service_token_url, headers=headers, json={})
            except httpx.HTTPError as exc:
                last_error = ServiceTokenError(f"transport: {type(exc).__name__}")
            else:
                if response.status_code < 400:
                    break
                if response.status_code in (502, 503, 504):
                    last_error = ServiceTokenError(f"http_{response.status_code}")
                else:
                    raise ServiceTokenError(f"http_{response.status_code}")
            if attempt < SERVICE_TOKEN_ATTEMPTS:
                await asyncio.sleep(SERVICE_TOKEN_RETRY_BASE_SECONDS * attempt)
        else:
            raise last_error or ServiceTokenError("token_request_failed")

        try:
            body = response.json()
        except ValueError as exc:
            raise ServiceTokenError("invalid_payload") from exc
        if body.get("code") != 10000:
            raise ServiceTokenError(f"token_rejected:{body.get('code')}")
        data: dict[str, Any] = body.get("data") or {}
        token = data.get("token")
        if not isinstance(token, str) or not token:
            raise ServiceTokenError("token_missing")

        jti = data.get("jti") if isinstance(data.get("jti"), str) else None
        expires_in = data.get("expiresIn")
        if isinstance(expires_in, (int, float)) and expires_in > 0:
            expires_at = time.time() + float(expires_in)
        else:
            try:
                claims = jwt.decode(token, options={"verify_signature": False})
                expires_at = float(claims["exp"])
            except (jwt.PyJWTError, KeyError, TypeError, ValueError):
                expires_at = time.time() + self.fallback_ttl_seconds
        if jti is None:
            try:
                claims = jwt.decode(token, options={"verify_signature": False})
                if isinstance(claims.get("jti"), str):
                    jti = claims["jti"]
            except (jwt.PyJWTError, TypeError, ValueError):
                jti = None
        lifetime = expires_at - time.time()
        effective_skew = max(1.0, lifetime / 2)
        if effective_skew > self.refresh_skew_seconds:
            effective_skew = float(self.refresh_skew_seconds)
        return CachedServiceToken(
            token=token,
            jti=jti,
            expires_at=expires_at,
            slot=slot,
            warehouse=warehouse,
            refresh_skew_seconds=effective_skew,
        )

    async def start(self, settings: Settings) -> None:
        if self._task is not None:
            return
        self._task = asyncio.create_task(self._refresh_loop(settings), name="service-token-cache")

    async def stop(self) -> None:
        task = self._task
        self._task = None
        if task is not None:
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass

    async def _refresh_loop(self, settings: Settings) -> None:
        while True:
            for slot in self.configured_slots(settings):
                warehouse = settings.service_warehouse
                if not warehouse and settings.scan_warehouses:
                    warehouse = settings.scan_warehouses[0]
                if not warehouse:
                    continue
                try:
                    await self.get(slot, settings, warehouse)
                except ServiceTokenError as exc:
                    logger.warning("service token pre-refresh failed: slot=%s error=%s", slot, exc)
            await asyncio.sleep(60)


_cache: ServiceTokenCache | None = None


def get_service_token_cache() -> ServiceTokenCache:
    global _cache
    if _cache is None:
        _cache = ServiceTokenCache()
    return _cache


def set_service_token_cache(cache: ServiceTokenCache) -> None:
    global _cache
    _cache = cache


def reset_service_token_cache() -> None:
    global _cache
    _cache = None
