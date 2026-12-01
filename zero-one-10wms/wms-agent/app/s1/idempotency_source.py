"""统一幂等查询数据源：网关 `/stock/s1/idempotency` → `IdempotencyView`。

Java 侧 j6 的 S1IdempotencyController 既支持路径参数入口，也支持查询参数入口
`GET /stock/s1/idempotency?idempotencyKey=...`。补偿键里可能出现 ``{``/``}`` 这类
会被网关解码、进而破坏路径匹配的字符，所以这里统一走查询参数入口。

数据源不可用（超时 / 5xx / 业务失败码）一律抛出，不做「当作 NOT_FOUND」的降级：
把「问不到」当成「还没落地」会让对账永远等下去，把「问不到」当成「已落地」则是
伪造收敛——两种都比如实报错更坏。
"""

from __future__ import annotations

from typing import Any, Mapping

from app.config import Settings
from app.scan.sources.base import SUCCESS_CODES, get_with_retry
from app.scan.worker import acquire_service_token
from app.s1.compensation import IdempotencyView
from app.tools.gateway_client import GatewayClient

IDEMPOTENCY_PATH = "/stock/s1/idempotency"


class IdempotencySourceUnavailable(RuntimeError):
    """幂等查询不可用：本轮放弃该步，下一轮再来。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class GatewayIdempotencyReader:
    """`IdempotencyReader` 的网关实现；令牌走 insp 槽缓存。"""

    def __init__(self, client: GatewayClient, settings: Settings, *, warehouse: str) -> None:
        self._client = client
        self._settings = settings
        self._warehouse = warehouse

    async def lookup(self, key: str) -> IdempotencyView:
        try:
            token = await acquire_service_token(self._settings, self._warehouse)
        except Exception as exc:  # noqa: BLE001 - 令牌层任何失败都意味着问不到
            raise IdempotencySourceUnavailable(
                f"service_token:{type(exc).__name__}"
            ) from exc
        response, error = await get_with_retry(
            self._client, IDEMPOTENCY_PATH, {"idempotencyKey": key}, token
        )
        if response is None or error is not None:
            raise IdempotencySourceUnavailable(f"gateway:{error or 'no_response'}")
        payload: Mapping[str, Any] | None = response.payload
        if not isinstance(payload, Mapping):
            raise IdempotencySourceUnavailable("empty_payload")
        if payload.get("code") not in SUCCESS_CODES:
            raise IdempotencySourceUnavailable(f"biz_code:{payload.get('code')}")
        return IdempotencyView.from_payload(key, payload)
