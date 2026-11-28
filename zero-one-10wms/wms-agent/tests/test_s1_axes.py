"""S1 三条轴引擎的纯函数契约测试（F-021 第一半）。

覆盖 F-021 verification 里的 8 条判据：
1. 三条件缺一不升红灯；
2. 5 分钟黄灯 / 15 分钟红灯的分层；
3. 措辞铁律与三项前置排除证据；
4. 全段齐停归类 ALL_STAGE 并抄送 IT；
5. 轴二公式与净产能为 0 时不得产生 Infinity；
6. 调岗三锁各自能独立阻断；
7. 轴一公式、切线降序与容量装入；
8. 双阻尼超限只降级不截断。
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from decimal import Decimal

import pytest

from app.s1.axes import (
    COLD_START_RATE_DISCOUNT,
    DAMPING_GLOBAL_LIMIT,
    DAMPING_LOCAL_LIMIT,
    REASSIGN_BLOCKED_MAGNITUDE,
    REASSIGN_BLOCKED_OBSERVE,
    REASSIGN_BLOCKED_OSCILLATION,
    REASSIGN_BLOCKED_NO_CAPACITY,
    REASSIGN_OK,
    STALL_EVIDENCE_SCOPE,
    STALL_EVIDENCE_TIME_WINDOW,
    STALL_EVIDENCE_UPSTREAM,
    STALL_LEVEL_NONE,
    STALL_LEVEL_RED,
    STALL_LEVEL_YELLOW,
    STALL_SCOPE_ALL_STAGE,
    STALL_SCOPE_SINGLE,
    STALL_WORDING,
    AxisError,
    Crew,
    DelayCostParts,
    OrderContext,
    ReassignRecord,
    StallEvidence,
    StallSignals,
    apply_damping,
    cold_start_rate,
    cut_line,
    effective_capacity,
    evaluate_stall,
    locate_bottleneck,
    net_capacity,
    queue_wait_minutes,
    slack_minutes,
    stall_capacity_loss,
    suggest_reassignment,
    wip_forecast,
)

NOW = datetime(2026, 11, 28, 10, 0, tzinfo=timezone.utc)

EVIDENCE_OK = StallEvidence(time_window_checked=True, upstream_supply_normal=True)


def _signals(
    *,
    rate: float = 1.0,
    baseline: float = 10.0,
    slope: float = 2.0,
    peers: bool = True,
    stage: str = "PICK",
) -> StallSignals:
    return StallSignals(
        stage=stage,
        rate_per_minute=rate,
        baseline_rate_per_minute=baseline,
        backlog_slope_per_minute=slope,
        peer_output_normal=peers,
    )


# ---------------------------------------------------------------------------
# 轴三 · 软心跳
# ---------------------------------------------------------------------------


def test_yellow_before_red_before_threshold_keeps_none() -> None:
    """不足黄灯门槛（5 分钟）时不产生任何告警。"""
    verdict = evaluate_stall(_signals(), 4.9, EVIDENCE_OK)
    assert verdict.level == STALL_LEVEL_NONE
    assert verdict.needs_attention is False
    assert verdict.three_conditions_met is True


def test_yellow_at_five_minutes_red_at_fifteen_minutes() -> None:
    """满 5 分钟只亮黄灯，满 15 分钟且三条件成立才升红灯。"""
    yellow = evaluate_stall(_signals(), 5.0, EVIDENCE_OK)
    assert yellow.level == STALL_LEVEL_YELLOW
    assert yellow.is_red is False

    red = evaluate_stall(_signals(), 15.0, EVIDENCE_OK)
    assert red.level == STALL_LEVEL_RED
    assert red.is_red is True


@pytest.mark.parametrize(
    ("rate", "slope", "peers", "missing"),
    [
        (10.0, 2.0, True, "条件①产出速率未跌破基线"),
        (1.0, 0.0, True, "条件②积压斜率非正"),
        (1.0, 2.0, False, "条件③同区对照异常（转全段停摆）"),
    ],
)
def test_any_missing_condition_never_turns_red(
    rate: float, slope: float, peers: bool, missing: str
) -> None:
    """三条件缺一即不得升红灯——这是防「板子乱拍」的核心约束。"""
    verdict = evaluate_stall(_signals(rate=rate, slope=slope, peers=peers), 20.0, EVIDENCE_OK)
    assert verdict.three_conditions_met is False
    assert verdict.level != STALL_LEVEL_RED, missing


def test_missing_baseline_never_falls_back_to_absolute_zero_output() -> None:
    """基线缺失时无法判定相对断崖，必须降级为黄灯而不是判红。"""
    signals = _signals(rate=0.0, baseline=0.0)
    verdict = evaluate_stall(signals, 20.0, EVIDENCE_OK)
    assert signals.rate_ratio is None
    assert verdict.level == STALL_LEVEL_YELLOW
    assert any("无法判定相对断崖" in reason for reason in verdict.reasons)


def test_wording_and_three_exclusion_evidence_are_mandatory() -> None:
    """措辞铁律与三项前置排除证据必须随卡输出，且不得定性成打印机故障。"""
    verdict = evaluate_stall(_signals(), 15.0, EVIDENCE_OK)
    assert verdict.wording == STALL_WORDING == "节点作业异常停摆，请现场排查"
    assert "打印机" not in verdict.wording
    joined = "\n".join(verdict.checklist)
    for marker in (STALL_EVIDENCE_TIME_WINDOW, STALL_EVIDENCE_UPSTREAM, STALL_EVIDENCE_SCOPE):
        assert marker in joined, marker
    assert "已核对" in joined


def test_peer_stage_normal_means_single_point_stall() -> None:
    """同区对照正常 → 单点停摆，不抄送 IT。"""
    verdict = evaluate_stall(_signals(peers=True), 15.0, EVIDENCE_OK)
    assert verdict.scope == STALL_SCOPE_SINGLE
    assert verdict.it_notified is False


def test_all_stage_stop_is_escalated_to_it() -> None:
    """全区齐停 → ALL_STAGE 且必须抄送 IT（写死，不允许靠调用方记得）。"""
    verdict = evaluate_stall(_signals(peers=False), 15.0, EVIDENCE_OK)
    assert verdict.scope == STALL_SCOPE_ALL_STAGE
    assert verdict.it_notified is True
    assert any("IT" in item for item in verdict.checklist)


def test_stall_capacity_loss_scales_with_headcount() -> None:
    assert stall_capacity_loss(2.5) == pytest.approx(2.5)
    assert stall_capacity_loss(2.5, 3) == pytest.approx(7.5)
    with pytest.raises(AxisError):
        stall_capacity_loss(-1.0)


# ---------------------------------------------------------------------------
# 轴二 · 有效产能、前瞻瓶口与调岗三锁
# ---------------------------------------------------------------------------


def test_effective_capacity_uses_formula_with_eta() -> None:
    """R_eff = Σ_s N_{k,s} · η_s · r_base。"""
    crews = [
        Crew(stage="PICK", skill="SENIOR", headcount=2),
        Crew(stage="PICK", skill="JUNIOR", headcount=3),
    ]
    cold = effective_capacity(crews, base_rate_per_minute=2.0)
    assert cold["PICK"] == pytest.approx(10.0)

    hot = effective_capacity(
        crews, base_rate_per_minute=2.0, eta={"SENIOR": 1.5, "JUNIOR": 0.5}
    )
    assert hot["PICK"] == pytest.approx(2 * 1.5 * 2.0 + 3 * 0.5 * 2.0)


def test_net_capacity_is_clamped_at_zero() -> None:
    """净产能允许为 0，不允许为负（负产能会把下游前瞻算成倒流）。"""
    net = net_capacity({"PICK": 5.0}, delta_down={"PICK": 3.0}, delta_slow={"PICK": 4.0})
    assert net["PICK"] == 0.0
    with pytest.raises(AxisError):
        net_capacity({"PICK": 5.0}, delta_down={"PICK": -1.0})


def test_zero_net_capacity_yields_none_not_infinity() -> None:
    """净产能为 0 时排队时间返回 None，避免 JSON 序列化出 Infinity。"""
    waits = queue_wait_minutes({"PICK": 100.0}, {"PICK": 0.0})
    assert waits["PICK"] is None
    assert waits["PICK"] != float("inf")
    normal = queue_wait_minutes({"PICK": 100.0}, {"PICK": 4.0})
    assert normal["PICK"] == pytest.approx(25.0)


def test_wip_forecast_follows_stage_order_and_rejects_duplicates() -> None:
    forecast = wip_forecast(
        {"PICK": 10.0, "RECHECK": 20.0},
        {"PICK": 4.0, "RECHECK": 2.0},
        dt_minutes=20,
        stage_order=("PICK", "RECHECK"),
    )
    # 首道工序无上游：10 + (0 - 4) * 20 = -70（前瞻可负，代表排空）
    assert forecast["PICK"] == pytest.approx(-70.0)
    # 复核：20 + (4 - 2) * 20 = 60
    assert forecast["RECHECK"] == pytest.approx(60.0)
    with pytest.raises(AxisError):
        wip_forecast({"A": 1.0}, {"A": 1.0}, stage_order=("A", "A"))


def test_locate_bottleneck_picks_fastest_growing_stage() -> None:
    bottleneck = locate_bottleneck(
        {"PICK": 10.0, "RECHECK": 10.0},
        {"PICK": 9.0, "RECHECK": 1.0},
        dt_minutes=20,
        stage_order=("PICK", "RECHECK"),
    )
    assert bottleneck is not None
    assert bottleneck.stage == "RECHECK"
    assert "WIP̂" in bottleneck.trace()[0]


def test_locate_bottleneck_returns_none_when_nothing_grows() -> None:
    """所有工序都没有增长时必须返回 None，不得硬挑一个去调岗。"""
    assert locate_bottleneck({"PICK": 10.0}, {"PICK": 10.0}, stage_order=("PICK",)) is None


def _bottleneck_pick():
    bottleneck = locate_bottleneck(
        {"PICK": 10.0, "RECHECK": 10.0},
        {"PICK": 9.0, "RECHECK": 1.0},
        dt_minutes=20,
        stage_order=("PICK", "RECHECK"),
    )
    assert bottleneck is not None and bottleneck.stage == "RECHECK"
    return bottleneck


def test_reassignment_prefers_upstream_support() -> None:
    """TOC 方向：从上游抽人支援瓶口，绝不反向加派下游。"""
    bottleneck = _bottleneck_pick()
    result = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"PICK": 10, "RECHECK": 2},
        now=NOW,
        stage_order=("PICK", "RECHECK"),
    )
    assert result.status == REASSIGN_OK
    assert (result.from_stage, result.to_stage) == ("PICK", "RECHECK")
    assert result.headcount == 2  # floor(10 * 0.2)
    assert result.observe_until == NOW + timedelta(minutes=20)


def test_magnitude_lock_blocks_when_under_five_headcount() -> None:
    """幅度锁：在岗 4 人时 20% 折合 0 人，无法抽调。"""
    bottleneck = _bottleneck_pick()
    result = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"PICK": 4, "RECHECK": 2},
        now=NOW,
        stage_order=("PICK", "RECHECK"),
    )
    assert result.status == REASSIGN_BLOCKED_MAGNITUDE
    assert result.headcount == 0
    assert any("幅度锁" in reason for reason in result.reasons)


def test_observe_window_lock_blocks_reverse_pull_within_twenty_minutes() -> None:
    """观察窗锁：20 分钟内刚把上游人调过来，禁止反向回抽。"""
    bottleneck = _bottleneck_pick()
    history = (
        ReassignRecord(from_stage="PICK", to_stage="RECHECK", applied_at=NOW - timedelta(minutes=10)),
    )
    result = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"PICK": 10, "RECHECK": 2},
        history=history,
        now=NOW,
        stage_order=("PICK", "RECHECK"),
    )
    assert result.status == REASSIGN_BLOCKED_OBSERVE
    assert result.observe_until == NOW + timedelta(minutes=10)

    # P0 硬件停摆是观察窗锁的唯一豁免
    forced = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"PICK": 10, "RECHECK": 2},
        history=history,
        now=NOW,
        stage_order=("PICK", "RECHECK"),
        p0_hardware_stall=True,
    )
    assert forced.status == REASSIGN_OK


def test_oscillation_fuse_blocks_third_reversal_in_sixty_minutes() -> None:
    """震荡熔断：60 分钟内同一对工序 ≥2 次反向 → 熔断内部调岗。"""
    bottleneck = _bottleneck_pick()
    # 三条记录都必须在观察窗（20 分钟）之外，否则会先命中「观察窗锁」——
    # 三锁是有序校验的，这里要单独验证震荡熔断本身。
    history = (
        ReassignRecord(from_stage="PICK", to_stage="RECHECK", applied_at=NOW - timedelta(minutes=50)),
        ReassignRecord(from_stage="RECHECK", to_stage="PICK", applied_at=NOW - timedelta(minutes=40)),
        ReassignRecord(from_stage="PICK", to_stage="RECHECK", applied_at=NOW - timedelta(minutes=30)),
    )
    result = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"PICK": 10, "RECHECK": 2},
        history=history,
        now=NOW,
        stage_order=("PICK", "RECHECK"),
    )
    assert result.status == REASSIGN_BLOCKED_OSCILLATION
    assert any("震荡熔断" in reason for reason in result.reasons)


def test_no_neighbor_headcount_blocks_reassignment() -> None:
    """上下游都没有人时返回 NO_HEADCOUNT，而不是编一个来源工序。"""
    bottleneck = _bottleneck_pick()
    result = suggest_reassignment(
        bottleneck,
        {"PICK": 9.0, "RECHECK": 1.0},
        {"RECHECK": 2},
        now=NOW,
        stage_order=("PICK", "RECHECK"),
    )
    assert result.status == REASSIGN_BLOCKED_NO_CAPACITY


# ---------------------------------------------------------------------------
# 轴一 · 截单 Slack 与切线
# ---------------------------------------------------------------------------


def _order(order_id: str, *, slack_target: float, cost: str, bottleneck_minutes: float) -> OrderContext:
    """构造一笔「Slack 恰为 slack_target」的订单。"""
    deadline = NOW + timedelta(minutes=slack_target + bottleneck_minutes)
    return OrderContext(
        order_id=order_id,
        deadline=deadline,
        stage_minutes={"RECHECK": bottleneck_minutes},
        cost=DelayCostParts(platform_penalty=Decimal(cost)),
    )


def test_slack_formula_matches_definition() -> None:
    order = _order("O1", slack_target=30.0, cost="100", bottleneck_minutes=20.0)
    assert slack_minutes(order, NOW) == pytest.approx(30.0)


def test_cut_line_orders_by_rho_descending_and_fills_capacity() -> None:
    orders = [
        _order("LOW", slack_target=-5.0, cost="10", bottleneck_minutes=10.0),
        _order("HIGH", slack_target=-5.0, cost="900", bottleneck_minutes=10.0),
        _order("MID", slack_target=-5.0, cost="400", bottleneck_minutes=10.0),
    ]
    result = cut_line(orders, "RECHECK", capacity_minutes=25.0, now=NOW)
    assert [entry.order_id for entry in result.rescued] == ["HIGH", "MID"]
    assert [entry.order_id for entry in result.conceded] == ["LOW"]
    assert result.used_minutes == pytest.approx(20.0)
    assert result.has_concession is True
    assert any("ρ_i = L_i / t" in line for line in result.trace)


def test_cut_line_skips_orders_with_positive_slack() -> None:
    """Slack > 0 属常规履行态，不得被挤进抢救队列。"""
    orders = [_order("SAFE", slack_target=60.0, cost="100", bottleneck_minutes=10.0)]
    result = cut_line(orders, "RECHECK", capacity_minutes=100.0, now=NOW)
    assert result.rescued == ()
    assert result.conceded == ()
    assert result.has_concession is False


def test_cut_line_requires_positive_bottleneck_minutes() -> None:
    order = _order("ZERO", slack_target=-1.0, cost="100", bottleneck_minutes=0.0)
    with pytest.raises(AxisError):
        cut_line([order], "RECHECK", capacity_minutes=10.0, now=NOW)


def test_delay_cost_sums_only_the_four_documented_parts() -> None:
    parts = DelayCostParts(
        platform_penalty=Decimal("10.005"),
        ladder_marginal_penalty=Decimal("2"),
        ltv_loss=Decimal("3"),
        rework_cost=Decimal("4"),
    )
    assert parts.total() == Decimal("19.01")


def test_cold_start_rate_discounts_measured_rate() -> None:
    assert cold_start_rate(10.0) == pytest.approx(10.0 * COLD_START_RATE_DISCOUNT)
    with pytest.raises(AxisError):
        cold_start_rate(-1.0)


# ---------------------------------------------------------------------------
# 双阻尼
# ---------------------------------------------------------------------------


def test_damping_passes_within_limits() -> None:
    verdict = apply_damping(Decimal("0.05"), {"WAVE-A": Decimal("0.10")})
    assert verdict.exceeded is False
    assert verdict.degrade_to_r2 is False
    assert verdict.candidates_retained is True


def test_damping_degrades_instead_of_truncating() -> None:
    """超限不硬截断候选（防止真实突发加急单被锁死），只降级 R2。"""
    verdict = apply_damping(Decimal("0.30"), {"WAVE-A": Decimal("0.20")})
    assert verdict.exceeded is True
    assert verdict.degrade_to_r2 is True
    assert verdict.candidates_retained is True
    assert verdict.offenders == ("GLOBAL", "WAVE-A")
    assert verdict.global_ratio == DAMPING_GLOBAL_LIMIT + Decimal("0.20")
    assert any("超过上限" in reason for reason in verdict.reasons)


def test_damping_local_only_exceed_reports_group() -> None:
    verdict = apply_damping(Decimal("0.01"), {"SKU-G1": DAMPING_LOCAL_LIMIT + Decimal("0.01")})
    assert verdict.exceeded is True
    assert verdict.offenders == ("SKU-G1",)


def test_damping_rejects_negative_ratio() -> None:
    with pytest.raises(AxisError):
        apply_damping(Decimal("-0.01"), {})
