"""S1 5 分钟主拍编排的契约测试（F-021 第二半）。

重点验证「快照冻结」与「冷启动/能力开关/双阻尼」这三层降级逻辑，
它们决定了同一个安检结论在不同开关状态下会不会被误当成可自动执行。
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from decimal import Decimal

import pytest

from app.s1.axes import (
    DelayCostParts,
    OrderContext,
    ReassignRecord,
    StallSignals,
    apply_damping,
    locate_bottleneck,
)
from app.s1.tick import (
    BADGE_COLD_START,
    BADGE_DRY_RUN,
    BADGE_LIVE,
    CAP_AXIS1,
    CAP_AXIS2,
    CAP_AXIS3,
    CARD_ECON_CUTOFF,
    CARD_STALL_IT_ESCALATE,
    CARD_STALL_LEADER,
    CARD_STALL_SUP,
    CARD_WIP_TRAFFIC_LIGHT,
    COLD_START_BANNER,
    MODE_DISABLED,
    MODE_DRY_RUN,
    MODE_LIVE,
    FrozenTask,
    TickError,
    evaluate,
    freeze_snapshot,
)

NOW = datetime(2026, 11, 28, 10, 0, tzinfo=timezone.utc)

LIVE_ALL = {CAP_AXIS1: MODE_LIVE, CAP_AXIS2: MODE_LIVE, CAP_AXIS3: MODE_LIVE}


def _snapshot(**kwargs):
    params = {
        "warehouse": "W01",
        "tick_at": NOW,
        "wip": {"PICK": 10.0, "RECHECK": 10.0},
        "headcount_by_stage": {"PICK": 10, "RECHECK": 2},
        "base_rate_per_minute": 1.0,
        "policy_version": "policy-v1",
        "capability": LIVE_ALL,
        "stage_order": ("PICK", "RECHECK"),
    }
    params.update(kwargs)
    return freeze_snapshot(**params)


def _order(order_id: str, *, slack_target: float, cost: str, bottleneck_minutes: float = 10.0):
    deadline = NOW + timedelta(minutes=slack_target + bottleneck_minutes)
    return OrderContext(
        order_id=order_id,
        deadline=deadline,
        stage_minutes={"RECHECK": bottleneck_minutes},
        cost=DelayCostParts(platform_penalty=Decimal(cost)),
    )


# ---------------------------------------------------------------------------
# 快照冻结
# ---------------------------------------------------------------------------


def test_snapshot_is_isolated_from_source_mutation() -> None:
    """冻结后外部再改源 dict / list，本拍结论不得变化——这是「快照冻结」的全部意义。"""
    wip = {"PICK": 10.0, "RECHECK": 10.0}
    heads = {"PICK": 10, "RECHECK": 2}
    capability = {CAP_AXIS2: MODE_DRY_RUN}
    tasks = [FrozenTask(task_id="T1", stage="RECHECK", quantity=2.0, remaining_minutes=5.0)]

    snapshot = freeze_snapshot(
        warehouse="W01",
        tick_at=NOW,
        wip=wip,
        headcount_by_stage=heads,
        base_rate_per_minute=1.0,
        policy_version="policy-v1",
        capability=capability,
        in_flight=tasks,
        stage_order=("PICK", "RECHECK"),
    )

    wip["PICK"] = 9999.0
    heads["PICK"] = 9999
    capability[CAP_AXIS2] = MODE_LIVE
    tasks[0] = FrozenTask(task_id="T2", stage="PICK", quantity=100.0)

    assert snapshot.wip["PICK"] == 10.0
    assert snapshot.headcount_by_stage["PICK"] == 10
    assert snapshot.mode_of(CAP_AXIS2) == MODE_DRY_RUN
    assert snapshot.in_flight[0].task_id == "T1"
    assert snapshot.badge() == BADGE_DRY_RUN


def test_in_flight_tasks_count_into_effective_wip() -> None:
    """在途任务已释放、不可重规划，只能以 WIP 计入，避免重复扣产能。"""
    snapshot = _snapshot(
        in_flight=[FrozenTask(task_id="T1", stage="RECHECK", quantity=3.0, remaining_minutes=6.0)]
    )
    assert snapshot.wip["RECHECK"] == 10.0
    assert snapshot.effective_wip()["RECHECK"] == 13.0


def test_negative_in_flight_values_are_rejected() -> None:
    with pytest.raises(TickError):
        FrozenTask(task_id="T1", stage="PICK", remaining_minutes=-1.0)
    with pytest.raises(TickError):
        FrozenTask(task_id="T1", stage="PICK", quantity=-1.0)
    with pytest.raises(TickError):
        freeze_snapshot(
            warehouse="",
            tick_at=NOW,
            wip={},
            headcount_by_stage={},
            base_rate_per_minute=1.0,
            policy_version="p",
        )


# ---------------------------------------------------------------------------
# 轴三
# ---------------------------------------------------------------------------


def _stall_signals(stage: str = "PICK", peers: bool = True) -> StallSignals:
    return StallSignals(
        stage=stage,
        rate_per_minute=1.0,
        baseline_rate_per_minute=10.0,
        backlog_slope_per_minute=2.0,
        peer_output_normal=peers,
        team_code="TEAM-1",
        person_id="P1",
    )


def test_red_stall_produces_leader_card_only_when_live() -> None:
    snapshot = _snapshot()
    result = evaluate(
        snapshot,
        stalls=[_stall_signals()],
        abnormal_minutes_by_stage={"PICK": 15.0},
        cold_start=False,
    )
    cards = result.by_type(CARD_STALL_LEADER)
    assert len(cards) == 1
    assert cards[0].owner_role == "s1_ldr"
    assert cards[0].priority == "R1"
    assert cards[0].executable is True  # live 才允许一键认领
    assert cards[0].data_source_badge == BADGE_LIVE
    assert cards[0].target_scope["team_code"] == "TEAM-1"
    assert cards[0].target_scope["person_id"] == "P1"


def test_yellow_stall_only_produces_warning() -> None:
    result = evaluate(
        _snapshot(),
        stalls=[_stall_signals()],
        abnormal_minutes_by_stage={"PICK": 6.0},
        cold_start=False,
    )
    assert result.by_type(CARD_STALL_LEADER) == ()
    assert any("黄灯" in warning for warning in result.warnings)


def test_all_stage_stall_escalates_to_it_card() -> None:
    result = evaluate(
        _snapshot(),
        stalls=[_stall_signals(peers=False)],
        abnormal_minutes_by_stage={"PICK": 20.0},
        cold_start=False,
    )
    cards = result.by_type(CARD_STALL_IT_ESCALATE)
    assert len(cards) == 1
    assert cards[0].children == ("IT",)
    assert cards[0].executable is False


def test_disabled_axis3_produces_no_stall_card() -> None:
    snapshot = _snapshot(capability={CAP_AXIS3: MODE_DISABLED})
    result = evaluate(
        snapshot,
        stalls=[_stall_signals()],
        abnormal_minutes_by_stage={"PICK": 30.0},
        cold_start=False,
    )
    assert result.by_type(CARD_STALL_LEADER) == ()
    assert any("轴三能力开关为 disabled" in warning for warning in result.warnings)


# ---------------------------------------------------------------------------
# 轴二
# ---------------------------------------------------------------------------


def test_bottleneck_card_carries_formula_trace_and_reassign_decision() -> None:
    result = evaluate(_snapshot(), cold_start=False)
    cards = result.by_type(CARD_STALL_SUP)
    assert len(cards) == 1
    card = cards[0]
    assert card.owner_role == "s1_sup"
    assert card.priority == "R2"
    trace = card.trace_lines()
    assert "R_k^eff" in trace
    assert "R_k^net" in trace
    assert "WIP̂" in trace
    assert card.target_scope["reassign_status"] == "OK"
    assert card.executable is True


def test_dry_run_axis2_never_executable() -> None:
    snapshot = _snapshot(capability={CAP_AXIS2: MODE_DRY_RUN})
    card = evaluate(snapshot, cold_start=False).by_type(CARD_STALL_SUP)[0]
    assert card.executable is False
    assert card.data_source_badge == BADGE_DRY_RUN


def test_blocked_reassignment_still_emits_card_with_reason() -> None:
    """调岗被阻断也要出卡——主管要能看到「为什么不建议调岗」。"""
    snapshot = _snapshot(headcount_by_stage={"PICK": 4, "RECHECK": 2})
    card = evaluate(snapshot, cold_start=False).by_type(CARD_STALL_SUP)[0]
    assert card.executable is False
    assert card.target_scope["reassign_status"] == "MAGNITUDE_LOCK"
    assert "MAGNITUDE_LOCK" in card.summary


def test_observe_window_history_blocks_reassignment_inside_tick() -> None:
    history = (
        ReassignRecord(from_stage="PICK", to_stage="RECHECK", applied_at=NOW - timedelta(minutes=5)),
    )
    card = evaluate(_snapshot(), reassign_history=history, now=NOW, cold_start=False).by_type(
        CARD_STALL_SUP
    )[0]
    assert card.target_scope["reassign_status"] == "OBSERVE_WINDOW_LOCK"


# ---------------------------------------------------------------------------
# 轴一
# ---------------------------------------------------------------------------


def test_cold_start_only_emits_wip_traffic_light() -> None:
    """TBD-1：冷启动期关闭自动切线，只出 WIP 红黄灯 + 人工拍板。"""
    result = evaluate(
        _snapshot(),
        orders=[_order("O1", slack_target=-10.0, cost="100")],
        cold_start=True,
    )
    assert result.cold_start is True
    assert result.badge == BADGE_COLD_START
    assert result.by_type(CARD_ECON_CUTOFF) == ()
    card = result.by_type(CARD_WIP_TRAFFIC_LIGHT)[0]
    assert card.executable is False
    assert card.data_source_badge == BADGE_COLD_START
    assert card.formula_trace[0] == COLD_START_BANNER


def test_live_axis1_emits_cutoff_card_with_rescued_and_conceded() -> None:
    result = evaluate(
        _snapshot(notes={"forecast_minutes": 10}),
        orders=[
            _order("HIGH", slack_target=-5.0, cost="900"),
            _order("MID", slack_target=-5.0, cost="400"),
            _order("LOW", slack_target=-5.0, cost="10"),
        ],
        cold_start=False,
    )
    card = result.by_type(CARD_ECON_CUTOFF)[0]
    assert card.priority == "R3"
    assert card.owner_role == "s1_sup"
    assert card.executable is False  # R3 必须人工拍板
    assert set(card.target_scope["rescued"]) | set(card.target_scope["conceded"]) == {
        "HIGH",
        "MID",
        "LOW",
    }
    assert "C_rem(T)" in card.trace_lines()


def test_orders_already_in_rescue_queue_are_excluded() -> None:
    result = evaluate(
        _snapshot(orders_in_rescue=("O1",)),
        orders=[_order("O1", slack_target=-5.0, cost="900")],
        cold_start=False,
    )
    assert result.by_type(CARD_ECON_CUTOFF) == ()
    assert any("已在抢救队列" in warning for warning in result.warnings)


# ---------------------------------------------------------------------------
# 双阻尼
# ---------------------------------------------------------------------------


def test_damping_exceeded_degrades_all_cards_to_r2_without_dropping() -> None:
    baseline = evaluate(_snapshot(), cold_start=False)
    assert len(baseline.cards) >= 1

    damping = apply_damping(Decimal("0.30"), {"WAVE-A": Decimal("0.20")})
    degraded = evaluate(_snapshot(), cold_start=False, damping=damping)

    assert len(degraded.cards) == len(baseline.cards)  # 不截断
    for card in degraded.cards:
        assert card.r2_degraded is True
        assert card.executable is False
    assert any("超过上限" in warning for warning in degraded.warnings)


def test_damping_within_limits_keeps_cards_unchanged() -> None:
    damping = apply_damping(Decimal("0.02"), {})
    result = evaluate(_snapshot(), cold_start=False, damping=damping)
    assert all(card.r2_degraded is False for card in result.cards)


# ---------------------------------------------------------------------------
# 一致性
# ---------------------------------------------------------------------------


def test_bottleneck_reported_by_tick_matches_axes_helper() -> None:
    """编排层与纯函数层必须指向同一个瓶口，避免两处口径漂移。"""
    snapshot = _snapshot()
    effective_wip = snapshot.effective_wip()
    expected = locate_bottleneck(
        effective_wip,
        {"PICK": 10.0, "RECHECK": 2.0},
        stage_order=snapshot.stage_order,
    )
    assert expected is not None
    card = evaluate(snapshot, cold_start=False).by_type(CARD_STALL_SUP)[0]
    assert card.target_scope["stage"] == expected.stage
