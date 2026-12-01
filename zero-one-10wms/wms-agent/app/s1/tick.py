"""S1 5 分钟主拍：快照冻结与候选卡片编排（确定性，不落库、不调 LLM）。

一拍只做三件事：

1. ``freeze_snapshot``：把现场队列、在途任务、当班人数、策略版本与能力开关**深拷贝**冻结，
   后续任何计算都只读这份冻结副本——快照之后再改源对象不得影响本拍结论。
2. ``evaluate``：调用 :mod:`app.s1.axes` 的纯函数算出轴三/轴二/轴一结论，
   组装成候选卡片（含算式溯源、前置排除证据、冷启动标记与能力开关徽标）。
3. 返回 :class:`TickResult`：候选卡片 + 告警 + 降级标记。落库、推送、审批全部在拍外。

设计约束（来自 PRD v1.0 §5.1 与设计文档 v2.3-rc1 §6.4）：

- 快照必须同时冻结「实时现场队列」与「上一拍已下发但未完成的在途任务」，否则轴二会重复
  计算在途产能、轴一会重复抢救已在抢救队列里的单；
- 冷启动期（TBD-1）**关闭自动切线**，只输出 3 段 WIP 红黄灯 + 人工拍板；
- 双阻尼超限不截断候选，只把处置降级为 R2 人工确认。
"""

from __future__ import annotations

import copy
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Iterable, Mapping, Sequence

from app.s1 import axes
from app.s1 import axis4

#: 能力开关键（对应 agent_s1_capability_switches.capability_key）。
CAP_AXIS1 = "axis1_cutoff"
CAP_AXIS2 = "axis2_bottleneck"
CAP_AXIS3 = "axis3_soft_heartbeat"
#: 轴四（效期与允收治理）能力键；M1b 只允许 dry_run 影子，disabled 即一键回滚。
CAP_AXIS4 = "axis4_expiry"

MODE_DISABLED = "disabled"
MODE_DRY_RUN = "dry_run"
MODE_LIVE = "live"

#: 卡片类型（与设计文档 §6.4 的 9 类卡片对齐；本片只产出前四类）。
CARD_STALL_LEADER = "STALL_LEADER"
CARD_STALL_SUP = "STALL_SUP"
CARD_STALL_IT_ESCALATE = "STALL_IT_ESCALATE"
CARD_ECON_CUTOFF = "ECON_CUTOFF"
CARD_WIP_TRAFFIC_LIGHT = "WIP_TRAFFIC_LIGHT"
#: 轴四（M1b 影子）卡片类型。
CARD_TTL_NOTICE = axis4.CARD_TTL_NOTICE
CARD_LOW_TRUST_CHECK = axis4.CARD_LOW_TRUST_CHECK
CARD_CLEARANCE_PROPOSAL = axis4.CARD_CLEARANCE_PROPOSAL

#: 五角色 owner。
ROLE_LDR = "s1_ldr"
ROLE_SUP = "s1_sup"

BADGE_LIVE = "live"
BADGE_DRY_RUN = "dry_run"
BADGE_COLD_START = "cold_start"
BADGE_DEV_FIXTURE = "dev_fixture"

#: 冷启动界面固定标注（PRD TBD-1 要求原样展示）。
COLD_START_BANNER = "[冷启动·乐观估计，实际缺口通常更大]"

RISK_P0 = "P0"
RISK_P1 = "P1"

PRIORITY_R1 = "R1"
PRIORITY_R2 = "R2"
PRIORITY_R3 = "R3"


class TickError(RuntimeError):
    """快照或编排入参非法。"""


@dataclass(frozen=True)
class FrozenTask:
    """上一拍已下发但尚未完成的在途任务。"""

    task_id: str
    stage: str
    order_id: str | None = None
    remaining_minutes: float = 0.0
    quantity: float = 1.0

    def __post_init__(self) -> None:
        if self.remaining_minutes < 0:
            raise TickError(f"在途任务 {self.task_id} 剩余工时不能为负")
        if self.quantity < 0:
            raise TickError(f"在途任务 {self.task_id} 数量不能为负")


@dataclass(frozen=True)
class TickSnapshot:
    """一拍冻结快照。所有映射在构造时已深拷贝，外部再改不影响本拍。"""

    warehouse: str
    tick_at: datetime
    wip: Mapping[str, float]
    headcount_by_stage: Mapping[str, int]
    base_rate_per_minute: float
    policy_version: str
    capability: Mapping[str, str]
    in_flight: tuple[FrozenTask, ...] = ()
    orders_in_rescue: tuple[str, ...] = ()
    stage_order: tuple[str, ...] = ()
    notes: Mapping[str, Any] = field(default_factory=dict)

    def effective_wip(self) -> dict[str, float]:
        """现场队列 + 在途任务 = 本节拍真实待办量。

        在途任务已经释放、不可能被重新规划，所以它们必须以 WIP 形式计入，
        而不是从产能里扣一次再从队列里扣一次（那会双重低估）。
        """
        total: dict[str, float] = {stage: float(units) for stage, units in self.wip.items()}
        for task in self.in_flight:
            total[task.stage] = total.get(task.stage, 0.0) + task.quantity
        return total

    def mode_of(self, capability_key: str) -> str:
        return str(self.capability.get(capability_key, MODE_DISABLED))

    def badge(self) -> str:
        if self.mode_of(CAP_AXIS3) == MODE_LIVE:
            return BADGE_LIVE
        return BADGE_DRY_RUN


def freeze_snapshot(
    *,
    warehouse: str,
    tick_at: datetime,
    wip: Mapping[str, float],
    headcount_by_stage: Mapping[str, int],
    base_rate_per_minute: float,
    policy_version: str,
    capability: Mapping[str, str] | None = None,
    in_flight: Iterable[FrozenTask | Mapping[str, Any]] = (),
    orders_in_rescue: Iterable[str] = (),
    stage_order: Sequence[str] = (),
    notes: Mapping[str, Any] | None = None,
) -> TickSnapshot:
    """冻结一拍快照；入参全部深拷贝，冻结后与调用方解耦。"""
    if not warehouse:
        raise TickError("warehouse 不能为空")
    tasks: list[FrozenTask] = []
    for item in in_flight:
        if isinstance(item, FrozenTask):
            tasks.append(
                FrozenTask(
                    task_id=item.task_id,
                    stage=item.stage,
                    order_id=item.order_id,
                    remaining_minutes=float(item.remaining_minutes),
                    quantity=float(item.quantity),
                )
            )
        else:
            payload = copy.deepcopy(dict(item))
            tasks.append(
                FrozenTask(
                    task_id=str(payload["task_id"]),
                    stage=str(payload["stage"]),
                    order_id=payload.get("order_id"),
                    remaining_minutes=float(payload.get("remaining_minutes", 0.0)),
                    quantity=float(payload.get("quantity", 1.0)),
                )
            )
    return TickSnapshot(
        warehouse=warehouse,
        tick_at=tick_at,
        wip={str(stage): float(units) for stage, units in copy.deepcopy(dict(wip)).items()},
        headcount_by_stage={
            str(stage): int(count)
            for stage, count in copy.deepcopy(dict(headcount_by_stage)).items()
        },
        base_rate_per_minute=float(base_rate_per_minute),
        policy_version=policy_version,
        capability={
            str(key): str(value) for key, value in copy.deepcopy(dict(capability or {})).items()
        },
        in_flight=tuple(tasks),
        orders_in_rescue=tuple(str(order_id) for order_id in orders_in_rescue),
        stage_order=tuple(str(stage) for stage in stage_order),
        notes=copy.deepcopy(dict(notes or {})),
    )


@dataclass(frozen=True)
class CardCandidate:
    """候选卡片：本拍建议推给谁、按什么口径算出来的。"""

    card_type: str
    axis: str
    risk_level: str
    priority: str
    owner_role: str
    title: str
    summary: str
    formula_trace: tuple[str, ...]
    checklist: tuple[str, ...] = ()
    data_source_badge: str = BADGE_DRY_RUN
    executable: bool = False
    cold_start: bool = False
    r2_degraded: bool = False
    #: 决策模式；影子卡为 ``MANUAL_CONSERVATIVE``（只出人工保守建议，不可自动执行）。
    decision_mode: str = ""
    target_scope: Mapping[str, Any] = field(default_factory=dict)
    children: tuple[str, ...] = ()

    def trace_lines(self) -> str:
        return "\n".join(self.formula_trace)


@dataclass(frozen=True)
class TickResult:
    """一拍产出。"""

    snapshot: TickSnapshot
    cards: tuple[CardCandidate, ...]
    warnings: tuple[str, ...]
    damping: axes.DampingVerdict | None
    cold_start: bool
    badge: str

    def by_axis(self, axis: str) -> tuple[CardCandidate, ...]:
        return tuple(card for card in self.cards if card.axis == axis)

    def by_type(self, card_type: str) -> tuple[CardCandidate, ...]:
        return tuple(card for card in self.cards if card.card_type == card_type)


def evaluate(
    snapshot: TickSnapshot,
    *,
    stalls: Sequence[axes.StallSignals] = (),
    abnormal_minutes_by_stage: Mapping[str, float] | None = None,
    stall_evidence: axes.StallEvidence | None = None,
    orders: Sequence[axes.OrderContext] = (),
    reassign_history: Sequence[axes.ReassignRecord] = (),
    damping: axes.DampingVerdict | None = None,
    now: datetime | None = None,
    cold_start: bool = True,
    p0_hardware_stall: bool = False,
    eta: Mapping[str, float] | None = None,
    expiry_lots: Sequence[axis4.ExpiryLot] = (),
) -> TickResult:
    """按快照算出本拍的候选卡片。

    ``cold_start=True``（默认）走 TBD-1 降级：轴一不自动切线，只出 WIP 红黄灯供人工拍板。
    """
    when = now or snapshot.tick_at
    warnings: list[str] = []
    cards: list[CardCandidate] = []

    capability = snapshot.capability
    axis3_mode = snapshot.mode_of(CAP_AXIS3)
    axis2_mode = snapshot.mode_of(CAP_AXIS2)
    axis1_mode = snapshot.mode_of(CAP_AXIS1)

    # ---------------- 轴三：软心跳 ----------------
    stall_delta: dict[str, float] = {}
    if axis3_mode == MODE_DISABLED:
        warnings.append("轴三能力开关为 disabled：本拍不评估停摆")
    else:
        abnormal_map = abnormal_minutes_by_stage or {}
        for signals in stalls:
            verdict = axes.evaluate_stall(
                signals,
                abnormal_map.get(signals.stage, 0.0),
                stall_evidence or axes.StallEvidence(time_window_checked=False, upstream_supply_normal=False),
            )
            if verdict.level == axes.STALL_LEVEL_NONE:
                continue
            if verdict.it_notified:
                cards.append(
                    CardCandidate(
                        card_type=CARD_STALL_IT_ESCALATE,
                        axis="AXIS3",
                        risk_level=RISK_P0,
                        priority=PRIORITY_R1,
                        owner_role=ROLE_SUP,
                        title=f"{signals.stage} 全段作业停摆（已抄送 IT）",
                        summary=verdict.wording,
                        formula_trace=verdict.reasons,
                        checklist=verdict.checklist,
                        data_source_badge=_badge(axis3_mode),
                        executable=False,
                        cold_start=cold_start,
                        target_scope={
                            "stage": signals.stage,
                            "scope": verdict.scope,
                            "team_code": signals.team_code,
                            "person_id": signals.person_id,
                        },
                        children=("IT",),
                    )
                )
                continue
            if verdict.level != axes.STALL_LEVEL_RED:
                warnings.append(
                    f"{signals.stage} 停摆信号为黄灯（{verdict.abnormal_minutes:.0f} 分钟），仅入看板"
                )
                continue
            cards.append(
                CardCandidate(
                    card_type=CARD_STALL_LEADER,
                    axis="AXIS3",
                    risk_level=RISK_P0,
                    priority=PRIORITY_R1,
                    owner_role=ROLE_LDR,
                    title=f"{signals.stage} 节点作业异常停摆",
                    summary=verdict.wording,
                    formula_trace=verdict.reasons,
                    checklist=verdict.checklist,
                    data_source_badge=_badge(axis3_mode),
                    executable=axis3_mode == MODE_LIVE,
                    cold_start=cold_start,
                    target_scope={
                        "stage": signals.stage,
                        "scope": verdict.scope,
                        "team_code": signals.team_code,
                        "person_id": signals.person_id,
                    },
                )
            )
            stall_delta[signals.stage] = (
                stall_delta.get(signals.stage, 0.0)
                + axes.stall_capacity_loss(signals.baseline_rate_per_minute)
            )

    # ---------------- 轴二：前瞻瓶口与调岗 ----------------
    effective_wip = snapshot.effective_wip()
    order = list(snapshot.stage_order) or list(effective_wip.keys())
    crews = [
        axes.Crew(stage=stage, skill=axes.SKILL_SENIOR, headcount=count)
        for stage, count in snapshot.headcount_by_stage.items()
    ]
    effective = axes.effective_capacity(crews, snapshot.base_rate_per_minute, eta)
    net = axes.net_capacity(effective, delta_down=stall_delta)
    bottleneck = axes.locate_bottleneck(effective_wip, net, stage_order=order)

    if axis2_mode == MODE_DISABLED:
        warnings.append("轴二能力开关为 disabled：本拍不评估瓶口")
    elif bottleneck is None:
        warnings.append("轴二未发现 20 分钟内增长为正向的瓶口工序")
    else:
        heads = {stage: int(count) for stage, count in snapshot.headcount_by_stage.items()}
        reassignment = axes.suggest_reassignment(
            bottleneck,
            net,
            heads,
            history=reassign_history,
            now=when,
            stage_order=order,
            p0_hardware_stall=p0_hardware_stall,
        )
        trace = list(bottleneck.trace())
        trace.append(
            f"R_k^eff = Σ_s N_{{k,s}}·η_s·r_base = {effective.get(bottleneck.stage, 0.0):.3f} 件/分钟"
            f"（当班 {heads.get(bottleneck.stage, 0)} 人，基准 {snapshot.base_rate_per_minute:.3f} 件/分钟·人）"
        )
        trace.append(
            f"R_k^net = max(0, R_eff − ΔR_down − ΔR_slow) = {net.get(bottleneck.stage, 0.0):.3f} 件/分钟"
        )
        trace.extend(reassignment.reasons)
        cards.append(
            CardCandidate(
                card_type=CARD_STALL_SUP,
                axis="AXIS2",
                risk_level=RISK_P1,
                priority=PRIORITY_R2,
                owner_role=ROLE_SUP,
                title=f"{bottleneck.stage} 段 20 分钟后瓶口告急",
                summary=(
                    f"建议从 {reassignment.from_stage} 抽调 {reassignment.headcount} 人支援 "
                    f"{bottleneck.stage}"
                    if reassignment.accepted
                    else f"调岗被阻断（{reassignment.status}）：请主管评估外包增援或切波次"
                ),
                formula_trace=tuple(trace),
                data_source_badge=_badge(axis2_mode),
                executable=axis2_mode == MODE_LIVE and reassignment.accepted,
                cold_start=cold_start,
                target_scope={
                    "stage": bottleneck.stage,
                    "from_stage": reassignment.from_stage,
                    "headcount": reassignment.headcount,
                    "reassign_status": reassignment.status,
                    "observe_until": reassignment.observe_until.isoformat()
                    if reassignment.observe_until
                    else None,
                },
            )
        )

    # ---------------- 轴一：截单 Slack 与切线 ----------------
    rescue = set(snapshot.orders_in_rescue)
    pending_orders = [item for item in orders if item.order_id not in rescue]
    if rescue:
        warnings.append(f"轴一已剔除 {len(rescue)} 笔已在抢救队列的订单，避免重复抢救")

    if axis1_mode == MODE_DISABLED:
        warnings.append("轴一能力开关为 disabled：本拍不评估截单风险")
    else:
        slacks = {item.order_id: axes.slack_minutes(item, when) for item in pending_orders}
        at_risk = {order_id: value for order_id, value in slacks.items() if value <= 0}
        if cold_start:
            # TBD-1：关闭自动切线，只出 WIP 红黄灯 + 人工拍板。
            lights = _wip_lights(effective_wip, net)
            cards.append(
                CardCandidate(
                    card_type=CARD_WIP_TRAFFIC_LIGHT,
                    axis="AXIS1",
                    risk_level=RISK_P1,
                    priority=PRIORITY_R2,
                    owner_role=ROLE_SUP,
                    title="冷启动期 WIP 红黄灯（人工拍板切线）",
                    summary=f"{COLD_START_BANNER} 本拍 {len(at_risk)} 单 Slack≤0，自动切线已关闭",
                    formula_trace=tuple(
                        [COLD_START_BANNER]
                        + [
                            f"Slack_{order_id} = (T_截单 − t_当前) − E_rem = {value:+.1f} 分钟"
                            for order_id, value in at_risk.items()
                        ]
                        + list(lights)
                    ),
                    data_source_badge=BADGE_COLD_START,
                    executable=False,
                    cold_start=True,
                    target_scope={"at_risk_orders": sorted(at_risk)},
                )
            )
        elif at_risk:
            bottleneck_stage = bottleneck.stage if bottleneck else order[0]
            capacity = _bottleneck_capacity(snapshot, bottleneck_stage, net)
            cut = axes.cut_line(pending_orders, bottleneck_stage, capacity, now=when)
            if cut.has_concession:
                cards.append(
                    CardCandidate(
                        card_type=CARD_ECON_CUTOFF,
                        axis="AXIS1",
                        risk_level=RISK_P0,
                        priority=PRIORITY_R3,
                        owner_role=ROLE_SUP,
                        title=f"{bottleneck_stage} 段截单切线：{len(cut.conceded)} 单建议认赔善后",
                        summary=(
                            f"切线以上 {len(cut.rescued)} 单保发抢救，切线以下 {len(cut.conceded)} 单进入认赔队列"
                        ),
                        formula_trace=cut.trace,
                        data_source_badge=_badge(axis1_mode),
                        executable=False,
                        cold_start=False,
                        target_scope={
                            "bottleneck_stage": bottleneck_stage,
                            "rescued": [entry.order_id for entry in cut.rescued],
                            "conceded": [entry.order_id for entry in cut.conceded],
                        },
                    )
                )

    # ---------------- 轴四：效期与允收治理（M1b 只读影子） ----------------
    # 轴四只有影子一种形态：只算建议、只留痕，不硬锁库存、不自动切线、不对外发送。
    axis4_mode = snapshot.mode_of(CAP_AXIS4)
    if axis4_mode == MODE_DISABLED:
        # 一键回滚：停发新卡，但既有卡片、快照与证据一律保留（观察记录不删）。
        warnings.append("轴四能力开关为 disabled：影子评估停发（保留既有观察记录）")
    elif axis4_mode == MODE_LIVE:
        # M2/M3 未冻结前，轴四即使被配成 live 也不产出卡片：宁可不出，不误执行。
        warnings.append("轴四 live 未放行（M2/M3 冻结）：本拍不产出任何轴四卡片")
    else:
        findings, axis4_warnings = axis4.evaluate_axis4(expiry_lots, now=when)
        warnings.extend(axis4_warnings)
        for finding in findings:
            cards.append(
                CardCandidate(
                    card_type=finding.card_type,
                    axis="AXIS4",
                    risk_level=finding.risk_level,
                    priority=finding.priority,
                    owner_role=finding.owner_role,
                    title=finding.title,
                    summary=finding.summary,
                    formula_trace=finding.formula_trace,
                    checklist=finding.checklist,
                    data_source_badge=BADGE_DEV_FIXTURE,
                    executable=False,
                    cold_start=cold_start,
                    decision_mode=axis4.DECISION_MODE_SHADOW,
                    target_scope=finding.target_scope,
                )
            )

    # ---------------- 双阻尼与降级 ----------------
    if damping is not None and damping.exceeded:
        cards = [
            CardCandidate(**{**card.__dict__, "r2_degraded": True, "executable": False})
            for card in cards
        ]
        warnings.extend(damping.reasons)
    elif damping is not None:
        warnings.extend(damping.reasons)

    return TickResult(
        snapshot=snapshot,
        cards=tuple(cards),
        warnings=tuple(warnings),
        damping=damping,
        cold_start=cold_start,
        badge=BADGE_COLD_START if cold_start else snapshot.badge(),
    )


def _badge(mode: str) -> str:
    return BADGE_LIVE if mode == MODE_LIVE else BADGE_DRY_RUN


def _wip_lights(wip: Mapping[str, float], net: Mapping[str, float]) -> list[str]:
    """冷启动期的 3 段 WIP 红黄灯：按排队耗时给出粗粒度提示。"""
    waits = axes.queue_wait_minutes(wip, net)
    lines: list[str] = []
    for stage, backlog in wip.items():
        wait = waits.get(stage)
        if wait is None:
            lines.append(f"{stage}: WIP {backlog:.0f} 件，净产能为 0 → 红灯（等待时间为无穷）")
        elif wait >= 60:
            lines.append(f"{stage}: WIP {backlog:.0f} 件，排队 {wait:.0f} 分钟 → 红灯")
        elif wait >= 30:
            lines.append(f"{stage}: WIP {backlog:.0f} 件，排队 {wait:.0f} 分钟 → 黄灯")
        else:
            lines.append(f"{stage}: WIP {backlog:.0f} 件，排队 {wait:.0f} 分钟 → 绿灯")
    return lines


def _bottleneck_capacity(
    snapshot: TickSnapshot, stage: str, net: Mapping[str, float]
) -> float:
    """瓶颈剩余可用工时 C_rem(T)：净产能 × 前瞻窗口（分钟）。"""
    rate = float(net.get(stage, 0.0))
    window = float(snapshot.notes.get("forecast_minutes", axes.DEFAULT_FORECAST_MINUTES))
    return rate * window
