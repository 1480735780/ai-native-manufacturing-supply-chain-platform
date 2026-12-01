"""S1 三大运营轴纯函数：轴三软心跳、轴二前瞻瓶口、轴一截单切线，以及双阻尼。

本模块只做确定性计算，不读写数据库、不调用 LLM、不做任何 I/O。
所有入参出参都可序列化，便于写进决策卡的「算式溯源」与回放审计。

口径来源：PRD v1.0 §5.1~§5.4 与实施设计文档 v2.3-rc1 §6.4。
凡 PRD 未给出具体数值的地方，一律通过显式参数传入并在文档串里写明来源，
不在代码里藏魔法常量。
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP
from typing import Iterable, Mapping, Sequence

# ---------------------------------------------------------------------------
# 通用
# ---------------------------------------------------------------------------

#: 技能等级：熟 / 半熟 / 新工。TBD-1 的轻量排班技能表上线前只有人数没有等级。
SKILL_SENIOR = "SENIOR"
SKILL_SEMI = "SEMI"
SKILL_JUNIOR = "JUNIOR"
SKILL_LEVELS = (SKILL_SENIOR, SKILL_SEMI, SKILL_JUNIOR)

#: 主拍节拍（分钟）：PRD §5.1 固定 5 分钟主拍。
DEFAULT_TICK_MINUTES = 5

#: 轴二前瞻窗口（分钟）：PRD §5.3 明确 Δt = 20min。
DEFAULT_FORECAST_MINUTES = 20

#: 冷启动期 eta：PRD §5.3 注「冷启动期统一按 η_s = 1.0」。
COLD_START_ETA = 1.0

#: 冷启动产能折扣：PRD TBD-1「V_actual = 近 30min 实测产出速率 × 0.8」。
COLD_START_RATE_DISCOUNT = 0.8

MONEY = Decimal("0.01")
RATIO = Decimal("0.0001")


class AxisError(ValueError):
    """轴计算入参非法（负数、除零、未知工序等）。"""


def _require_non_negative(name: str, value: float) -> float:
    if value is None or not math.isfinite(value) or value < 0:
        raise AxisError(f"{name} 必须是非负有限数，收到：{value!r}")
    return float(value)


def _quantize(value: Decimal, quantum: Decimal = MONEY) -> Decimal:
    return value.quantize(quantum, rounding=ROUND_HALF_UP)


# ---------------------------------------------------------------------------
# 轴三 · 全仓作业停摆与设备心跳（软心跳三条件）
# ---------------------------------------------------------------------------

#: 措辞铁律：未接打印/WCS 硬件探针前严禁定性为设备故障。
STALL_WORDING = "节点作业异常停摆，请现场排查"

#: 满足异常迹象满 5 分钟只亮黄灯（仅入看板，不弹窗打扰）。
STALL_YELLOW_MINUTES = 5

#: 持续 15 分钟且三条件同时成立才升红灯。
STALL_RED_MINUTES = 15

#: 相对个人基线断崖阈值：跌至自身历史基线的 30% 以下。
STALL_BASE_RATIO = 0.30

#: 同区其他节点产出正常 = 单点停摆；全区齐停则归类全段停摆并抄送 IT。
STALL_SCOPE_SINGLE = "SINGLE"
STALL_SCOPE_ALL_STAGE = "ALL_STAGE"

STALL_LEVEL_NONE = "NONE"
STALL_LEVEL_YELLOW = "YELLOW"
STALL_LEVEL_RED = "RED"

#: 三项前置排除证据的固定标签（PRD §5.2「前置排除法」）。
STALL_EVIDENCE_TIME_WINDOW = "时段核验"
STALL_EVIDENCE_UPSTREAM = "上游供货核验"
STALL_EVIDENCE_SCOPE = "范围对照"


@dataclass(frozen=True)
class StallSignals:
    """单个作业人/节点的软心跳信号观测值。

    ``rate_per_minute`` 与 ``baseline_rate_per_minute`` 都是该主体**自身**的产出速率，
    严禁替换成「绝对 15 分钟产出 = 0」这类一刀切判据。
    """

    stage: str
    rate_per_minute: float
    baseline_rate_per_minute: float
    backlog_slope_per_minute: float
    peer_output_normal: bool
    team_code: str | None = None
    person_id: str | None = None

    @property
    def rate_ratio(self) -> float | None:
        """相对个人基线达成率；基线非正时无法判定，返回 ``None``。"""
        if self.baseline_rate_per_minute <= 0:
            return None
        return self.rate_per_minute / self.baseline_rate_per_minute


@dataclass(frozen=True)
class StallEvidence:
    """随卡附带的前置排除证据（PRD §5.2 三项）。"""

    time_window_checked: bool
    upstream_supply_normal: bool
    note: str = ""

    @property
    def scope(self) -> str:
        """范围对照结论由调用方通过信号给出，这里只回答「已核对」。"""
        return "checked"


@dataclass(frozen=True)
class StallVerdict:
    """软心跳判定结果。"""

    level: str
    scope: str
    three_conditions_met: bool
    it_notified: bool
    wording: str
    reasons: tuple[str, ...]
    checklist: tuple[str, ...]
    rate_ratio: float | None
    abnormal_minutes: float
    signals: StallSignals

    @property
    def is_red(self) -> bool:
        return self.level == STALL_LEVEL_RED

    @property
    def needs_attention(self) -> bool:
        return self.level != STALL_LEVEL_NONE


def evaluate_stall(
    signals: StallSignals,
    abnormal_minutes: float,
    evidence: StallEvidence,
    *,
    yellow_minutes: float = STALL_YELLOW_MINUTES,
    red_minutes: float = STALL_RED_MINUTES,
    base_ratio: float = STALL_BASE_RATIO,
) -> StallVerdict:
    """按三条件与双层黄红灯判定停摆等级。

    - 条件①：产出速率跌至该主体自身历史基线 ``base_ratio`` 以下；
    - 条件②：积压斜率为正；
    - 条件③：同区对照正常（否则归类全段停摆并抄送 IT）。

    满 ``yellow_minutes`` 只出黄灯；满 ``red_minutes`` **且三条件同时成立**才出红灯。
    """
    abnormal = _require_non_negative("abnormal_minutes", abnormal_minutes)
    ratio = signals.rate_ratio

    drop = ratio is not None and ratio < base_ratio
    backlog_rising = signals.backlog_slope_per_minute > 0
    peers_normal = bool(signals.peer_output_normal)
    three_conditions = drop and backlog_rising and peers_normal

    scope = STALL_SCOPE_SINGLE if peers_normal else STALL_SCOPE_ALL_STAGE
    # 全区/全段齐停：不是软心跳调岗问题，直接归类全段停摆并抄送 IT 排查接口/网络/共用服务。
    it_notified = not peers_normal

    reasons: list[str] = []
    if ratio is None:
        reasons.append("缺少个人历史基线，无法判定相对断崖（不得退化为绝对产出判据）")
    elif drop:
        reasons.append(
            f"产出速率 {signals.rate_per_minute:.3f}/min 仅为自身基线"
            f" {signals.baseline_rate_per_minute:.3f}/min 的 {ratio:.1%}（阈值 {base_ratio:.0%}）"
        )
    else:
        reasons.append(f"产出速率达成率 {ratio:.1%}，未跌破 {base_ratio:.0%} 断崖线")
    reasons.append(
        f"积压斜率 {signals.backlog_slope_per_minute:+.3f}/min，"
        + ("持续积压" if backlog_rising else "积压未增长")
    )
    reasons.append("同区其他节点产出正常（单点停摆）" if peers_normal else "同区/全段齐停，归类全段停摆")

    if abnormal < yellow_minutes:
        level = STALL_LEVEL_NONE
    elif abnormal < red_minutes or not three_conditions:
        level = STALL_LEVEL_YELLOW
    else:
        level = STALL_LEVEL_RED

    checklist = (
        f"{STALL_EVIDENCE_TIME_WINDOW}：{'已核对' if evidence.time_window_checked else '未核对'}"
        "（饭点/交接班静默窗需排除）",
        f"{STALL_EVIDENCE_UPSTREAM}：{'正常' if evidence.upstream_supply_normal else '异常'}"
        "（上游断供会伪装成下游停摆）",
        f"{STALL_EVIDENCE_SCOPE}：{scope}"
        + ("（全区齐停 → 全段停摆，抄送 IT）" if not peers_normal else "（单点停摆）"),
    )

    return StallVerdict(
        level=level,
        scope=scope,
        three_conditions_met=three_conditions,
        it_notified=it_notified,
        wording=STALL_WORDING,
        reasons=tuple(reasons),
        checklist=checklist,
        rate_ratio=ratio,
        abnormal_minutes=abnormal,
        signals=signals,
    )


def stall_capacity_loss(baseline_rate_per_minute: float, headcount: int = 1) -> float:
    """把确认停摆的工位/作业人换算成不可用产能扣减量 ΔR_down（单位：件/分钟）。"""
    rate = _require_non_negative("baseline_rate_per_minute", baseline_rate_per_minute)
    if headcount < 0:
        raise AxisError(f"headcount 不能为负，收到：{headcount!r}")
    return rate * headcount


# ---------------------------------------------------------------------------
# 轴二 · 有效产能、20 分钟前瞻瓶口与调岗三锁
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Crew:
    """某工序某技能等级的在岗人数。"""

    stage: str
    skill: str
    headcount: int

    def __post_init__(self) -> None:
        if self.headcount < 0:
            raise AxisError(f"Crew.headcount 不能为负：{self!r}")
        if self.skill not in SKILL_LEVELS:
            raise AxisError(f"未知技能等级 {self.skill!r}，允许：{SKILL_LEVELS}")


def effective_capacity(
    crews: Iterable[Crew],
    base_rate_per_minute: float,
    eta: Mapping[str, float] | None = None,
) -> dict[str, float]:
    """R_k^eff = Σ_s N_{k,s} · η_s · r_{k,base}（件/分钟）。

    ``eta`` 缺省即冷启动：所有技能等级按 1.0，与 PRD §5.3 注一致。
    技能等级缺省值不是 0：漏配 eta 时按冷启动处理，而不是把该等级人数算成零产能。
    """
    base = _require_non_negative("base_rate_per_minute", base_rate_per_minute)
    result: dict[str, float] = {}
    for crew in crews:
        weight = COLD_START_ETA if eta is None else float(eta.get(crew.skill, COLD_START_ETA))
        if weight < 0 or not math.isfinite(weight):
            raise AxisError(f"eta[{crew.skill}] 必须是非负有限数，收到：{weight!r}")
        result[crew.stage] = result.get(crew.stage, 0.0) + crew.headcount * weight * base
    return result


def net_capacity(
    effective: Mapping[str, float],
    delta_down: Mapping[str, float] | None = None,
    delta_slow: Mapping[str, float] | None = None,
) -> dict[str, float]:
    """R_k^net = max(0, R_k^eff − ΔR_down − ΔR_slow)。

    净产能允许为 0（该工序彻底停摆），但不允许为负——负产能没有物理含义，
    还会把下游 WIP 前瞻算成「倒流」。
    """
    down = delta_down or {}
    slow = delta_slow or {}
    result: dict[str, float] = {}
    for stage, value in effective.items():
        eff = _require_non_negative(f"R_eff[{stage}]", value)
        d = _require_non_negative(f"ΔR_down[{stage}]", float(down.get(stage, 0.0)))
        s = _require_non_negative(f"ΔR_slow[{stage}]", float(slow.get(stage, 0.0)))
        result[stage] = max(0.0, eff - d - s)
    return result


def queue_wait_minutes(
    wip: Mapping[str, float], net: Mapping[str, float]
) -> dict[str, float | None]:
    """各段排队耗时 W_{i,k} = WIP_k / R_k^net（分钟）。

    净产能为 0 时排队时间在数学上是无穷大；这里返回 ``None`` 而不是 ``inf``，
    避免下游 JSON 序列化出 ``Infinity`` 这类非法值把整拍快照打挂。
    """
    result: dict[str, float | None] = {}
    for stage, units in wip.items():
        backlog = _require_non_negative(f"WIP[{stage}]", float(units))
        rate = float(net.get(stage, 0.0))
        if rate <= 0:
            result[stage] = None
        else:
            result[stage] = backlog / rate
    return result


def wip_forecast(
    wip: Mapping[str, float],
    net: Mapping[str, float],
    dt_minutes: float = DEFAULT_FORECAST_MINUTES,
    stage_order: Sequence[str] | None = None,
) -> dict[str, float]:
    """WIP̂_k(t+Δt) = WIP_k(t) + (R_{k−1}^net − R_k^net) · Δt。

    ``stage_order`` 给出工序前后关系；缺省按 ``wip`` 的插入顺序当作流水顺序
    （Python 3.7+ 的 dict 保序），首道工序没有上游，其 R_{k−1} 视为 0。
    """
    dt = _require_non_negative("dt_minutes", dt_minutes)
    order = list(stage_order) if stage_order else list(wip.keys())
    if len(set(order)) != len(order):
        raise AxisError(f"stage_order 存在重复工序：{order!r}")
    result: dict[str, float] = {}
    previous_rate = 0.0
    for stage in order:
        current = float(net.get(stage, 0.0))
        backlog = _require_non_negative(f"WIP[{stage}]", float(wip.get(stage, 0.0)))
        result[stage] = backlog + (previous_rate - current) * dt
        previous_rate = current
    return result


@dataclass(frozen=True)
class Bottleneck:
    """主瓶颈工序 k* 及其前瞻压力。"""

    stage: str
    index: int
    wip: float
    forecast_wip: float
    growth_per_minute: float
    queue_wait_minutes: float | None
    risk_ratio: float

    def trace(self) -> tuple[str, ...]:
        return (
            f"WIP̂_{self.stage}(t+Δt) = WIP_k(t) + (R_{{k-1}}^net − R_k^net) · Δt"
            f" = {self.forecast_wip:.1f} 件（当前 {self.wip:.1f} 件）",
            f"瓶颈增长速率 = {self.growth_per_minute:+.3f} 件/分钟；"
            f"排队耗时 W = WIP / R_net = "
            + (f"{self.queue_wait_minutes:.1f} 分钟" if self.queue_wait_minutes is not None else "无穷大（净产能为 0）"),
        )


def locate_bottleneck(
    wip: Mapping[str, float],
    net: Mapping[str, float],
    dt_minutes: float = DEFAULT_FORECAST_MINUTES,
    stage_order: Sequence[str] | None = None,
) -> Bottleneck | None:
    """定位 20 分钟后最可能溢出的主瓶颈 k*。

    判据：未来 WIP 相对当前 WIP 的增长量最大者；若所有工序都没有增长（或无工序），
    则没有瓶颈需要处置，返回 ``None``，而不是硬挑一个「压力最大」的去调岗。
    """
    order = list(stage_order) if stage_order else list(wip.keys())
    forecast = wip_forecast(wip, net, dt_minutes, order)
    waits = queue_wait_minutes(wip, net)

    best: Bottleneck | None = None
    for index, stage in enumerate(order):
        current = float(wip.get(stage, 0.0))
        future = forecast[stage]
        growth = (future - current) / dt_minutes if dt_minutes else 0.0
        risk = future / current if current > 0 else (future if future > 0 else 0.0)
        if best is None or (future - current) > (best.forecast_wip - best.wip):
            best = Bottleneck(
                stage=stage,
                index=index,
                wip=current,
                forecast_wip=future,
                growth_per_minute=growth,
                queue_wait_minutes=waits.get(stage),
                risk_ratio=risk,
            )
    if best is None or best.forecast_wip - best.wip <= 0:
        return None
    return best


#: 调岗幅度锁：单次从某工序抽调人数 ≤ 该工序在岗人数的 20%。
REASSIGN_MAX_HEADCOUNT_RATIO = 0.20

#: 观察窗锁：调岗生效后 20 分钟内禁止反向回抽（P0 硬件停摆除外）。
REASSIGN_OBSERVE_WINDOW = timedelta(minutes=20)

#: 震荡熔断：60 分钟内同一对工序出现 ≥2 次反向趋势即熔断内部调岗。
REASSIGN_OSCILLATION_WINDOW = timedelta(minutes=60)
REASSIGN_OSCILLATION_LIMIT = 2

REASSIGN_OK = "OK"
REASSIGN_BLOCKED_MAGNITUDE = "MAGNITUDE_LOCK"
REASSIGN_BLOCKED_OBSERVE = "OBSERVE_WINDOW_LOCK"
REASSIGN_BLOCKED_OSCILLATION = "OSCILLATION_FUSE"
REASSIGN_BLOCKED_NO_CAPACITY = "NO_HEADCOUNT"


@dataclass(frozen=True)
class ReassignRecord:
    """历史调岗记录：``from_stage`` 抽调支援 ``to_stage``。"""

    from_stage: str
    to_stage: str
    applied_at: datetime


@dataclass(frozen=True)
class Reassignment:
    """调岗建议或阻断结论。"""

    status: str
    from_stage: str | None
    to_stage: str | None
    headcount: int
    observe_until: datetime | None
    reasons: tuple[str, ...]
    bottleneck: Bottleneck | None = None

    @property
    def accepted(self) -> bool:
        return self.status == REASSIGN_OK


def _stage_neighbors(
    stage: str, order: Sequence[str]
) -> tuple[str | None, str | None]:
    """返回（上游, 下游）；首/末工序对应位置为 ``None``。"""
    try:
        index = order.index(stage)
    except ValueError:
        return None, None
    previous = order[index - 1] if index > 0 else None
    following = order[index + 1] if index + 1 < len(order) else None
    return previous, following


def suggest_reassignment(
    bottleneck: Bottleneck,
    net: Mapping[str, float],
    headcount_by_stage: Mapping[str, int],
    history: Sequence[ReassignRecord] = (),
    now: datetime | None = None,
    *,
    stage_order: Sequence[str] | None = None,
    p0_hardware_stall: bool = False,
    max_headcount_ratio: float = REASSIGN_MAX_HEADCOUNT_RATIO,
    observe_window: timedelta = REASSIGN_OBSERVE_WINDOW,
    oscillation_window: timedelta = REASSIGN_OSCILLATION_WINDOW,
    oscillation_limit: int = REASSIGN_OSCILLATION_LIMIT,
) -> Reassignment:
    """按 TOC 方向给出调岗建议，并依次校验三锁。

    方向铁律：**上游支援瓶口**——复核瓶口时绝不加派拣货，而是从拣货抽人支援复核。
    首道工序没有上游时退回用下游抽调（并在理由里标明这是退化用法）。

    三锁校验顺序：幅度锁 → 观察窗锁 → 震荡熔断。任一不通过即返回阻断结论，
    阻断结论同样要进决策卡（让主管看到「为什么不建议调岗」）。
    """
    when = now or datetime.now()
    order = list(stage_order) if stage_order else list(headcount_by_stage.keys())
    reasons: list[str] = []

    upstream, downstream = _stage_neighbors(bottleneck.stage, order)
    if upstream is not None and headcount_by_stage.get(upstream, 0) > 0:
        source = upstream
        reasons.append(f"瓶口在 {bottleneck.stage}，按 TOC 从上游 {upstream} 抽调支援（绝不反向加派下游）")
    elif downstream is not None and headcount_by_stage.get(downstream, 0) > 0:
        source = downstream
        reasons.append(
            f"瓶口 {bottleneck.stage} 无上游可抽或上游无人，退化从下游 {downstream} 抽调（需人工确认）"
        )
    else:
        return Reassignment(
            status=REASSIGN_BLOCKED_NO_CAPACITY,
            from_stage=None,
            to_stage=None,
            headcount=0,
            observe_until=None,
            reasons=(f"瓶口 {bottleneck.stage} 上下游均无可抽调人员",),
            bottleneck=bottleneck,
        )

    on_duty = int(headcount_by_stage.get(source, 0))
    allowed = math.floor(on_duty * max_headcount_ratio)
    if allowed < 1:
        return Reassignment(
            status=REASSIGN_BLOCKED_MAGNITUDE,
            from_stage=source,
            to_stage=bottleneck.stage,
            headcount=0,
            observe_until=None,
            reasons=(
                f"幅度锁：{source} 在岗 {on_duty} 人，单次抽调上限 20% 折合 {allowed} 人，无法抽调",
            ),
            bottleneck=bottleneck,
        )

    # 观察窗锁：窗口内已从瓶口反向抽走过人 → 禁止回抽（否则就是摇桌子）。
    for record in history:
        if record.to_stage != bottleneck.stage or record.from_stage != source:
            continue
        if when - record.applied_at < observe_window and not p0_hardware_stall:
            return Reassignment(
                status=REASSIGN_BLOCKED_OBSERVE,
                from_stage=source,
                to_stage=bottleneck.stage,
                headcount=0,
                observe_until=record.applied_at + observe_window,
                reasons=tuple(
                    reasons
                    + [
                        f"观察窗锁：{record.applied_at.isoformat()} 刚把 {source} 的人调往"
                        f" {bottleneck.stage}，{int(observe_window.total_seconds() // 60)} 分钟内禁止反向回抽"
                        "（P0 硬件停摆除外）"
                    ]
                ),
                bottleneck=bottleneck,
            )

    # 震荡熔断：60 分钟内同一对工序 ≥2 次反向趋势 → 熔断内部调岗，改评估外包或切波次。
    pair = {source, bottleneck.stage}
    recent = [
        record
        for record in history
        if when - record.applied_at < oscillation_window
        and {record.from_stage, record.to_stage} == pair
    ]
    reversals = 0
    for previous, current in zip(recent, recent[1:]):
        if (previous.from_stage, previous.to_stage) == (current.to_stage, current.from_stage):
            reversals += 1
    if reversals >= oscillation_limit:
        return Reassignment(
            status=REASSIGN_BLOCKED_OSCILLATION,
            from_stage=source,
            to_stage=bottleneck.stage,
            headcount=0,
            observe_until=None,
            reasons=tuple(
                reasons
                + [
                    f"震荡熔断：{int(oscillation_window.total_seconds() // 60)} 分钟内"
                    f" {source}↔{bottleneck.stage} 已出现 {reversals} 次反向调岗，"
                    "内部调岗失效，改评估外包增援或切波次"
                ]
            ),
            bottleneck=bottleneck,
        )

    suggested = max(1, min(allowed, math.ceil(on_duty * max_headcount_ratio)))
    reasons.append(
        f"幅度锁校验通过：{source} 在岗 {on_duty} 人，抽调 {suggested} 人 ≤ 上限 {allowed} 人"
    )
    reasons.append(
        f"观察窗：调岗生效后 {int(observe_window.total_seconds() // 60)} 分钟内禁止反向回抽"
    )
    return Reassignment(
        status=REASSIGN_OK,
        from_stage=source,
        to_stage=bottleneck.stage,
        headcount=suggested,
        observe_until=when + observe_window,
        reasons=tuple(reasons),
        bottleneck=bottleneck,
    )


# ---------------------------------------------------------------------------
# 轴一 · 截单 Slack、延误损失与切线
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class DelayCostParts:
    """L_i 的四项加总（单位：元）。

    商品货值归货主所有，按 PRD §5.4 说明**不作为**延误收益主项，故不在入参里。
    """

    platform_penalty: Decimal = Decimal("0")
    ladder_marginal_penalty: Decimal = Decimal("0")
    ltv_loss: Decimal = Decimal("0")
    rework_cost: Decimal = Decimal("0")

    def total(self) -> Decimal:
        return _quantize(
            Decimal(self.platform_penalty)
            + Decimal(self.ladder_marginal_penalty)
            + Decimal(self.ltv_loss)
            + Decimal(self.rework_cost)
        )


@dataclass(frozen=True)
class OrderContext:
    """单笔订单的剩余耗时与损失上下文。

    ``stage_minutes`` 的键是工序，值是 ``W_{i,k} + P_{i,k}``（排队耗时 + 加工耗时，分钟）。
    """

    order_id: str
    deadline: datetime
    stage_minutes: Mapping[str, float]
    cost: DelayCostParts = field(default_factory=DelayCostParts)

    def remaining_minutes(self) -> float:
        total = 0.0
        for stage, minutes in self.stage_minutes.items():
            total += _require_non_negative(f"W+P[{self.order_id}/{stage}]", float(minutes))
        return total

    def bottleneck_minutes(self, stage: str) -> float:
        value = self.stage_minutes.get(stage)
        if value is None:
            raise AxisError(f"订单 {self.order_id} 缺少瓶颈工序 {stage} 的耗时")
        return _require_non_negative(f"W+P[{self.order_id}/{stage}]", float(value))


def remaining_time_minutes(order: OrderContext) -> float:
    """E_rem(i) = Σ_k (W_{i,k} + P_{i,k})。"""
    return order.remaining_minutes()


def slack_minutes(order: OrderContext, now: datetime) -> float:
    """Slack_i = (T_截单 − t_当前) − E_rem(i)；单位分钟，可为负。"""
    left = (order.deadline - now).total_seconds() / 60.0
    return left - order.remaining_minutes()


@dataclass(frozen=True)
class CutEntry:
    """切入/切出死亡线的订单条目。"""

    order_id: str
    rho: Decimal
    loss: Decimal
    bottleneck_minutes: float
    slack_minutes: float


@dataclass(frozen=True)
class CutResult:
    """切线结果：以上保发抢救，以下认赔善后。"""

    rescued: tuple[CutEntry, ...]
    conceded: tuple[CutEntry, ...]
    capacity_minutes: float
    used_minutes: float
    cut_rho: Decimal | None
    bottleneck_stage: str
    trace: tuple[str, ...]

    @property
    def has_concession(self) -> bool:
        return bool(self.conceded)


def cut_line(
    orders: Iterable[OrderContext],
    bottleneck_stage: str,
    capacity_minutes: float,
    now: datetime | None = None,
    *,
    slack_threshold: float = 0.0,
) -> CutResult:
    """ρ_i = L_i / t_{i,k*} 降序装入瓶颈剩余容量 C_rem(T)，划出生死切割线。

    只有 ``Slack <= slack_threshold`` 的订单才进切线（Slack > 0 是常规履行态，
    不应为了「多救几单」把本来能按时发的单挤进抢救队列）。
    """
    when = now or datetime.now()
    capacity = _require_non_negative("capacity_minutes", capacity_minutes)
    entries: list[CutEntry] = []

    for order in orders:
        slack = slack_minutes(order, when)
        if slack > slack_threshold:
            continue
        bottleneck = order.bottleneck_minutes(bottleneck_stage)
        if bottleneck <= 0:
            raise AxisError(f"订单 {order.order_id} 的瓶颈工时必须为正，收到：{bottleneck!r}")
        loss = order.cost.total()
        rho = _quantize(loss / Decimal(repr(bottleneck)), RATIO)
        entries.append(
            CutEntry(
                order_id=order.order_id,
                rho=rho,
                loss=loss,
                bottleneck_minutes=bottleneck,
                slack_minutes=slack,
            )
        )

    entries.sort(key=lambda item: (-item.rho, item.order_id))

    rescued: list[CutEntry] = []
    conceded: list[CutEntry] = []
    used = 0.0
    cut_rho: Decimal | None = None
    for entry in entries:
        if used + entry.bottleneck_minutes <= capacity:
            rescued.append(entry)
            used += entry.bottleneck_minutes
        else:
            if cut_rho is None:
                cut_rho = entry.rho
            conceded.append(entry)

    trace = (
        f"瓶颈工序 k* = {bottleneck_stage}，剩余可用工时 C_rem(T) = {capacity:.1f} 分钟",
        f"ρ_i = L_i / t_{{i,k*}} 降序："
        + ("、".join(f"{e.order_id}={e.rho}" for e in entries) if entries else "本拍无 Slack≤0 订单"),
        f"切线以上 {len(rescued)} 单占用 {used:.1f}/{capacity:.1f} 分钟；"
        f"切线以下 {len(conceded)} 单进入认赔善后队列"
        + (f"（切割线 ρ = {cut_rho}）" if cut_rho is not None else ""),
    )

    return CutResult(
        rescued=tuple(rescued),
        conceded=tuple(conceded),
        capacity_minutes=capacity,
        used_minutes=used,
        cut_rho=cut_rho,
        bottleneck_stage=bottleneck_stage,
        trace=trace,
    )


def cold_start_rate(measured_rate_per_minute: float) -> float:
    """TBD-1 冷启动产能：V_actual = 近 30min 实测产出速率 × 0.8。"""
    measured = _require_non_negative("measured_rate_per_minute", measured_rate_per_minute)
    return measured * COLD_START_RATE_DISCOUNT


# ---------------------------------------------------------------------------
# 双阻尼
# ---------------------------------------------------------------------------

#: 全局单周期改判占比上限 10%，局部（SKU 组 / 波次组）15%。
DAMPING_GLOBAL_LIMIT = Decimal("0.10")
DAMPING_LOCAL_LIMIT = Decimal("0.15")


@dataclass(frozen=True)
class DampingVerdict:
    """双阻尼校验结论：超限不硬截断，只降级 R2 人工确认。"""

    exceeded: bool
    global_ratio: Decimal
    local_ratios: Mapping[str, Decimal]
    offenders: tuple[str, ...]
    degrade_to_r2: bool
    candidates_retained: bool
    reasons: tuple[str, ...]


def apply_damping(
    global_ratio: Decimal | float,
    local_ratios: Mapping[str, Decimal | float],
    *,
    global_limit: Decimal = DAMPING_GLOBAL_LIMIT,
    local_limit: Decimal = DAMPING_LOCAL_LIMIT,
) -> DampingVerdict:
    """校验全局 ≤10% 与任一局部 ≤15%。

    超限时**不截断候选**（防止真实突发加急单被锁死），只把处置降级为 R2 人工确认。
    """
    global_value = Decimal(str(global_ratio))
    if global_value < 0:
        raise AxisError(f"全局改判占比不能为负，收到：{global_ratio!r}")

    offenders: list[str] = []
    reasons: list[str] = []
    if global_value > global_limit:
        offenders.append("GLOBAL")
        reasons.append(
            f"全局单周期改判占比 {global_value:.2%} 超过上限 {global_limit:.0%}"
        )

    normalized: dict[str, Decimal] = {}
    for group, ratio in local_ratios.items():
        value = Decimal(str(ratio))
        if value < 0:
            raise AxisError(f"局部改判占比不能为负：{group}={ratio!r}")
        normalized[group] = value
        if value > local_limit:
            offenders.append(group)
            reasons.append(
                f"局部[{group}] 单周期改判占比 {value:.2%} 超过上限 {local_limit:.0%}"
            )

    if not offenders:
        reasons.append(
            f"双阻尼通过：全局 {global_value:.2%} ≤ {global_limit:.0%}，"
            f"局部最大 {max(normalized.values(), default=Decimal('0')):.2%} ≤ {local_limit:.0%}"
        )

    return DampingVerdict(
        exceeded=bool(offenders),
        global_ratio=global_value,
        local_ratios=normalized,
        offenders=tuple(offenders),
        degrade_to_r2=bool(offenders),
        candidates_retained=True,
        reasons=tuple(reasons),
    )
