"""底座 A · 批次效期可信度来源（只读）。

设计文档 §4.2 TBD-4 第一步要求「按批次先聚合可信度，防多收货行扇出重复计数」，
聚合本身在 Java 侧（``/stock/expiry-trust/query-lot-trust``）以保守最低档完成；
本模块只负责把结果拉回来，并按 ``(货主, 商品, 生产日期)`` 建索引给效期批次用。

两条纪律：

1. **只读**：M1b 影子阶段不写任何库存/收货表，来源标记由收货侧（S2）写入；
2. **不虚构**：``UNKNOWN`` 不会被降级解释成「低可信」，也不会被升格成高可信——
   它只是「没有依据」，轴四据此不产出低可信卡（宁可少判，不可错判）。
"""

from __future__ import annotations

import logging
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any
from zoneinfo import ZoneInfo

from app.config import Settings
from app.scan.sources.base import SUCCESS_CODES, get_with_retry
from app.scan.worker import acquire_service_token
from app.s1 import axis4
from app.s1.state_machine import utc_now
from app.tools.gateway_client import GatewayClient

LOGGER = logging.getLogger(__name__)

TRUST_ENDPOINT = "/stock/expiry-trust/query-lot-trust"
SOURCE_TZ = ZoneInfo("Asia/Shanghai")

#: Java 侧档位 -> 轴四档位。``UNKNOWN`` 显式不给值（见模块 docstring）。
_LEVEL_MAP: dict[str, str] = {
    "HIGH": axis4.TRUST_HIGH,
    "MEDIUM": axis4.TRUST_MEDIUM,
    "LOW": axis4.TRUST_LOW,
}


class LotTrustSourceUnavailable(RuntimeError):
    """可信度来源不可用；调用方应跳过轴四判定而不是按「未知」硬判。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class LotTrustSnapshot:
    """一次可信度拉取的快照。"""

    warehouse: str
    fetched_at: datetime
    levels: Mapping[tuple[str, str, str], str]
    lots_total: int
    rows_unusable: int = 0
    notes: Mapping[str, Any] = field(default_factory=dict)


def normalize_pro_date(value: Any) -> str:
    """把生产日期归一成 ``YYYY-MM-DD``；无法识别时返回去空白后的原值。"""

    if value is None:
        return ""
    if isinstance(value, datetime):
        return value.date().isoformat()
    raw = str(value).strip()
    if not raw:
        return ""
    if "T" in raw:
        raw = raw.split("T", 1)[0]
    if " " in raw:
        raw = raw.split(" ", 1)[0]
    return raw[:10] if len(raw) > 10 else raw


def lot_key(cus_code: str, goods_id: str, pro_date: Any) -> tuple[str, str, str]:
    return (str(cus_code or "").strip(), str(goods_id or "").strip(), normalize_pro_date(pro_date))


def parse_lot_trust(rows: Sequence[Mapping[str, Any]]) -> tuple[dict[tuple[str, str, str], str], int]:
    """把 Java 返回的行转成 ``批次键 -> 轴四档位``；``UNKNOWN`` 不入表。"""

    levels: dict[tuple[str, str, str], str] = {}
    unusable = 0
    for row in rows:
        cus = str(row.get("cusCode") or "").strip()
        goods = str(row.get("goodsId") or "").strip()
        pro = normalize_pro_date(row.get("proData"))
        raw_level = str(row.get("lotTrustLevel") or "").strip().upper()
        if not cus or not goods or not pro:
            unusable += 1
            continue
        mapped = _LEVEL_MAP.get(raw_level)
        if mapped is None:
            # UNKNOWN / 未知值：保留在快照统计里，但不作为判定依据。
            unusable += 1 if raw_level != "UNKNOWN" else 0
            continue
        levels[(cus, goods, pro)] = mapped
    return levels, unusable


class LotTrustSource:
    """按货主拉取批次可信度；走 insp 槽服务令牌（只读端点）。"""

    def __init__(self, client: GatewayClient, settings: Settings, *, warehouse: str) -> None:
        self._client = client
        self._settings = settings
        self._warehouse = warehouse

    @property
    def warehouse(self) -> str:
        return self._warehouse

    async def fetch(
        self,
        *,
        cus_codes: Sequence[str] = (),
        now: datetime | None = None,
    ) -> LotTrustSnapshot:
        moment = utc_now(now)
        token = await acquire_service_token(self._settings, self._warehouse)
        params: dict[str, Any] = {}
        if len(cus_codes) == 1:
            params["cusCode"] = cus_codes[0]

        response, error = await get_with_retry(self._client, TRUST_ENDPOINT, params, token)
        if response is None or error is not None:
            raise LotTrustSourceUnavailable(f"gateway:{error}")
        payload = response.payload
        if not isinstance(payload, Mapping):
            raise LotTrustSourceUnavailable("empty_payload")
        code = payload.get("code")
        if code not in SUCCESS_CODES:
            raise LotTrustSourceUnavailable(f"biz_code:{code}")
        rows = payload.get("data")
        if rows is None:
            rows = []
        if not isinstance(rows, Sequence) or isinstance(rows, (str, bytes)):
            raise LotTrustSourceUnavailable("bad_data")

        levels, unusable = parse_lot_trust([row for row in rows if isinstance(row, Mapping)])
        LOGGER.info(
            "S1 批次可信度拉取完成：仓库=%s 批次=%d 可用档位=%d 不可用=%d",
            self._warehouse,
            len(rows),
            len(levels),
            unusable,
        )
        return LotTrustSnapshot(
            warehouse=self._warehouse,
            fetched_at=moment,
            levels=levels,
            lots_total=len(rows),
            rows_unusable=unusable,
            notes={"endpoint": TRUST_ENDPOINT, "cusCodes": list(cus_codes)},
        )
