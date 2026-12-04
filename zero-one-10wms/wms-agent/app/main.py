"""FastAPI 应用入口。

已挂载：
- `GET /agent/health`（匿名，F-006）
- `GET /agent/tools`（需合法 JWT，F-009）
- `POST /agent/query`（需合法 JWT，F-010）
- `GET /agent/trace/{traceId}`（需合法 JWT，F-010）
- `POST /agent/scan`、`GET /agent/scans/{id}`、`POST /agent/scans/{id}/retry`、
  `GET /agent/alerts`、`POST /agent/alerts/{id}/{ack,resolve,ignore}`（F-015，需合法 JWT）
- `GET /agent/s1/drawer/feed`（F-022，需人类 JWT，服务令牌 403）
- 巡检配置强制单仓（多仓拒绝启动）；队列 worker、SLA 超时看门狗、S1 tick 节拍调度与最小内部调度随 lifespan 启停
"""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from app.config import ensure_single_scan_warehouse, get_settings
from app.routers import health, query, tools
from app.scan.config import load_scan_config
from app.scan.repository import ScanStoreUnavailableError, build_scan_store
from app.scan.retention import RetentionScheduler
from app.scan.router import router as scan_router
from app.scan.scheduler import ScanScheduler
from app.scan.worker import ScanWorker
from app.security import AuthError
from app.service_token import ServiceTokenCache, reset_service_token_cache, set_service_token_cache
from app.s1.card_service import S1CardService
from app.s1.compensation import S1CompensationReconciler
from app.s1.compensation_runner import S1CompensationScheduler
from app.s1.compensation_store import PostgresCompensationStore
from app.s1.execution_steps import PostgresExecutionStepStore
from app.s1.expiry_source import ExpiryShadowSource
from app.s1.idempotency_source import GatewayIdempotencyReader
from app.s1.lifecycle import S1LifecycleScheduler, S1TimeoutWatcher
from app.s1.ops_source import OpsSnapshotSource
from app.s1.router import router as s1_router
from app.s1.repository import PostgresS1CardStore
from app.s1.tick_runner import S1TickRunner, S1TickScheduler
from app.s2.manifest_store import PostgresS2ManifestStore
from app.s2.budget_store import PostgresS2BudgetStore
from app.s2.proposal_store import PostgresS2ProposalStore
from app.s2.router import router as s2_router
from app.s1.trust_source import LotTrustSource
from app.storage import build_store
from app.tools.gateway_client import GatewayClient

logger = logging.getLogger(__name__)

CODE_PARAMS_INVALID = 9995


def configure_logging(level: str = "INFO") -> None:
    """给应用自己的 logger 装一个 root handler。

    uvicorn 只配置 uvicorn.* 这几个 logger，应用 logger（app.s1.* 等）在没有 root
    handler 时 INFO 会被直接丢弃——常驻节拍调度必须留下可读轨迹，否则「有没有在跑、
    跑了什么」只能靠翻数据库猜。
    """
    root = logging.getLogger()
    if root.handlers:
        return
    logging.basicConfig(
        level=getattr(logging, level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )


def create_app() -> FastAPI:
    """构造并返回应用实例。"""
    settings = get_settings()
    overrides: dict[str, object] = {}
    if "scan_warehouses" in settings.model_fields_set:
        overrides["warehouses"] = settings.scan_warehouses
    notification_overrides: dict[str, object] = {}
    if "notification_mode" in settings.model_fields_set:
        notification_overrides["mode"] = settings.notification_mode
    if "alert_recipients" in settings.model_fields_set:
        notification_overrides["recipients"] = settings.alert_recipients
    if notification_overrides:
        overrides["notifications"] = notification_overrides
    scan_config = load_scan_config(settings.scan_config_path, overrides=overrides)
    # 首版强制单仓：多仓配置直接拒绝启动（数据源尚不支持按仓库过滤）
    ensure_single_scan_warehouse(list(scan_config.document.warehouses))
    settings.scan_warehouses = list(scan_config.document.warehouses)
    settings.notification_mode = scan_config.document.notifications.mode
    settings.alert_recipients = list(scan_config.document.notifications.recipients)
    store = build_store(settings)
    scan_store = build_scan_store(settings.store_backend, settings.db_url)
    s1_store = (
        PostgresS1CardStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )
    s1_lifecycle = (
        S1LifecycleScheduler(S1TimeoutWatcher(s1_store))
        if s1_store is not None
        else None
    )
    # S2 只有 PG 存储（V024/V025 都在 wms_agent schema）；内存后端时端点统一 503。
    s2_manifest_store = (
        PostgresS2ManifestStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )
    s2_proposal_store = (
        PostgresS2ProposalStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )
    s2_budget_store = (
        PostgresS2BudgetStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )
    s1_card_service = S1CardService(s1_store) if s1_store is not None else None
    # 轴四只读源与可信度源与 tick 开关解耦：抽检协议（TBD-3）也要用它们取数。
    s1_warehouse = settings.service_warehouse or (
        settings.scan_warehouses[0] if settings.scan_warehouses else ""
    )
    s1_gateway_client = (
        GatewayClient(settings.gateway_url, timeout_seconds=settings.tool_timeout_seconds)
        if s1_store is not None and s1_warehouse
        else None
    )
    # 轴四只读影子源：只取效期报表，不调任何库存写口或外发口。
    s1_expiry_source = (
        ExpiryShadowSource(s1_gateway_client, settings, warehouse=s1_warehouse)
        if s1_gateway_client is not None
        else None
    )
    # 底座 A 批次可信度来源：同样只读，缺来源时轴四不判低可信。
    s1_trust_source = (
        LotTrustSource(s1_gateway_client, settings, warehouse=s1_warehouse)
        if s1_gateway_client is not None
        else None
    )
    # S1 tick 运行链路：只有 PG 后端且显式开启才装配，避免误发新卡。
    s1_tick_runner = None
    s1_tick_scheduler = None
    if s1_store is not None and s1_card_service is not None and settings.s1_tick_enabled:
        s1_source = OpsSnapshotSource(
            s1_gateway_client,
            settings,
            warehouse=s1_warehouse,
        )
        s1_tick_runner = S1TickRunner(
            store=s1_store,
            card_service=s1_card_service,
            source=s1_source,
            settings=settings,
            expiry_source=s1_expiry_source,
            trust_source=s1_trust_source,
        )
        s1_tick_scheduler = S1TickScheduler(
            s1_tick_runner, interval_seconds=settings.s1_tick_interval_seconds
        )

    # M3 前置 3（F-051）：跨库补偿对账。store 只在 PG 后端装配；对账器本身只是
    # 端口组合，影子期也能用手动端点演练。常驻调度默认关闭（每 60s 一拍）。
    s1_compensation_store = (
        PostgresCompensationStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )
    s1_compensation_reconciler = None
    if s1_compensation_store is not None and s1_gateway_client is not None:
        s1_compensation_reconciler = S1CompensationReconciler(
            s1_compensation_store,
            GatewayIdempotencyReader(s1_gateway_client, settings, warehouse=s1_warehouse),
            s1_compensation_store,
            limit=settings.s1_compensation_batch_limit,
        )
    s1_compensation_scheduler = None
    if s1_compensation_reconciler is not None and settings.s1_compensation_enabled:
        s1_compensation_scheduler = S1CompensationScheduler(
            s1_compensation_reconciler,
            interval_seconds=settings.s1_compensation_interval_seconds,
        )

    # 恢复台的只读数据源（F-077）：`agent_s1_execution_steps` 的逐步骤事实。
    # 只读，不参与调度；没有 PG 后端时端点返回 503，而不是假装空列表。
    s1_execution_step_store = (
        PostgresExecutionStepStore(settings.db_url)
        if settings.store_backend == "postgres" and settings.db_url
        else None
    )

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        """启动时确保 PG schema 存在；巡检 store 故障则拒绝启动。"""
        configure_logging(settings.log_level)
        for label, target in (
            ("trace", app.state.store),
            ("scan", app.state.scan_store),
            ("s1", app.state.s1_store),
        ):
            if target is None:
                continue
            ensure_schema = getattr(target, "ensure_schema", None)
            if ensure_schema is not None:
                try:
                    logger.info("%s schema ready: %s", label, await ensure_schema())
                except ScanStoreUnavailableError:
                    if label in {"scan", "s1"}:
                        # PG 故障拒绝：巡检依赖持久队列，不允许降级内存
                        raise
                    logger.warning("trace schema unavailable")
                except Exception as exc:  # noqa: BLE001
                    logger.warning("ensure %s schema failed: %s", label, type(exc).__name__)

        token_cache = ServiceTokenCache(
            refresh_skew_seconds=settings.service_token_refresh_skew_seconds,
            fallback_ttl_seconds=settings.service_token_ttl_seconds,
        )
        set_service_token_cache(token_cache)
        await token_cache.start(settings)

        worker = ScanWorker(
            store=app.state.scan_store,
            settings=settings,
            client=GatewayClient(
                settings.gateway_url, timeout_seconds=settings.tool_timeout_seconds
            ),
        )
        await worker.start()
        scheduler = ScanScheduler(
            store=app.state.scan_store, settings=settings,
            scan_config=app.state.scan_config,
        )
        await scheduler.start()
        # 保留与归档（ADR-020）：retention_enabled=false（默认）时 start() 只记一条日志
        retention = RetentionScheduler(store=app.state.scan_store, settings=settings)
        await retention.start()
        if app.state.s1_lifecycle is not None:
            await app.state.s1_lifecycle.start()
        if app.state.s1_tick_scheduler is not None:
            await app.state.s1_tick_scheduler.start()
        if app.state.s1_compensation_scheduler is not None:
            await app.state.s1_compensation_scheduler.start()
        try:
            yield
        finally:
            if app.state.s1_tick_scheduler is not None:
                await app.state.s1_tick_scheduler.stop()
            if app.state.s1_compensation_scheduler is not None:
                await app.state.s1_compensation_scheduler.stop()
            if app.state.s1_lifecycle is not None:
                await app.state.s1_lifecycle.stop()
            await retention.stop()
            await scheduler.stop()
            await worker.stop()
            await token_cache.stop()
            reset_service_token_cache()

    app = FastAPI(title="WMS Agent", version="0.1.0", lifespan=lifespan)
    app.state.settings = settings
    app.state.scan_config = scan_config
    app.state.store = store
    app.state.scan_store = scan_store
    app.state.s1_store = s1_store
    app.state.s2_manifest_store = s2_manifest_store
    app.state.s2_proposal_store = s2_proposal_store
    app.state.s2_budget_store = s2_budget_store
    app.state.s1_card_service = s1_card_service
    app.state.s1_lifecycle = s1_lifecycle
    app.state.s1_tick_runner = s1_tick_runner
    app.state.s1_tick_scheduler = s1_tick_scheduler
    app.state.s1_expiry_source = s1_expiry_source
    app.state.s1_trust_source = s1_trust_source
    app.state.s1_compensation_store = s1_compensation_store
    app.state.s1_execution_step_store = s1_execution_step_store
    app.state.s1_compensation_reconciler = s1_compensation_reconciler
    app.state.s1_compensation_scheduler = s1_compensation_scheduler
    app.state.s1_audit_target = settings.s1_audit_sample_target
    app.include_router(health.router, prefix="/agent")
    app.include_router(tools.router, prefix="/agent")
    app.include_router(query.router, prefix="/agent")
    app.include_router(scan_router, prefix="/agent")
    app.include_router(s1_router, prefix="/agent")
    app.include_router(s2_router, prefix="/agent")

    @app.exception_handler(AuthError)
    async def _auth_error_handler(request: Request, exc: AuthError) -> JSONResponse:
        """鉴权失败统一返回 401 外壳。"""
        return JSONResponse(
            status_code=401,
            content={"code": 401, "message": exc.message, "data": None},
        )

    @app.exception_handler(RequestValidationError)
    async def _validation_error_handler(
        request: Request, exc: RequestValidationError
    ) -> JSONResponse:
        """参数非法统一返回 9995 外壳，与 Java 侧语义一致。"""
        details = exc.errors()
        message = "参数校验失败"
        if details:
            first = details[0]
            location = ".".join(str(part) for part in first.get("loc", ()) if part != "body")
            message = f"{location}: {first.get('msg', '参数校验失败')}" if location else str(
                first.get("msg", message)
            )
        return JSONResponse(
            status_code=200,
            content={"code": CODE_PARAMS_INVALID, "message": message, "data": None},
        )

    return app


app = create_app()
