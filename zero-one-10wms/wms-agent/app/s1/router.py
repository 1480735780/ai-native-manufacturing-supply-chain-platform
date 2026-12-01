"""S1 人类抽屉只读 feed 与 TBD-3 抽检协议端点。"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from typing import Any
from zoneinfo import ZoneInfo

from fastapi import APIRouter, Body, Depends, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from app.s1 import audit, axis4, channel_rules, backtest, metrics
from app.s1.compensation import resume_block_reason
from app.s1.expiry_source import ExpiryShadowSource, apply_lot_trust
from app.s1.guard import GuardThresholds
from app.s1.repository import PostgresS1CardStore
from app.s1.trust_source import LotTrustSource, LotTrustSourceUnavailable
from app.security import Principal, check_warehouse_scope, is_service_account, require_principal

router = APIRouter(prefix="/s1")
CODE_SUCCESS = 10000
CODE_FORBIDDEN = 9997
CODE_UNAVAILABLE = 9998
CODE_BAD_REQUEST = 9994
MANAGEMENT_ROLES = frozenset({"gly", "role_admin", "admin", "ckjl"})
SUPERVISOR_ROLES = frozenset({"s1_sup"})
TEAM_ROLES = frozenset({"s1_ldr"})
CUSTOMER_ROLES = frozenset({"s1_ops", "s1_cs"})
# 抽检与仲裁属于「主管/管理层」职责：班组与货主只能看自己范围，不能改档位。
AUDIT_ROLES = MANAGEMENT_ROLES | SUPERVISOR_ROLES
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


# ----------------------------------------------------------------------------
# TBD-3 抽检协议：抽样、双人复核、仲裁、7 天影子窗口
# ----------------------------------------------------------------------------
class AuditBatchRequest(BaseModel):
    """建批次请求：仓库可省略（走令牌范围），目标数与随机种子可覆盖。"""

    warehouse: str | None = Field(default=None, max_length=32)
    target: int | None = Field(default=None, ge=1, le=1000)
    seed: int | None = None


class AuditReviewRequest(BaseModel):
    """复核请求：档位 + 是否为仲裁（仲裁人必须与两位复核人不同）。"""

    level: str = Field(min_length=1, max_length=16)
    adjudicate: bool = False


def _bad_request(message: str) -> JSONResponse:
    return JSONResponse(
        status_code=400,
        content={"code": CODE_BAD_REQUEST, "message": message, "data": None},
    )


def _audit_role_ok(principal: Principal) -> bool:
    return bool({role.lower() for role in principal.authorities} & AUDIT_ROLES)


def _store_of(request: Request) -> PostgresS1CardStore | None:
    return getattr(request.app.state, "s1_store", None)


def _load_channel_rules(settings: Any) -> tuple[tuple[channel_rules.ChannelRule, ...], str]:
    """加载渠道映射规则：优先规则文件，其次兼容旧的「货主→渠道」配置映射。"""
    path = str(getattr(settings, "s1_audit_channel_rules_path", "") or "").strip()
    if path:
        return channel_rules.load_rules(path), "RULE_FILE"
    mapping = {
        str(key): str(value)
        for key, value in getattr(settings, "s1_audit_channel_map", {}).items()
    }
    return channel_rules.rules_from_mapping(mapping), "CONFIG_MAP"


def _channel_stats(
    candidates: Sequence[Any],
    rules: Sequence[channel_rules.ChannelRule],
    rules_source: str,
) -> dict[str, Any]:
    """渠道分布与未映射占比（影子期监控指标）。"""
    total = len(candidates)
    unmapped = sum(
        1 for item in candidates if item.channel_source == channel_rules.SOURCE_UNKNOWN
    )
    by_source: dict[str, int] = {}
    for item in candidates:
        by_source[item.channel_source] = by_source.get(item.channel_source, 0) + 1
    return {
        "source": rules_source,
        "ruleCount": len(rules),
        "candidates": total,
        "unmapped": unmapped,
        "unknownRatio": round(unmapped / total, 4) if total else 0.0,
        "bySource": by_source,
    }


@router.post("/audit/batches", response_model=None)
async def create_audit_batch(
    request: Request,
    payload: AuditBatchRequest | None = Body(default=None),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """按当前效期批次抽样，落一个抽检批次（只写审计面，不触碰库存）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可创建抽检批次")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可发起抽检")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    expiry_source: ExpiryShadowSource | None = getattr(
        request.app.state, "s1_expiry_source", None
    )
    trust_source: LotTrustSource | None = getattr(request.app.state, "s1_trust_source", None)
    if expiry_source is None:
        return _unavailable("轴四效期数据源未装配")

    settings = request.app.state.settings
    body = payload or AuditBatchRequest()
    try:
        warehouse = check_warehouse_scope(
            principal, body.warehouse, list(settings.scan_warehouses)
        )
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    moment = datetime.now(timezone.utc)
    target = body.target or int(getattr(settings, "s1_audit_sample_target", audit.SAMPLE_TARGET))
    seed = body.seed if body.seed is not None else int(moment.timestamp())
    warnings: list[str] = []
    try:
        expiry = await expiry_source.fetch(now=moment)
    except Exception as exc:  # noqa: BLE001
        return _unavailable(f"效期数据源不可用：{type(exc).__name__}")
    if expiry.skipped_rows:
        warnings.append(
            f"效期报表 {expiry.rows_total} 行中有 {expiry.skipped_rows} 行缺关键字段，已跳过"
        )
    lots = expiry.lots
    if trust_source is not None and lots:
        try:
            trust = await trust_source.fetch(
                cus_codes=sorted({lot.cus_code for lot in lots if lot.cus_code}),
                now=moment,
            )
            lots, matched, unknown = apply_lot_trust(lots, trust.levels)
            warnings.append(f"可信度命中 {matched} 批、未命中 {unknown} 批")
        except LotTrustSourceUnavailable as exc:
            warnings.append(f"可信度数据源不可用（不判低可信）：{exc.reason}")

    rules, rules_source = _load_channel_rules(settings)
    if rules_source == "RULE_FILE":
        warnings.append(f"渠道映射已按规则文件求值（{len(rules)} 条规则）")
    findings, axis_warnings = axis4.evaluate_axis4(lots, now=moment)
    warnings.extend(axis_warnings)
    candidates = audit.build_candidates(
        lots,
        channel_map={
            str(key): str(value) for key, value in settings.s1_audit_channel_map.items()
        },
        findings=findings,
        now=moment,
        rules=rules,
    )
    try:
        samples, stats = audit.stratified_sample(
            candidates,
            target=target,
            seed=seed,
            channel_floor=Decimal(str(settings.s1_audit_channel_floor)),
        )
    except audit.AuditError as exc:
        return _bad_request(str(exc))

    batch_id = f"AUD-{warehouse}-{moment:%Y%m%dT%H%M%S}-{seed}"
    try:
        inserted = await store.create_audit_batch(
            batch_id=batch_id,
            warehouse=warehouse,
            policy_version=str(settings.s1_tick_policy_version),
            sample_target=target,
            seed=seed,
            channel_floor=Decimal(str(settings.s1_audit_channel_floor)),
            created_by=principal.user_name or principal.user_id,
            attributes={"warnings": warnings, "sampleStats": stats.as_dict()},
            samples=samples,
        )
    except Exception as exc:  # noqa: BLE001
        return _unavailable(f"抽检批次落库失败：{type(exc).__name__}")

    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "batchId": batch_id,
            "warehouse": warehouse,
            "inserted": inserted,
            "target": target,
            "seed": seed,
            "sampleStats": stats.as_dict(),
            "channelStats": _channel_stats(candidates, rules, rules_source),
            "warnings": warnings,
            "nextStep": "两位复核人分别 POST /agent/s1/audit/samples/{id}/review",
        },
    }


@router.get("/audit/channel-rules", response_model=None)
async def list_channel_rules(
    request: Request,
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """只读查看当前生效的渠道映射规则（规则内容属业务资产，工程侧只做求值与留痕）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可查看渠道映射规则")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看渠道映射规则")
    settings = request.app.state.settings
    try:
        rules, source = _load_channel_rules(settings)
    except channel_rules.ChannelRuleError as exc:
        return _bad_request(str(exc))
    by_type: dict[str, int] = {}
    for rule in rules:
        by_type[rule.match_type] = by_type.get(rule.match_type, 0) + 1
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "source": source,
            "ruleCount": len(rules),
            "byMatchType": by_type,
            "rules": [rule.as_dict() for rule in rules],
            "unmappedPolicy": "未命中一律 OTHER + UNKNOWN_SOURCE（Fail-Safe），影子期统计 unknown_ratio",
        },
    }


@router.post("/audit/samples/{sample_id}/review", response_model=None)
async def review_audit_sample(
    request: Request,
    sample_id: int,
    payload: AuditReviewRequest,
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """登记复核或仲裁：同一人不能复核两次，两人不一致时必须第三人仲裁。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可登记复核")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可登记复核")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    reviewer = principal.user_name or principal.user_id or ""
    try:
        sample = await store.record_audit_review(
            sample_id,
            reviewer=reviewer,
            level=payload.level.strip().lower(),
            adjudicate=bool(payload.adjudicate),
        )
    except audit.AuditError as exc:
        return _bad_request(str(exc))
    except LookupError as exc:
        return _unavailable(str(exc))
    except Exception as exc:  # noqa: BLE001
        return _unavailable(f"复核登记失败：{type(exc).__name__}")

    summary = None
    batch_id = sample.get("batch_id")
    if batch_id:
        samples = await store.list_audit_samples(
            warehouse=str(sample.get("warehouse")),
            batch_id=str(batch_id),
        )
        summary = audit.summarize(samples).as_dict()
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "sample": _json_safe(sample),
            "summary": summary,
        },
    }


@router.get("/audit/batches/{batch_id}", response_model=None)
async def audit_batch_summary(
    request: Request,
    batch_id: str,
    principal: Principal = Depends(require_principal),
    warehouse: str | None = Query(default=None, max_length=32),
) -> dict[str, Any] | JSONResponse:
    """查批次与达标情况（准确率、高门槛识别率、冲突与严重漏保护）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问抽检结果")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看抽检结果")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    settings = request.app.state.settings
    try:
        target_warehouse = check_warehouse_scope(
            principal, warehouse, list(settings.scan_warehouses)
        )
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    batch = await store.get_audit_batch(batch_id, warehouse=target_warehouse)
    if batch is None:
        return _unavailable(f"抽检批次不存在：{batch_id}")
    samples = await store.list_audit_samples(
        warehouse=target_warehouse,
        batch_id=batch_id,
        limit=1000,
    )
    summary = audit.summarize(samples, target=int(batch.get("sample_target") or audit.SAMPLE_TARGET))
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "batch": _json_safe(batch),
            "summary": summary.as_dict(),
            "samples": [_json_safe(item) for item in samples],
        },
    }


@router.get("/audit/shadow-window", response_model=None)
async def audit_shadow_window(
    request: Request,
    principal: Principal = Depends(require_principal),
    warehouse: str | None = Query(default=None, max_length=32),
    days: int = Query(default=audit.SHADOW_DAYS, ge=1, le=30),
) -> dict[str, Any] | JSONResponse:
    """连续 N 天影子窗口：天数不足或出现严重漏保护都不算通过。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问影子窗口")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看影子窗口")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    settings = request.app.state.settings
    try:
        target_warehouse = check_warehouse_scope(
            principal, warehouse, list(settings.scan_warehouses)
        )
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    since = datetime.now(timezone.utc) - timedelta(days=days + 1)
    samples = await store.list_audit_samples_by_time(
        warehouse=target_warehouse, since=since
    )
    verdict = audit.shadow_window(audit.group_daily(samples), days=days)
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "warehouse": target_warehouse,
            **verdict.as_dict(),
        },
    }


@router.get("/runtime/guard", response_model=None)
async def runtime_guard(
    request: Request,
    principal: Principal = Depends(require_principal),
    warehouse: str | None = Query(default=None, max_length=32),
    minutes: int = Query(default=15, ge=1, le=120),
) -> dict[str, Any] | JSONResponse:
    """熔断总闸只读视图：当前状态 + 最近 N 分钟告警速率与待处理队列。

    总闸本身在每拍 tick 里按 §4.1 自动判定（连续 2 分钟越限降级、连续 10 分钟回落恢复），
    这里只把「为什么是现在这个状态」摊开给运维看，不提供手改开关的写口。
    """

    if is_service_account(principal):
        return _forbidden("服务令牌不可访问运行时总闸")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看运行时总闸")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")
    settings = request.app.state.settings
    try:
        target_warehouse = check_warehouse_scope(
            principal, warehouse, list(settings.scan_warehouses)
        )
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    row = await store.load_runtime_guard(target_warehouse)
    thresholds = GuardThresholds.from_guard_row(row)
    backlog = await store.count_open_cards(target_warehouse)
    now = datetime.now(timezone.utc)
    since = now.replace(second=0, microsecond=0) - timedelta(minutes=minutes)
    raw = await store.list_alert_minutes(target_warehouse, since=since)
    series = []
    floor = now.replace(second=0, microsecond=0)
    for offset in range(minutes - 1, -1, -1):
        minute = floor - timedelta(minutes=offset)
        series.append(
            {
                "minute": minute.isoformat(),
                "alerts": int(raw.get(minute, 0)),
                "backlog": backlog,
            }
        )
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "warehouse": target_warehouse,
            "degraded": bool(row and row.get("degraded")),
            "reason": (row or {}).get("degrade_reason"),
            "degradedAt": _json_safe((row or {}).get("degraded_at")),
            "recoveredAt": _json_safe((row or {}).get("recovered_at")),
            "updatedAt": _json_safe((row or {}).get("updated_at")),
            "backlog": backlog,
            "thresholds": thresholds.as_dict(),
            "samples": series,
        },
    }

# ---------------------------------------------------------------------------
# 每日 12 项 KPI（§4.3）
# ---------------------------------------------------------------------------

METRIC_TIMEZONE = "Asia/Shanghai"


class MetricsRollupRequest(BaseModel):
    warehouse: str | None = None
    metric_date: str | None = None


def _metric_day_window(metric_date: date) -> tuple[datetime, datetime]:
    """把「某个自然日」按仓时区换算成 UTC 左闭右开区间。"""
    tz = ZoneInfo(METRIC_TIMEZONE)
    start = datetime(metric_date.year, metric_date.month, metric_date.day, tzinfo=tz)
    return start.astimezone(timezone.utc), (start + timedelta(days=1)).astimezone(timezone.utc)


def _parse_metric_date(value: str | None) -> date:
    if not value:
        return (datetime.now(ZoneInfo(METRIC_TIMEZONE)) - timedelta(days=1)).date()
    try:
        return date.fromisoformat(value)
    except ValueError as exc:
        raise ValueError(f"metric_date 必须是 YYYY-MM-DD：{exc}") from exc


def _metric_row_payload(row: dict[str, Any]) -> dict[str, Any]:
    metrics_payload = row["metrics"] or {}
    # 观测指标放在 metrics 的 "observations" 命名空间里，单独提出来给前端更方便。
    observations = metrics_payload.get("observations") if isinstance(metrics_payload, dict) else None
    if observations:
        observations = {_camel_case(key): value for key, value in observations.items()}
    return {
        "metricDate": row["metric_date"].isoformat(),
        "warehouse": row["warehouse"],
        "timezone": row["timezone"],
        "metrics": metrics_payload,
        "observations": observations,
        "updatedAt": _json_safe(row.get("updated_at")),
    }


@router.post("/metrics/daily/rollup", response_model=None)
async def rollup_metrics(
    request: Request,
    payload: MetricsRollupRequest | None = Body(default=None),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """按某仓某日聚合 12 项 KPI 并落 ``agent_s1_metric_daily``（重跑覆盖）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可触发 KPI 聚合")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可触发 KPI 聚合")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")

    settings = request.app.state.settings
    body = payload or MetricsRollupRequest()
    try:
        warehouse = check_warehouse_scope(
            principal, body.warehouse, list(settings.scan_warehouses)
        )
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))
    try:
        metric_date = _parse_metric_date(body.metric_date)
    except ValueError as exc:
        return _bad_request(str(exc))

    day_start, day_end = _metric_day_window(metric_date)
    counts = await store.collect_day_counts(
        warehouse=warehouse, day_start=day_start, day_end=day_end
    )
    daily = metrics.evaluate_day(
        metric_date,
        warehouse,
        counts=metrics.DayCounts(**counts),
        timezone=METRIC_TIMEZONE,
    )
    saved = await store.save_metric_daily(
        metric_date=metric_date,
        warehouse=warehouse,
        metrics=daily.metrics_payload(),
        timezone=METRIC_TIMEZONE,
    )
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "row": _metric_row_payload(saved),
            "summary": metrics.summarize_day(daily),
        },
    }

@router.get("/metrics/daily", response_model=None)
async def list_metrics(
    request: Request,
    warehouse: str | None = Query(default=None),
    days: int = Query(default=7, ge=1, le=90),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """读取最近若干天的 KPI 行（只读；没聚合过的日子不会出现）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问 KPI 面板")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看 KPI 面板")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")

    settings = request.app.state.settings
    try:
        target = check_warehouse_scope(principal, warehouse, list(settings.scan_warehouses))
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    today = datetime.now(ZoneInfo(METRIC_TIMEZONE)).date()
    rows = await store.load_metric_daily(
        warehouse=target,
        date_from=today - timedelta(days=days - 1),
        date_to=today,
    )
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "warehouse": target,
            "days": days,
            "serverNow": datetime.now(timezone.utc).astimezone(ZoneInfo(METRIC_TIMEZONE)).isoformat(),
            "rows": [_metric_row_payload(row) for row in rows],
        },
    }

@router.get("/backtest/exit-evidence", response_model=None)
async def backtest_exit_evidence(
    request: Request,
    warehouse: str | None = Query(default=None),
    limit: int = Query(default=5000, ge=1, le=20000),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """TBD-1 轴一退出证据（只读；样本不足就说不足，不给乐观结论）。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问轴一退出证据")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看轴一退出证据")
    store = _store_of(request)
    if store is None:
        return _unavailable("S1 持久化存储未启用")

    settings = request.app.state.settings
    try:
        target = check_warehouse_scope(principal, warehouse, list(settings.scan_warehouses))
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    rows = await store.list_backtest_samples(warehouse=target, limit=limit)
    try:
        evidence = backtest.evaluate_exit_evidence(rows, warehouse=target)
    except backtest.BacktestError as exc:
        return _bad_request(f"回测样本不可用：{exc}")
    return {"code": CODE_SUCCESS, "message": "ok", "data": evidence.as_dict()}

# ---------------------------------------------------------------------------
# M3 前置 3（F-051）：跨库补偿对账。
# 只读端点与「手动跑一轮」放在这里，方便影子期在没有常驻调度的情况下演练；
# 真正的状态推进（PG 收敛 / 步骤卡死标记）由 S1CompensationReconciler 完成。
# ---------------------------------------------------------------------------


def _compensation_store_of(request: Request):
    return getattr(request.app.state, "s1_compensation_store", None)


def _compensation_reconciler_of(request: Request):
    return getattr(request.app.state, "s1_compensation_reconciler", None)


@router.post("/executions/compensation/reconcile", response_model=None)
async def reconcile_compensation(
    request: Request,
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """手动跑一轮补偿对账（运维演练用）；常驻调度开启时同样逻辑每 60s 跑一次。"""
    if is_service_account(principal):
        return _forbidden("服务令牌不可触发补偿对账")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可触发补偿对账")
    reconciler = _compensation_reconciler_of(request)
    if reconciler is None:
        return _unavailable("补偿对账未装配（需要 PG 存储后端与网关客户端）")

    try:
        report = await reconciler.run_once()
    except Exception as exc:  # noqa: BLE001 - 对账失败要如实回 5xx，不吞
        return JSONResponse(
            status_code=503,
            content={"code": CODE_UNAVAILABLE, "message": f"补偿对账失败：{type(exc).__name__}", "data": None},
        )
    return {"code": CODE_SUCCESS, "message": "ok", "data": report.as_dict()}


@router.get("/executions/{execution_id}/guard", response_model=None)
async def execution_guard(
    request: Request,
    execution_id: str,
    warehouse: str | None = Query(default=None),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """恢复台前置守卫（只读）：只有 PARTIAL_FAILED 放行 `/resume`。

    这里不提供执行恢复本身：Saga 重放属于 M3 放行后的工作，先把「什么状态不许恢复」
    做成可查询的事实，避免前端或运维凭印象续跑一笔已经 COMPENSATED 的执行。
    """
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问执行守卫")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看执行守卫")
    store = _compensation_store_of(request)
    if store is None:
        return _unavailable("补偿对账存储未装配（需要 PG 存储后端）")

    settings = request.app.state.settings
    try:
        check_warehouse_scope(principal, warehouse, list(settings.scan_warehouses))
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    try:
        execution = await store.get_execution(execution_id)
    except Exception as exc:  # noqa: BLE001
        return JSONResponse(
            status_code=503,
            content={"code": CODE_UNAVAILABLE, "message": f"读取执行失败：{type(exc).__name__}", "data": None},
        )
    if execution is None:
        return JSONResponse(
            status_code=404,
            content={"code": CODE_BAD_REQUEST, "message": "执行不存在", "data": None},
        )

    reason = resume_block_reason(execution.status)
    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "executionId": execution.execution_id,
            "cardId": execution.card_id,
            "status": execution.status,
            "resumable": reason is None,
            "blockReason": reason,
            "stepCount": len(execution.steps),
            "updatedAt": execution.updated_at.isoformat() if execution.updated_at else None,
        },
    }


def _execution_step_store_of(request: Request) -> Any:
    return getattr(request.app.state, "s1_execution_step_store", None)


@router.get("/executions/{execution_id}/steps", response_model=None)
async def execution_steps(
    request: Request,
    execution_id: str,
    warehouse: str | None = Query(default=None),
    principal: Principal = Depends(require_principal),
) -> dict[str, Any] | JSONResponse:
    """恢复台只读：Saga 每一步的事实（状态、幂等键、失败码）。

    只读边界：续跑与补偿收割是 M3 放行后的动作，这里只回答「走到第几步、哪一步
    失败、失败码是什么」。步骤表为空时返回空列表而不是 404 —— `agent_s1_executions`
    与步骤表不是同一时刻写的，用 404 会把「还没有步骤」误报成「执行不存在」。
    """
    if is_service_account(principal):
        return _forbidden("服务令牌不可访问执行步骤")
    if not _audit_role_ok(principal):
        return _forbidden("仅调度主管或管理层可查看执行步骤")
    store = _execution_step_store_of(request)
    if store is None:
        return _unavailable("执行步骤存储未装配（需要 PG 存储后端）")

    settings = request.app.state.settings
    try:
        check_warehouse_scope(principal, warehouse, list(settings.scan_warehouses))
    except Exception as exc:  # noqa: BLE001
        return _forbidden(str(exc))

    try:
        rows = await store.steps(execution_id)
    except Exception as exc:  # noqa: BLE001
        return JSONResponse(
            status_code=503,
            content={
                "code": CODE_UNAVAILABLE,
                "message": f"读取执行步骤失败：{type(exc).__name__}",
                "data": None,
            },
        )

    return {
        "code": CODE_SUCCESS,
        "message": "ok",
        "data": {
            "executionId": execution_id,
            "stepCount": len(rows),
            "steps": [
                {
                    "stepSeq": row.step_seq,
                    "actionCode": row.action_code,
                    "status": row.status,
                    "idempotencyKey": row.idempotency_key,
                    "errorCode": row.error_code,
                    "errorMessage": row.error_message,
                }
                for row in rows
            ],
        },
    }
