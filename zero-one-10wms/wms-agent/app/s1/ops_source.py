"""S1 真实作业水位数据源：网关 `/outbound/s1/ops-snapshot` → tick 入参。

设计文档 §4.1 把「快照」限定在单拍 15 秒预算的前 4 秒；本模块只做取数与映射，
不做任何判断。数据源不可用（超时 / 5xx / 业务失败码 / 字段缺失）时整拍失败，
不用默认值补齐——宁可这一拍不出卡，也不能拿虚构的 WIP 去推瓶口。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import Any, Mapping

from app.config import Settings
from app.scan.sources.base import SUCCESS_CODES, get_with_retry
from app.scan.worker import acquire_service_token
from app.s1.tick import FrozenTask
from app.tools.gateway_client import GatewayClient

# Java 侧 S1OpsSnapshotVO 的三个队列字段名；改名必须同步 Java 契约。
QUEUE_PENDING_DOWN_PICK = "pendingDownPick"
QUEUE_IN_TRANSIT = "inTransit"
QUEUE_PENDING_LOAD_RECHECK = "pendingLoadRecheck"
# 映射到 tick 侧的工序名：下架段 → 在途段 → 复核段，与 PRD §5 轴二「三段」口径一致。
STAGE_DOWN_PICK = "DOWN_PICK"
STAGE_IN_TRANSIT = "IN_TRANSIT"
STAGE_LOAD_RECHECK = "LOAD_RECHECK"

OPS_SNAPSHOT_PATH = "/outbound/s1/ops-snapshot"


class OpsSourceUnavailable(RuntimeError):
    """作业水位快照不可用：整拍跳过，不补默认值。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class OpsSnapshot:
    """一拍取到的真实作业水位。"""

    warehouse: str
    observed_at: datetime | None
    wip: Mapping[str, float]
    in_flight: tuple[FrozenTask, ...]
    recent_event_count: int
    today_event_count: int
    notes: Mapping[str, Any]


def _queue(payload: Mapping[str, Any], key: str) -> Mapping[str, Any]:
    value = payload.get(key)
    if not isinstance(value, Mapping):
        raise OpsSourceUnavailable(f"missing_queue:{key}")
    return value


def _number(value: Any, label: str, *, integer: bool = False) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise OpsSourceUnavailable(f"invalid_number:{label}")
    number = float(value)
    if number < 0:
        raise OpsSourceUnavailable(f"negative_number:{label}")
    return int(number) if integer else number


def _parse_time(value: Any, label: str) -> datetime | None:
    if value is None or value == "":
        return None
    if not isinstance(value, str):
        raise OpsSourceUnavailable(f"invalid_time:{label}")
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError as exc:
        raise OpsSourceUnavailable(f"invalid_time:{label}") from exc
    if parsed.tzinfo is None:
        # Java LocalDateTime 不带时区；系统统一按 Asia/Shanghai 运行，补上再比较。
        from zoneinfo import ZoneInfo

        parsed = parsed.replace(tzinfo=ZoneInfo("Asia/Shanghai"))
    return parsed


def parse_ops_snapshot(payload: Mapping[str, Any]) -> OpsSnapshot:
    """把 `JsonVO<S1OpsSnapshotVO>` 的 data 解析为 tick 可直接消费的快照。

    - `wip`：下架段与在途段按件数（`totalQty`）计，复核段只有单据数（`count`）；
    - `in_flight`：在途条数按 1 件/条展开成 `FrozenTask`，供 `effective_wip` 计入。
    """
    data = payload.get("data") if isinstance(payload, Mapping) else None
    if not isinstance(data, Mapping):
        raise OpsSourceUnavailable("missing_data")
    warehouse = data.get("warehouseCode")
    if not isinstance(warehouse, str) or not warehouse:
        raise OpsSourceUnavailable("missing_warehouse")
    pending = _queue(data, QUEUE_PENDING_DOWN_PICK)
    in_transit = _queue(data, QUEUE_IN_TRANSIT)
    recheck = _queue(data, QUEUE_PENDING_LOAD_RECHECK)
    pending_qty = _number(pending.get("totalQty"), f"{QUEUE_PENDING_DOWN_PICK}.totalQty")
    pending_count = _number(pending.get("count"), f"{QUEUE_PENDING_DOWN_PICK}.count", integer=True)
    transit_qty = _number(in_transit.get("totalQty"), f"{QUEUE_IN_TRANSIT}.totalQty")
    transit_count = _number(in_transit.get("count"), f"{QUEUE_IN_TRANSIT}.count", integer=True)
    recheck_count = _number(recheck.get("count"), f"{QUEUE_PENDING_LOAD_RECHECK}.count", integer=True)
    observed_at = _parse_time(data.get("observedAt"), "observedAt")
    last_event_at = _parse_time(data.get("lastEventAt"), "lastEventAt")
    recent = _number(data.get("recentEventCount"), "recentEventCount", integer=True)
    today = _number(data.get("todayEventCount"), "todayEventCount", integer=True)

    in_flight = tuple(
        FrozenTask(task_id=f"{warehouse}-in-transit-{index}", stage=STAGE_IN_TRANSIT, quantity=1.0)
        for index in range(transit_count)
    )
    notes = {
        "observed_at": observed_at.isoformat() if observed_at else None,
        "last_event_at": last_event_at.isoformat() if last_event_at else None,
        "pending_down_pick_count": pending_count,
        "in_transit_count": transit_count,
        "pending_load_recheck_count": recheck_count,
        "source": OPS_SNAPSHOT_PATH,
    }
    return OpsSnapshot(
        warehouse=warehouse,
        observed_at=observed_at,
        wip={
            STAGE_DOWN_PICK: pending_qty,
            STAGE_IN_TRANSIT: transit_qty,
            STAGE_LOAD_RECHECK: recheck_count,
        },
        in_flight=in_flight,
        recent_event_count=recent,
        today_event_count=today,
        notes=notes,
    )


class OpsSnapshotSource:
    """从 Java 网关取一拍作业水位；令牌走 insp 槽缓存。"""

    def __init__(self, client: GatewayClient, settings: Settings, *, warehouse: str) -> None:
        self._client = client
        self._settings = settings
        self._warehouse = warehouse

    @property
    def warehouse(self) -> str:
        return self._warehouse

    async def fetch(self) -> OpsSnapshot:
        try:
            token = await acquire_service_token(self._settings, self._warehouse)
        except Exception as exc:  # noqa: BLE001 - 令牌层任何失败都意味着本拍拿不到真实数据
            raise OpsSourceUnavailable(f"service_token:{type(exc).__name__}") from exc
        params = {"warehouseCode": self._warehouse}
        response, error = await get_with_retry(self._client, OPS_SNAPSHOT_PATH, params, token)
        if response is None or error is not None:
            raise OpsSourceUnavailable(f"gateway:{error or 'no_response'}")
        payload = response.payload
        if not isinstance(payload, Mapping):
            raise OpsSourceUnavailable("empty_payload")
        if payload.get("code") not in SUCCESS_CODES:
            raise OpsSourceUnavailable(f"biz_code:{payload.get('code')}")
        return parse_ops_snapshot(payload)
