"""§4.4 协议必测 5：三槽服务令牌在多实例/并发下的刷新行为。

协议要求「同一 (槽位, keyId, 仓库) 的并发刷新只发一次请求；刷新失败不得把可用令牌丢掉；
过期且刷新失败必须显式报错，不能用空令牌继续跑」。这里用可注入的假 _fetch 验证单飞、
分槽隔离与失败保留语义，不依赖网络。
"""

from __future__ import annotations

import asyncio
import time

import pytest

from app.config import Settings
from app.service_token import (
    SLOT_AUTO,
    SLOT_FALLBACK,
    SLOT_INSP,
    CachedServiceToken,
    ServiceTokenCache,
    ServiceTokenError,
)


def _settings() -> Settings:
    value = Settings(_env_file=None)
    value.service_api_key = "insp-key"
    value.service_key_id = "k1"
    value.s1_auto_api_key = "auto-key"
    value.s1_auto_key_id = "a1"
    value.s1_fallback_api_key = "fallback-key"
    value.s1_fallback_key_id = "f1"
    return value


class _CountingCache(ServiceTokenCache):
    def __init__(self, *, ttl_seconds: float = 3600.0, fail: bool = False, delay: float = 0.02):
        super().__init__()
        self.calls: list[tuple[str, str]] = []
        self.ttl_seconds = ttl_seconds
        self.fail = fail
        self.delay = delay

    async def _fetch(self, settings, slot, warehouse, credentials):
        self.calls.append((slot, warehouse))
        await asyncio.sleep(self.delay)
        if self.fail:
            raise ServiceTokenError("http_503")
        return CachedServiceToken(
            token=f"token-{slot}-{warehouse}-{len(self.calls)}",
            jti=f"jti-{len(self.calls)}",
            expires_at=time.time() + self.ttl_seconds,
            slot=slot,
            warehouse=warehouse,
        )


async def test_concurrent_callers_share_one_refresh() -> None:
    """12 个并发调用只发一次令牌请求，且拿到同一个令牌（单飞）。"""
    cache = _CountingCache()
    settings = _settings()
    tokens = await asyncio.gather(
        *(cache.get(SLOT_INSP, settings, "W01") for _ in range(12))
    )
    assert len(cache.calls) == 1
    assert len(set(tokens)) == 1


async def test_slots_refresh_independently() -> None:
    """三个槽位各自一条缓存：并发请求不会串槽，令牌互不相同。"""
    cache = _CountingCache()
    settings = _settings()
    insp, auto, fallback = await asyncio.gather(
        cache.get(SLOT_INSP, settings, "W01"),
        cache.get(SLOT_AUTO, settings, "W01"),
        cache.get(SLOT_FALLBACK, settings, "W01"),
    )
    assert len(cache.calls) == 3
    assert len({insp, auto, fallback}) == 3


async def test_warehouse_is_part_of_cache_key() -> None:
    """同一槽位不同仓库各自取令牌（网关按仓库校验 tw_scope）。"""
    cache = _CountingCache()
    settings = _settings()
    first = await cache.get(SLOT_INSP, settings, "W01")
    second = await cache.get(SLOT_INSP, settings, "W02")
    assert first != second
    assert len(cache.calls) == 2


async def test_unexpired_token_survives_refresh_failure() -> None:
    """未过期令牌 + 刷新失败 → 继续用旧令牌（只告警），不打断 tick。"""
    cache = _CountingCache(ttl_seconds=3600.0)
    settings = _settings()
    token = await cache.get(SLOT_INSP, settings, "W01")
    cache.fail = True
    assert await cache.get(SLOT_INSP, settings, "W01") == token


async def test_expired_token_with_failed_refresh_raises() -> None:
    """过期令牌 + 刷新失败 → 抛 ServiceTokenError，且不会写入空令牌。"""
    cache = _CountingCache(ttl_seconds=3600.0)
    settings = _settings()
    await cache.get(SLOT_INSP, settings, "W01")
    key = (SLOT_INSP, "k1", "W01")
    cache._entries[key] = CachedServiceToken(
        token="stale",
        jti=None,
        expires_at=time.time() - 5,
        slot=SLOT_INSP,
        warehouse="W01",
    )
    cache.fail = True
    with pytest.raises(ServiceTokenError):
        await cache.get(SLOT_INSP, settings, "W01")


async def test_refresh_skew_triggers_early_rotation_once() -> None:
    """临近过期（进入 refresh_skew）提前换新，并发时仍只换一次。"""
    cache = _CountingCache(ttl_seconds=400.0)
    cache.refresh_skew_seconds = 300
    settings = _settings()
    await cache.get(SLOT_INSP, settings, "W01")
    key = (SLOT_INSP, "k1", "W01")
    entry = cache._entries[key]
    cache._entries[key] = CachedServiceToken(
        token=entry.token,
        jti=entry.jti,
        expires_at=time.time() + 100,
        slot=SLOT_INSP,
        warehouse="W01",
        refresh_skew_seconds=300,
    )
    renewed = await asyncio.gather(
        *(cache.get(SLOT_INSP, settings, "W01") for _ in range(4))
    )
    assert len(cache.calls) == 2
    assert len(set(renewed)) == 1


async def test_short_lived_token_does_not_stampede() -> None:
    """寿命令牌短于全局窗口时按寿命一半判活，不能每拍都换令牌。"""
    cache = _CountingCache(ttl_seconds=120.0)
    cache.refresh_skew_seconds = 300
    settings = _settings()
    first = await cache.get(SLOT_INSP, settings, "W01")
    for _ in range(3):
        assert await cache.get(SLOT_INSP, settings, "W01") == first
    assert len(cache.calls) == 1


async def test_unknown_slot_and_missing_credentials_are_explicit() -> None:
    """未知槽位与未配置凭据都显式报错，不静默返回空串。"""
    cache = _CountingCache()
    with pytest.raises(ServiceTokenError):
        await cache.get("unknown", _settings(), "W01")
    bare = Settings(_env_file=None)
    with pytest.raises(ServiceTokenError):
        await cache.get(SLOT_INSP, bare, "W01")
