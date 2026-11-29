"""S1 轴四效期数据源（只读）：网关 `/stock/expiry-warning/query-all` → 影子批次。

与 :mod:`app.s1.ops_source` 同构：只取数与映射，不做判断。区别有两点：

1. **只读影子**：本模块只读效期报表，不调任何库存写口或外发口（M3 才允许）；
2. **不虚构可信度**：视图 ``mv_stock_yj`` 本身没有「效期来源」字段，因此这里产出的批次
   ``trust_level`` 一律为 ``None``；真正的来源由 :func:`apply_lot_trust` 从底座 A 接口
   （``/stock/expiry-trust/query-lot-trust``）按批次补上——补不上就保持 ``None``，
   轴四据此**不判低可信**（宁可少判，不凭空说它低可信）。

分页与完整性校验复用 :func:`app.scan.sources.base.fetch_paged`：
任一页失败或总数漂移即整体标 partial，不静默丢数据。
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass, replace
from datetime import date, datetime
from typing import Any
from zoneinfo import ZoneInfo

from app.config import Settings
from app.scan.sources.base import fetch_paged
from app.scan.worker import acquire_service_token
from app.s1 import axis4
from app.s1.axis4 import ExpiryLot
from app.tools.gateway_client import GatewayClient

#: 网关路由 `/stock/**` → wms-j6-stockln；服务令牌白名单已含此路径（只读）。
EXPIRY_ENDPOINT = "/stock/expiry-warning/query-all"

#: 源数据时区（与 ops_source 一致：Java LocalDateTime 不带时区）。
SOURCE_TZ = ZoneInfo("Asia/Shanghai")


class ExpirySourceUnavailable(RuntimeError):
    """效期数据不可用：轴四影子评估跳过（不影响主拍三轴）。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class ExpirySnapshot:
    """一次取到的效期批次与取数状态摘要。"""

    warehouse: str
    observed_at: datetime
    lots: tuple[ExpiryLot, ...]
    rows_total: int
    skipped_rows: int
    status: str
    notes: Mapping[str, Any]


def _parse_date(value: Any, label: str) -> date | None:
    if value is None or value == "":
        return None
    if isinstance(value, date) and not isinstance(value, datetime):
        return value
    if not isinstance(value, str):
        raise ExpirySourceUnavailable(f"invalid_date:{label}")
    text = value.strip()
    for fmt in ("%Y-%m-%d", "%Y/%m/%d", "%Y-%m-%d %H:%M:%S"):
        try:
            return datetime.strptime(text, fmt).date()
        except ValueError:
            continue
    raise ExpirySourceUnavailable(f"invalid_date:{label}")


def _parse_number(value: Any, label: str) -> float | None:
    if value is None or value == "":
        return None
    if isinstance(value, bool):
        raise ExpirySourceUnavailable(f"invalid_number:{label}")
    if isinstance(value, (int, float)):
        return float(value)
    if isinstance(value, str):
        try:
            return float(value)
        except ValueError as exc:
            raise ExpirySourceUnavailable(f"invalid_number:{label}") from exc
    raise ExpirySourceUnavailable(f"invalid_number:{label}")


def parse_expiry_rows(
    rows: list[dict[str, Any]],
    *,
    today: date,
    tz: ZoneInfo = SOURCE_TZ,
) -> tuple[tuple[ExpiryLot, ...], int]:
    """把 ``mv_stock_yj`` 行映射成影子批次。

    返回 (批次, 跳过行数)。缺少到期日或货主编码的行会被跳过——影子不能用不完整的行推结论。
    """
    lots: list[ExpiryLot] = []
    skipped = 0
    for row in rows:
        lot_id = str(row.get("id") or "").strip()
        cus_code = str(row.get("cusCode") or "").strip()
        expires_on = _parse_date(row.get("dqr"), "dqr")
        if not lot_id or not cus_code or expires_on is None:
            skipped += 1
            continue
        remaining = _parse_number(row.get("resDate"), "resDate")
        if remaining is None:
            remaining = axis4.remaining_days_between(expires_on, today)
        shelf_life = _parse_number(row.get("bzhiQi"), "bzhiQi")
        quantity = _parse_number(row.get("baseGoodscount"), "baseGoodscount")
        lots.append(
            ExpiryLot(
                lot_id=lot_id,
                goods_id=str(row.get("goodsId") or ""),
                goods_name=str(row.get("shpMingCheng") or row.get("goodsId") or lot_id),
                cus_code=cus_code,
                location_code=str(row.get("kuWeiBianMa") or ""),
                pallet_id=str(row.get("binId") or ""),
                quantity=float(quantity) if quantity is not None else 0.0,
                expires_at=axis4.expiry_instant(expires_on, tz=tz),
                remaining_days=remaining,
                produced_on=_parse_date(row.get("goodsProData"), "goodsProData"),
                shelf_life_days=int(shelf_life) if shelf_life is not None else None,
                # 视图没有效期来源标记：这里只留 None，真正的来源由 apply_lot_trust 补。
                trust_level=None,
                source_ref=EXPIRY_ENDPOINT,
            )
        )
    return tuple(lots), skipped


def apply_lot_trust(
    lots: Sequence[ExpiryLot],
    levels: Mapping[tuple[str, str, str], str],
) -> tuple[tuple[ExpiryLot, ...], int, int]:
    """按 ``(货主, 商品, 生产日期)`` 给批次补可信度。

    返回 ``(批次, 命中数, 未命中数)``。未命中说明收货侧没有该批次的来源记录——
    保持 ``trust_level=None``，轴四据此不判低可信（宁可少判，不可错判）。
    效期视图没有批次号，连接键只能是这三元组，命中歧义由收货侧聚合的「保守最低档」吸收。
    """

    if not levels:
        return tuple(lots), 0, len(lots)

    enriched: list[ExpiryLot] = []
    matched = 0
    unknown = 0
    for lot in lots:
        pro_date = lot.produced_on.isoformat() if lot.produced_on is not None else ""
        level = levels.get((lot.cus_code, lot.goods_id, pro_date))
        if level is None:
            unknown += 1
            enriched.append(lot)
            continue
        matched += 1
        enriched.append(replace(lot, trust_level=level))
    return tuple(enriched), matched, unknown


class ExpiryShadowSource:
    """从 Java 网关取效期批次；令牌走 insp 槽缓存（只读端点）。"""

    def __init__(self, client: GatewayClient, settings: Settings, *, warehouse: str) -> None:
        self._client = client
        self._settings = settings
        self._warehouse = warehouse

    @property
    def warehouse(self) -> str:
        return self._warehouse

    async def fetch(self, *, now: datetime | None = None) -> ExpirySnapshot:
        moment = now or datetime.now(SOURCE_TZ)
        try:
            token = await acquire_service_token(self._settings, self._warehouse)
        except Exception as exc:  # noqa: BLE001 - 令牌层失败即拿不到真实效期数据
            raise ExpirySourceUnavailable(f"service_token:{type(exc).__name__}") from exc
        result = await fetch_paged(
            self._client,
            token,
            source="s1_axis4_expiry",
            endpoint=EXPIRY_ENDPOINT,
            page_size=100,
            max_pages=20,
            source_budget_seconds=20.0,
            row_key=lambda row: str(row.get("id") or ""),
            require_page_dto=True,
        )
        if result.status != "ok":
            raise ExpirySourceUnavailable(f"source:{result.status}:{result.error_summary}")
        lots, skipped = parse_expiry_rows(result.rows, today=moment.date())
        return ExpirySnapshot(
            warehouse=self._warehouse,
            observed_at=moment,
            lots=lots,
            rows_total=len(result.rows),
            skipped_rows=skipped,
            status=result.status,
            notes={
                "source": EXPIRY_ENDPOINT,
                "rows": len(result.rows),
                "pages": result.pages,
                "skipped_rows": skipped,
                "decision_mode": axis4.DECISION_MODE_SHADOW,
                "evidence_grade": axis4.EVIDENCE_GRADE_DEV,
            },
        )
