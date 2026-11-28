"""S1 人类抽屉只读 feed。"""

from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import JSONResponse

from app.s1.repository import PostgresS1CardStore
from app.security import Principal, check_warehouse_scope, is_service_account, require_principal

router = APIRouter(prefix="/s1")
CODE_SUCCESS = 10000
CODE_FORBIDDEN = 9997
CODE_UNAVAILABLE = 9998
MANAGEMENT_ROLES = frozenset({"gly", "role_admin", "admin", "ckjl"})
SUPERVISOR_ROLES = frozenset({"s1_sup"})
TEAM_ROLES = frozenset({"s1_ldr"})
CUSTOMER_ROLES = frozenset({"s1_ops", "s1_cs"})
MANAGEMENT_STATES = ("FALLBACK_TRIGGERED", "ESCALATED_RELAPSE")
SUPERVISOR_CARD_TYPES = (
    "STALL_LEADER", "STALL_SUP", "STALL_IT_ESCALATE", "ECON_CUTOFF",
    "ORDER_SPLIT", "WIP_TRAFFIC_LIGHT",
)
OPS_CARD_TYPES = ("ECON_GRAY", "TTL_NOTICE", "CLEARANCE_PROPOSAL")
CS_CARD_TYPES = ("CS_NOTIFY",)


def get_s1_store(request: Request) -> PostgresS1CardStore | None:
    return getattr(request.app.state, "s1_store", None)


def _forbidden(message: str) -> JSONResponse:
    return JSONResponse(
        status_code=403,
        content={"code": CODE_FORBIDDEN, "message": message, "data": None},
    )


def _unavailable(message: str) -> JSONResponse:
    return JSONResponse(
        status_code=503,
        content={"code": CODE_UNAVAILABLE, "message": message, "data": None},
    )


def _json_safe(value: Any) -> Any:
    if isinstance(value, datetime):
        return value.isoformat()
    if isinstance(value, Decimal):
        return float(value)
    if isinstance(value, dict):
        return {str(key): _json_safe(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_json_safe(item) for item in value]
    return value


def _countdown(deadline: Any, server_now: datetime) -> int | None:
    if deadline is None:
        return None
    return max(0, int((deadline - server_now).total_seconds()))


def _camel_case(value: str) -> str:
    head, *tail = value.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in tail)


def _card_payload(card: dict[str, Any], server_now: datetime, *, include_snapshot_summary: bool) -> dict[str, Any]:
    payload = {_camel_case(str(key)): _json_safe(value) for key, value in card.items()}
    if not include_snapshot_summary:
        summary = payload.get("snapshotSummary") or {}
        payload["snapshotSummary"] = {
            "tickAt": summary.get("tickAt"),
            "policyVersion": summary.get("policyVersion"),
        }
    payload["sla"] = {
        "escalateInSeconds": _countdown(card.get("escalate_at"), server_now),
        "fallbackInSeconds": _countdown(card.get("fallback_at"), server_now),
        "claimInSeconds": _countdown(card.get("claim_deadline_at"), server_now),
        "verifyInSeconds": _countdown(card.get("verify_due_at"), server_now),
    }
    return payload


@router.get("/drawer/feed", response_model=None)
async def drawer_feed(
    request: Request,
    principal: Principal = Depends(require_principal),
    store: PostgresS1CardStore | None = Depends(get_s1_store),
    warehouse: str | None = Query(default=None, max_length=32),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
) -> dict[str, Any] | JSONResponse:
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问人类 S1 抽屉")
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    roles = {role.lower() for role in principal.authorities}
    if not roles.intersection(MANAGEMENT_ROLES | SUPERVISOR_ROLES | TEAM_ROLES | CUSTOMER_ROLES):
        return _forbidden("当前角色无权访问 S1 抽屉")

    settings = request.app.state.settings
    try:
        target_warehouse = check_warehouse_scope(principal, warehouse, list(settings.scan_warehouses))
    except Exception as exc:
        return _forbidden(str(exc))

    team_codes: list[str] | None = None
    cus_codes: list[str] | None = None
    card_types: list[str] | None = None
    states: list[str] | None = None
    include_snapshot_summary = False
    if roles.intersection(MANAGEMENT_ROLES):
        states = list(MANAGEMENT_STATES)
        include_snapshot_summary = True
    elif roles.intersection(SUPERVISOR_ROLES):
        card_types = list(SUPERVISOR_CARD_TYPES)
        include_snapshot_summary = True
    elif roles.intersection(TEAM_ROLES):
        if not principal.user_id:
            return _forbidden("班组范围查询缺少用户 ID")
        team_codes = await store.scoped_team_codes(principal.user_id, target_warehouse)
        card_types = ["STALL_LEADER", "LOW_TRUST_CHECK"]
    else:
        if not principal.user_id:
            return _forbidden("货主范围查询缺少用户 ID")
        if "s1_ops" in roles:
            customer_role = "s1_ops"
            card_types = list(OPS_CARD_TYPES)
        else:
            customer_role = "s1_cs"
            card_types = list(CS_CARD_TYPES)
        cus_codes = await store.scoped_customer_codes(principal.user_id, target_warehouse, customer_role)

    try:
        cards, server_now = await store.list_drawer_cards(
            warehouse=target_warehouse,
            team_codes=team_codes,
            cus_codes=cus_codes,
            card_types=card_types,
            states=states,
            limit=limit,
            offset=offset,
        )
    except LookupError:
        return _unavailable("S1 持久化存储未启用")
    except Exception as exc:  # noqa: BLE001
        return _unavailable(f"S1 抽屉读取失败：{type(exc).__name__}")

    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "serverNow": server_now.isoformat(),
            "warehouse": target_warehouse,
            "pollAfterSeconds": 20,
            "hasMore": len(cards) == limit,
            "cards": [
                _card_payload(card, server_now, include_snapshot_summary=include_snapshot_summary)
                for card in cards
            ],
        },
    }
