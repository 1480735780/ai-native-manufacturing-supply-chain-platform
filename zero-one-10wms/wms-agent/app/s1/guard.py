"""S1 降级总闸（设计文档 §4.1 的自动滞回，纯函数）。

设计口径（文档原文）：
- 任意连续 **2 分钟** 告警速率 > 30 条/min 或待处理队列 > 100 条 → `degraded=true`，只采不推；
- 必须连续 **10 分钟** 回落至 < 10 条/min **且** 队列 < 30 条，方可自动解除（阈值取自
  `agent_s1_runtime_guard` 行，仓库可在库里调，本模块只做判定）。

口径落到 WMS 的取数上：
- 「告警速率」= 每分钟新增 S1 卡片数（一张卡就是一次告警，重复告警不重复建卡，天然去抖）；
- 「待处理队列」= 非终态卡片数（`OBSERVING`/`PENDING_ACTION`/`ESCALATED`/`CLAIMED`/…）。

两个方向都要求「连续」，所以判定必须带滞回：只用当前分钟的数据会在阈值附近抖动，
把总闸拉成开关噪声；这也是本模块不接受「单点采样」的原因。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

TRIP_MINUTES = 2
RECOVER_HOLD_MINUTES = 10


class GuardError(ValueError):
    """降级总闸判定入参非法。"""


@dataclass(frozen=True)
class GuardThresholds:
    """阈值（默认值与 V018 建表默认值一致）。"""

    alert_rate_per_minute: int = 30
    queue_backlog: int = 100
    recover_rate_per_minute: int = 10
    recover_queue_backlog: int = 30
    trip_minutes: int = TRIP_MINUTES
    recover_hold_minutes: int = RECOVER_HOLD_MINUTES

    def __post_init__(self) -> None:
        if self.trip_minutes <= 0 or self.recover_hold_minutes <= 0:
            raise GuardError("连续分钟数必须为正整数")
        if self.recover_rate_per_minute > self.alert_rate_per_minute:
            raise GuardError("恢复阈值不能高于告警阈值：滞回方向反了")
        if self.recover_queue_backlog > self.queue_backlog:
            raise GuardError("恢复队列阈值不能高于告警队列阈值")

    @classmethod
    def from_guard_row(cls, row: dict | None) -> "GuardThresholds":
        """从 `agent_s1_runtime_guard` 行读阈值；缺行时用设计默认值。"""

        if not row:
            return cls()
        return cls(
            alert_rate_per_minute=int(row.get("alert_rate_threshold", 30)),
            queue_backlog=int(row.get("queue_backlog_threshold", 100)),
            recover_rate_per_minute=int(row.get("recover_rate_threshold", 10)),
            recover_queue_backlog=int(row.get("recover_backlog_threshold", 30)),
            recover_hold_minutes=int(row.get("recover_hold_minutes", RECOVER_HOLD_MINUTES)),
        )

    def as_dict(self) -> dict[str, int]:
        return {
            "alertRatePerMinute": self.alert_rate_per_minute,
            "queueBacklog": self.queue_backlog,
            "recoverRatePerMinute": self.recover_rate_per_minute,
            "recoverQueueBacklog": self.recover_queue_backlog,
            "tripMinutes": self.trip_minutes,
            "recoverHoldMinutes": self.recover_hold_minutes,
        }


@dataclass(frozen=True)
class MinuteSample:
    """一分钟的观测量。"""

    minute: datetime
    alerts: int
    backlog: int

    def __post_init__(self) -> None:
        if self.minute.tzinfo is None:
            raise GuardError("分钟样本必须带时区")
        if self.alerts < 0 or self.backlog < 0:
            raise GuardError("告警数与队列数不能为负")


@dataclass(frozen=True)
class GuardDecision:
    """判定结果：只描述「现在该不该降级」，并说明本次是否发生了切换。"""

    degraded: bool
    reason: str | None
    tripped: bool
    recovered: bool
    trip_run: int
    recover_run: int
    samples: int

    def as_dict(self) -> dict[str, object]:
        return {
            "degraded": self.degraded,
            "reason": self.reason,
            "tripped": self.tripped,
            "recovered": self.recovered,
            "tripRun": self.trip_run,
            "recoverRun": self.recover_run,
            "samples": self.samples,
        }


def _trailing_run(
    samples: list[MinuteSample],
    predicate,
    *,
    limit: int,
) -> int:
    """从最后一分钟往回数连续满足 predicate 的分钟数（分钟必须连续）。"""

    run = 0
    expected: datetime | None = None
    for sample in reversed(samples):
        if not predicate(sample):
            break
        if expected is not None and sample.minute != expected:
            break
        run += 1
        expected = sample.minute - timedelta(minutes=1)
        if run >= limit:
            break
    return run


def evaluate_guard(
    samples: list[MinuteSample] | tuple[MinuteSample, ...],
    *,
    current_degraded: bool,
    thresholds: GuardThresholds = GuardThresholds(),
    current_reason: str | None = None,
) -> GuardDecision:
    """按 §4.1 的滞回规则判定是否降级 / 是否解除。

    - 未降级时：需连续 ``trip_minutes`` 分钟越限才拉闸；
    - 已降级时：需连续 ``recover_hold_minutes`` 分钟双指标回落才解除；
    - 采样不足（例如刚启动只有 1 分钟数据）一律「保持现状」，不凭一小时数据下结论。
    """

    ordered = sorted(samples, key=lambda item: item.minute)
    if ordered:
        # 只保留与最后一分钟连续的尾巴：中间断档意味着观测缺失，断档前的数据不可用于「连续」判定。
        kept: list[MinuteSample] = [ordered[-1]]
        for sample in reversed(ordered[:-1]):
            if kept[-1].minute - sample.minute != timedelta(minutes=1):
                break
            kept.append(sample)
        ordered = list(reversed(kept))

    trip_run = _trailing_run(
        ordered,
        lambda s: s.alerts > thresholds.alert_rate_per_minute
        or s.backlog > thresholds.queue_backlog,
        limit=thresholds.trip_minutes,
    )
    recover_run = _trailing_run(
        ordered,
        lambda s: s.alerts < thresholds.recover_rate_per_minute
        and s.backlog < thresholds.recover_queue_backlog,
        limit=thresholds.recover_hold_minutes,
    )

    if not current_degraded:
        if trip_run >= thresholds.trip_minutes:
            last = ordered[-1]
            reason = (
                f"连续 {trip_run} 分钟越限：告警速率 {last.alerts}/min"
                f"（阈值 >{thresholds.alert_rate_per_minute}）或队列 {last.backlog}"
                f"（阈值 >{thresholds.queue_backlog}）"
            )
            return GuardDecision(
                degraded=True,
                reason=reason,
                tripped=True,
                recovered=False,
                trip_run=trip_run,
                recover_run=recover_run,
                samples=len(ordered),
            )
        return GuardDecision(
            degraded=False,
            reason=None,
            tripped=False,
            recovered=False,
            trip_run=trip_run,
            recover_run=recover_run,
            samples=len(ordered),
        )

    if recover_run >= thresholds.recover_hold_minutes:
        return GuardDecision(
            degraded=False,
            reason=None,
            tripped=False,
            recovered=True,
            trip_run=trip_run,
            recover_run=recover_run,
            samples=len(ordered),
        )
    # 原因里的「已连续 n/10 分钟回落」是进度提示，每拍重算：先把上一拍的尾巴剥掉，
    # 否则回写后再读出来会一层层叠加成「8/10；9/10；9/10…」。
    reason = (current_reason or "降级中").split("；已连续 ")[0]
    if recover_run:
        reason = f"{reason}；已连续 {recover_run}/{thresholds.recover_hold_minutes} 分钟回落"
    return GuardDecision(
        degraded=True,
        reason=reason,
        tripped=False,
        recovered=False,
        trip_run=trip_run,
        recover_run=recover_run,
        samples=len(ordered),
    )


def build_samples(
    *,
    now: datetime,
    minutes: int,
    alert_rows: dict[datetime, int],
    backlog: int,
    tz: timezone = timezone.utc,
) -> tuple[MinuteSample, ...]:
    """把「每分钟新增卡片数」补零成连续分钟序列，供 evaluate_guard 使用。

    `alert_rows` 的键必须是整分钟（数据库 `date_trunc('minute', created_at)`）。
    """

    if minutes <= 0:
        raise GuardError("采样分钟数必须为正整数")
    floor = now.astimezone(tz).replace(second=0, microsecond=0)
    samples: list[MinuteSample] = []
    for offset in range(minutes - 1, -1, -1):
        minute = floor - timedelta(minutes=offset)
        samples.append(
            MinuteSample(
                minute=minute,
                alerts=int(alert_rows.get(minute, 0)),
                backlog=int(backlog),
            )
        )
    return tuple(samples)
