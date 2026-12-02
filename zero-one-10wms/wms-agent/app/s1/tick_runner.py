"""S1 tick 运行链路：能力开关 → 运行熔断 → 租约 → 真实数据源 → 落卡。

这一层把 F-021（轴引擎）与 F-022（落库 + 抽屉）接成真正会自己跑的链路：
每 5 分钟一拍，先读能力开关与运行熔断闸，再抢节拍租约，最后取真实作业水位、
算候选卡并落库。

刻意不做的事：
- 不引入通用 cron（固定 5 分钟步长，槽位按 epoch 对齐，重启落在同一槽位即幂等重放）；
- 不在拿不到真实数据时用默认值凑一拍的 WIP（宁可这一拍不出卡）；
- 不在熔断态推新卡（`degraded=true` 只采不推：快照照落，卡片不建）；
- 不碰 ExecGrant 业务端点、前端与 live 放行（用户已明确本片不做）。
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
import uuid
from dataclasses import dataclass, replace
from datetime import datetime, timedelta, timezone
from typing import Callable

from app.config import Settings
from app.s1 import axis4
from app.s1.card_service import CardPersistenceError, S1CardService, build_snapshot_row
from app.s1.expiry_source import ExpiryShadowSource, ExpirySourceUnavailable, apply_lot_trust
from app.s1.guard import (
    GuardDecision,
    GuardError,
    GuardThresholds,
    build_samples,
    evaluate_guard,
)
from app.s1.ops_source import OpsSnapshotSource, OpsSourceUnavailable
from app.s1.repository import PostgresS1CardStore
from app.s1.tick import CAP_AXIS4, MODE_DISABLED, TickResult, evaluate, freeze_snapshot
from app.s1.trust_source import LotTrustSource, LotTrustSourceUnavailable
from app.scan.worker import worker_identity

logger = logging.getLogger(__name__)

# 一拍的结果状态。
RUN_OK = "ok"
RUN_DEGRADED = "degraded"
RUN_SKIPPED = "skipped"
RUN_FAILED = "failed"

# 工序顺序：下架段 → 在途段 → 复核段（与 PRD §5 轴二三段口径一致）。
STAGE_ORDER = ("DOWN_PICK", "IN_TRANSIT", "LOAD_RECHECK")


def _minute_floor(value: datetime) -> datetime:
    """把时间归一为 UTC 分钟（naive 视为 UTC，与库内 timestamptz 对齐后再比较）。"""

    moment = value if value.tzinfo is not None else value.replace(tzinfo=timezone.utc)
    return moment.astimezone(timezone.utc).replace(second=0, microsecond=0)


def _samples_since(samples, onset: datetime | None):
    """只保留降级起点之后的分钟样本。

    「连续 10 分钟回落」必须从降级那一刻开始算：如果拿降级前本来就满足回落条件的
    历史分钟充数，总闸会在写完降级状态的下一拍立刻自我解除，滞回形同虚设。
    """

    if onset is None:
        # 人工置降级（没有记录起点）时同样不给历史充数：只从当前分钟开始计回落。
        return samples[-1:]
    start = _minute_floor(onset)
    return tuple(sample for sample in samples if sample.minute >= start)


@dataclass(frozen=True)
class TickRunOutcome:
    """一拍的结果摘要；供日志、测试断言与后续观测使用。"""

    status: str
    reason: str
    warehouse: str
    tick_at: datetime
    cards_created: int = 0
    cards_replayed: int = 0
    blocked: int = 0
    snapshot_saved: bool = False
    warnings: tuple[str, ...] = ()


class S1TickRunner:
    """执行一拍：读开关与熔断 → 抢租约 → 取数 → 算 → 落卡。"""

    def __init__(
        self,
        store: PostgresS1CardStore,
        card_service: S1CardService,
        source: OpsSnapshotSource,
        settings: Settings,
        *,
        expiry_source: ExpiryShadowSource | None = None,
        trust_source: LotTrustSource | None = None,
        owner: str | None = None,
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._store = store
        self._card_service = card_service
        self._source = source
        self._settings = settings
        # 轴四只读影子源；为 None 时本拍不做轴四评估（不影响主拍三轴）。
        self._expiry_source = expiry_source
        # 底座 A 批次可信度来源；一次性传入 N 个货主，用于把效期批次补上来源档位。
        self._trust_source = trust_source
        # 仓库在数据源构造时就固定了，这里缓存一份避免每拍再取。
        self._warehouse = source.warehouse
        # 租约持有者标识沿用巡检 worker 的约定（主机 + 进程 + 随机后缀）。
        self._owner = owner or worker_identity()
        self._clock = clock or (lambda: datetime.now().astimezone())
        # 单拍分段计时。runner 是每仓一份、靠租约保证同一时刻只有一拍在跑，
        # 所以用实例字段记分段点即可；并发场景由租约挡在门外。
        self._phase_marks: dict[str, float] = {}

    @property
    def owner(self) -> str:
        return self._owner

    @property
    def warehouse(self) -> str:
        return self._warehouse

    async def run_once(self, tick_at: datetime | None = None) -> TickRunOutcome:
        """跑一拍，并把这一拍的结果记一行（ok / degraded / skipped / failed 都记）。

        记账本身不参与业务判断：写失败只打日志，绝不改变这一拍的返回值。
        """
        self._phase_marks = {"start": time.perf_counter()}
        started_at = datetime.now(timezone.utc)
        outcome = await self._run_once(tick_at)
        finished_at = datetime.now(timezone.utc)
        await self._record_tick_run(outcome, started_at, finished_at)
        return outcome

    async def _record_tick_run(
        self,
        outcome: TickRunOutcome,
        started_at: datetime,
        finished_at: datetime,
    ) -> None:
        marks = self._phase_marks

        def span(begin: str, end: str) -> int | None:
            if begin in marks and end in marks:
                return max(0, int(round((marks[end] - marks[begin]) * 1000)))
            return None

        row = {
            "tick_run_id": uuid.uuid4().hex,
            "warehouse": outcome.warehouse or self._warehouse,
            "tick_at": outcome.tick_at,
            "started_at": started_at,
            "finished_at": finished_at,
            "duration_ms": max(0, int(round((finished_at - started_at).total_seconds() * 1000))),
            "fetch_ms": span("start", "fetch"),
            "eval_ms": span("fetch", "eval"),
            "persist_ms": span("eval", "persist"),
            "status": outcome.status,
            "reason": outcome.reason,
            "snapshot_saved": outcome.snapshot_saved,
            "cards_created": outcome.cards_created,
            "cards_replayed": outcome.cards_replayed,
            "blocked": outcome.blocked,
            "owner": self._owner,
        }
        save = getattr(self._store, "save_tick_run", None)
        if save is None:
            return
        try:
            await save(row)
        except Exception:  # noqa: BLE001 - 记账失败不影响调度
            logger.warning("S1 单拍记账异常（不影响调度）：仓库=%s", row["warehouse"], exc_info=True)

    async def _run_once(self, tick_at: datetime | None = None) -> TickRunOutcome:
        """跑一拍。

        ``tick_at`` 是快照的业务时刻（调度器给槽位对齐值）；租约与熔断判断用真实当前时刻。
        """
        warehouse = self._warehouse
        now = self._clock()
        moment = tick_at or now
        switches = await self._store.load_capability_switches(warehouse)
        guard = await self._store.load_runtime_guard(warehouse)
        decision, guard_warnings = await self._refresh_guard(warehouse, now, guard)
        degraded = decision.degraded
        degrade_reason = decision.reason or ""

        acquired, fencing_token = await self._store.acquire_tick_lease(
            warehouse, self._owner, now, lease_seconds=self._settings.s1_tick_lease_seconds
        )
        if not acquired:
            return TickRunOutcome(
                status=RUN_SKIPPED,
                reason="lease_held_by_other_worker",
                warehouse=warehouse,
                tick_at=moment,
            )

        lease_lost = asyncio.Event()
        heartbeat = asyncio.create_task(
            self._heartbeat(warehouse, fencing_token, lease_lost),
            name="s1-tick-heartbeat",
        )
        try:
            async with asyncio.timeout(self._settings.s1_tick_budget_seconds):
                outcome = await self._run_tick(
                    moment=moment,
                    switches=switches,
                    degraded=degraded,
                    degrade_reason=degrade_reason,
                    lease_lost=lease_lost,
                )
                if guard_warnings:
                    outcome = replace(outcome, warnings=outcome.warnings + guard_warnings)
                # 拍内告警（能力开关停发、数据源跳过等）必须进日志：只写进返回值
                # 的话，常驻运行的人看不到「这一拍为什么少了几张卡」。
                for warning in outcome.warnings:
                    logger.warning("S1 tick 拍内告警：仓库=%s %s", warehouse, warning)
                return outcome
        except TimeoutError:
            logger.warning("S1 tick 超预算（%.1fs）：仓库=%s", self._settings.s1_tick_budget_seconds, warehouse)
            return TickRunOutcome(
                status=RUN_FAILED,
                reason="budget_exceeded",
                warehouse=warehouse,
                tick_at=moment,
            )
        except CardPersistenceError as exc:
            # 同一槽位已被前一个进程（或上一拍）服务过，且本拍数据与既有快照不一致：
            # 既有快照是审计事实，不覆盖；本拍按“已服务过”跳过，不让常驻调度中断。
            logger.warning("S1 tick 快照冲突（本拍跳过，不覆盖既有快照）：仓库=%s 原因=%s", warehouse, exc)
            return TickRunOutcome(
                status=RUN_SKIPPED,
                reason=f"snapshot_conflict:{exc}",
                warehouse=warehouse,
                tick_at=moment,
            )
        except Exception as exc:  # noqa: BLE001 - 常驻调度不能因单拍异常中断
            # 单拍失败只影响这一拍：租约照常释放，下一槽位继续跑。
            logger.warning("S1 tick 失败：仓库=%s 原因=%s", warehouse, type(exc).__name__)
            return TickRunOutcome(
                status=RUN_FAILED,
                reason=f"error:{type(exc).__name__}",
                warehouse=warehouse,
                tick_at=moment,
            )
        finally:
            heartbeat.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await heartbeat
            with contextlib.suppress(Exception):
                await self._store.release_tick_lease(warehouse, self._owner, fencing_token, now)

    async def _run_tick(
        self,
        *,
        moment: datetime,
        switches: dict[str, str],
        degraded: bool,
        degrade_reason: str,
        lease_lost: asyncio.Event,
    ) -> TickRunOutcome:
        warehouse = self._warehouse
        try:
            ops = await self._source.fetch()
        except OpsSourceUnavailable as exc:
            # 拿不到真实作业水位就不算这一拍：宁可不出卡，也不推虚构的瓶口。
            logger.warning("S1 tick 数据源不可用：仓库=%s 原因=%s", warehouse, exc.reason)
            return TickRunOutcome(
                status=RUN_SKIPPED,
                reason=f"ops_source_unavailable:{exc.reason}",
                warehouse=warehouse,
                tick_at=moment,
            )
        if lease_lost.is_set():
            return TickRunOutcome(
                status=RUN_SKIPPED,
                reason="lease_lost",
                warehouse=warehouse,
                tick_at=moment,
            )
        self._phase_marks["fetch"] = time.perf_counter()

        snapshot = freeze_snapshot(
            warehouse=warehouse,
            tick_at=moment,
            wip=ops.wip,
            headcount_by_stage=self._settings.s1_tick_headcount_by_stage,
            base_rate_per_minute=self._settings.s1_tick_base_rate_per_minute,
            policy_version=self._settings.s1_tick_policy_version,
            capability=switches,
            in_flight=ops.in_flight,
            stage_order=STAGE_ORDER,
            notes=self._notes(ops),
        )
        expiry_lots, expiry_warnings = await self._fetch_expiry(moment, switches)
        result = evaluate(
            snapshot,
            cold_start=self._settings.s1_tick_cold_start,
            expiry_lots=expiry_lots,
        )
        result = TickResult(
            snapshot=result.snapshot,
            cards=result.cards,
            warnings=result.warnings + tuple(expiry_warnings),
            damping=result.damping,
            cold_start=result.cold_start,
            badge=result.badge,
        )

        self._phase_marks["eval"] = time.perf_counter()

        if degraded:
            # 只采不推：熔断闸拉响时冻结并落快照，但不建任何新卡。
            await self._store.save_snapshot(build_snapshot_row(snapshot))
            self._phase_marks["persist"] = time.perf_counter()
            logger.warning(
                "S1 tick 处于降级态（只采不推）：仓库=%s 原因=%s", warehouse, degrade_reason or "degraded"
            )
            return TickRunOutcome(
                status=RUN_DEGRADED,
                reason=degrade_reason or "degraded",
                warehouse=warehouse,
                tick_at=moment,
                snapshot_saved=True,
                warnings=result.warnings,
            )

        persisted = await self._card_service.persist_tick(result)
        self._phase_marks["persist"] = time.perf_counter()
        created = sum(1 for item in persisted.cards if item.created)
        replayed = sum(1 for item in persisted.cards if not item.created)
        return TickRunOutcome(
            status=RUN_OK,
            reason="ok",
            warehouse=warehouse,
            tick_at=moment,
            cards_created=created,
            cards_replayed=replayed,
            blocked=len(persisted.blocked),
            snapshot_saved=True,
            warnings=persisted.warnings,
        )

    async def _heartbeat(
        self, warehouse: str, fencing_token: int, lease_lost: asyncio.Event
    ) -> None:
        """按心跳周期续约；续约失败说明租约已被别人接管，本拍随即中止。"""
        interval = max(1.0, float(self._settings.s1_tick_heartbeat_seconds))
        while True:
            await asyncio.sleep(interval)
            try:
                renewed = await self._store.renew_tick_lease(
                    warehouse,
                    self._owner,
                    fencing_token,
                    self._clock(),
                    lease_seconds=self._settings.s1_tick_lease_seconds,
                )
            except Exception as exc:  # noqa: BLE001 - 心跳失败不能拖垮整拍
                logger.warning("S1 tick 心跳异常：%s", type(exc).__name__)
                continue
            if not renewed:
                logger.warning("S1 tick 租约续约失败（已被接管）：仓库=%s", warehouse)
                lease_lost.set()
                return

    async def _refresh_guard(
        self,
        warehouse: str,
        now: datetime,
        guard_row: dict | None,
    ):
        """按 §4.1 自动滞回刷新熔断总闸，必要时回写 `agent_s1_runtime_guard`。

        总闸必须自己会拉响也会自己解除：只靠人工改库，等于把「过载保护」变成一句口号；
        但只要写库就必须带滞回（连续 2 分钟越限才降级、连续 10 分钟双指标回落才恢复），
        否则阈值附近会把总闸拉成开关噪声。
        """

        try:
            thresholds = GuardThresholds.from_guard_row(guard_row)
            window = max(thresholds.trip_minutes, thresholds.recover_hold_minutes) + 1
            floor = now.astimezone(timezone.utc).replace(second=0, microsecond=0)
            since = floor - timedelta(minutes=window)
            raw = await self._store.list_alert_minutes(warehouse, since=since)
            alerts = {
                key.astimezone(timezone.utc).replace(second=0, microsecond=0): value
                for key, value in raw.items()
            }
            backlog = await self._store.count_open_cards(warehouse)
            samples = build_samples(now=now, minutes=window, alert_rows=alerts, backlog=backlog)
            current_degraded = bool(guard_row and guard_row.get("degraded"))
            if current_degraded:
                samples = _samples_since(samples, (guard_row or {}).get("degraded_at"))
            decision = evaluate_guard(
                samples,
                current_degraded=current_degraded,
                thresholds=thresholds,
                current_reason=(guard_row or {}).get("degrade_reason"),
            )
        except GuardError as exc:
            # 阈值配置自相矛盾（例如恢复阈值高于告警阈值）时不能让每一拍都失败：
            # 保持当前总闸状态并高声告警，运维修正 agent_s1_runtime_guard 后自动恢复评估。
            logger.warning(
                "S1 降级总闸阈值不可用（保持当前状态）：仓库=%s 原因=%s", warehouse, exc
            )
            return (
                GuardDecision(
                    degraded=bool(guard_row and guard_row.get("degraded")),
                    reason=(guard_row or {}).get("degrade_reason"),
                    tripped=False,
                    recovered=False,
                    trip_run=0,
                    recover_run=0,
                    samples=(),
                ),
                (f"降级总闸阈值不可用（保持当前状态）：{exc}",),
            )

        warnings: list[str] = []
        if decision.tripped:
            logger.warning("S1 降级总闸拉响（只采不推）：仓库=%s 原因=%s", warehouse, decision.reason)
            warnings.append(f"降级总闸拉响：{decision.reason}")
            await self._store.save_runtime_guard(
                warehouse, degraded=True, reason=decision.reason, now=now
            )
        elif decision.recovered:
            logger.info(
                "S1 降级总闸解除：仓库=%s 连续 %d 分钟回落", warehouse, decision.recover_run
            )
            warnings.append(f"降级总闸解除：连续 {decision.recover_run} 分钟回落")
            await self._store.save_runtime_guard(
                warehouse, degraded=False, reason=None, now=now
            )
        elif current_degraded:
            # 仍在降级：把「已回落几分钟」写回原因，运维一眼看出还要等多久。
            await self._store.save_runtime_guard(
                warehouse, degraded=True, reason=decision.reason, now=now
            )
        return decision, tuple(warnings)

    def _notes(self, ops) -> dict[str, object]:
        """快照附注：数据来源与观测时刻都进快照，便于事后核对。"""
        notes: dict[str, object] = dict(ops.notes)
        notes["recent_event_count"] = ops.recent_event_count
        notes["today_event_count"] = ops.today_event_count
        notes["headcount_source"] = "config_baseline"
        notes["base_rate_source"] = "config_baseline"
        return notes

    async def _fetch_expiry(
        self, moment: datetime, switches: dict[str, str]
    ) -> tuple[tuple[axis4.ExpiryLot, ...], tuple[str, ...]]:
        """取轴四效期批次并补上底座 A 批次可信度（只读影子）。

        轴四取数失败**不拖垮主拍**：主拍三轴（轴一/二/三）已经有真实作业水位，
        效期影子只是附加观察面，取不到就明确记录跳过，不拿默认值凑。
        同理，可信度拉不到时本拍**不判低可信**——没有来源依据的低可信卡比没有卡更危险。
        """
        if self._expiry_source is None:
            return (), ()
        if str(switches.get(CAP_AXIS4, MODE_DISABLED)) == MODE_DISABLED:
            # 开关关着就不必为影子付两次网关调用。
            return (), ()
        try:
            snapshot = await self._expiry_source.fetch(now=moment)
        except ExpirySourceUnavailable as exc:
            logger.warning("S1 轴四效期数据源不可用（影子跳过）：仓库=%s 原因=%s", self._warehouse, exc.reason)
            return (), (f"轴四效期数据源不可用，影子评估跳过：{exc.reason}",)

        warnings: list[str] = []
        if snapshot.skipped_rows:
            warnings.append(f"轴四：{snapshot.skipped_rows} 行效期数据缺关键字段已跳过（不推结论）")
        lots: tuple[axis4.ExpiryLot, ...] = snapshot.lots
        if lots and self._trust_source is not None:
            lots, trust_warnings = await self._attach_trust(lots, moment)
            warnings.extend(trust_warnings)
        return lots, tuple(warnings)

    async def _attach_trust(
        self, lots: tuple[axis4.ExpiryLot, ...], moment: datetime
    ) -> tuple[tuple[axis4.ExpiryLot, ...], list[str]]:
        """拉底座 A 可信度并按批次补齐；失败只降级为「不判低可信」。"""
        cus_codes = sorted({lot.cus_code for lot in lots if lot.cus_code})
        try:
            trust = await self._trust_source.fetch(cus_codes=cus_codes, now=moment)  # type: ignore[union-attr]
        except LotTrustSourceUnavailable as exc:
            logger.warning(
                "S1 轴四可信度数据源不可用（本拍不判低可信）：仓库=%s 原因=%s", self._warehouse, exc.reason
            )
            return lots, [f"轴四可信度数据源不可用，本拍不判低可信：{exc.reason}"]

        enriched, matched, unknown = apply_lot_trust(lots, trust.levels)
        logger.info(
            "S1 轴四可信度已合并：仓库=%s 批次=%d 命中=%d 未命中=%d",
            self._warehouse,
            len(lots),
            matched,
            unknown,
        )
        warnings: list[str] = []
        if unknown:
            warnings.append(f"轴四：{unknown} 个批次无收货来源记录，不判低可信（不虚构来源）")
        if trust.rows_unusable:
            warnings.append(f"轴四：{trust.rows_unusable} 行可信度数据缺键或档位未知，已忽略")
        return enriched, warnings


class S1TickScheduler:
    """固定 5 分钟步长的节拍调度；同一槽位只跑一次。"""

    def __init__(
        self,
        runner: S1TickRunner,
        *,
        interval_seconds: float = 300.0,
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._runner = runner
        self._interval_seconds = float(interval_seconds)
        self._clock = clock or (lambda: datetime.now().astimezone())
        self._task: asyncio.Task[None] | None = None
        self._last_slot_id: int | None = None

    @property
    def last_slot_id(self) -> int | None:
        return self._last_slot_id

    def slot_id(self, now: datetime) -> int:
        return int(now.timestamp() // self._interval_seconds)

    def slot_start(self, now: datetime) -> datetime:
        """槽位起点：与 epoch 对齐，保证重启后同一槽位得到同一个 tick_at。"""
        epoch = int(now.timestamp())
        return datetime.fromtimestamp(
            epoch - (epoch % int(self._interval_seconds)), tz=now.tzinfo
        )

    def seconds_to_next_slot(self, now: datetime | None = None) -> float:
        """距离下一个槽位边界的秒数。

        常驻调度必须贴着墙钟的 5 分钟边界跑：固定 sleep 会把每拍的执行耗时累加成漂移，
        漂移过界时 slot_id 会跳号，中间某一拍被静默漏掉。贴边界跑才不会漏拍。
        """
        moment = now or self._clock()
        start = self.slot_start(moment)
        elapsed = (moment - start).total_seconds()
        return max(1.0, self._interval_seconds - elapsed)

    async def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._run(), name="s1-tick-scheduler")

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task
            self._task = None

    async def run_slot(self, now: datetime | None = None) -> TickRunOutcome | None:
        """处理当前槽位；同一槽位重复触发直接跳过。"""
        moment = now or self._clock()
        slot = self.slot_id(moment)
        if slot == self._last_slot_id:
            return None
        self._last_slot_id = slot
        return await self._runner.run_once(self.slot_start(moment))

    async def _run(self) -> None:
        while True:
            try:
                outcome = await self.run_slot()
                if outcome is not None:
                    logger.info(
                        "S1 tick 完成：槽位=%s 状态=%s 原因=%s 快照=%s 新卡=%d 重放=%d 拦截=%d",
                        outcome.tick_at.isoformat(),
                        outcome.status,
                        outcome.reason,
                        outcome.snapshot_saved,
                        outcome.cards_created,
                        outcome.cards_replayed,
                        outcome.blocked,
                    )
            except Exception as exc:  # noqa: BLE001 - 调度失败不能拖垮服务
                logger.warning("S1 tick 调度失败: %s", type(exc).__name__)
            # 贴下一个槽位边界再跑，避免执行耗时累加成漂移后漏拍。
            await asyncio.sleep(self.seconds_to_next_slot())
