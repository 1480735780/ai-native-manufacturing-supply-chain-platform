"""F-133 S2 预算三级熔断：阈值、单调档位、场景准入与桶键（纯函数，离线）。"""

from __future__ import annotations

from datetime import date, datetime, timezone

import pytest

from app.s2.budget import (
    DEFAULT_SCENARIO_TOKEN_LIMIT,
    GLOBAL_SCENARIO,
    GLOBAL_WAREHOUSE,
    BudgetError,
    BudgetKeyError,
    BudgetSnapshot,
    build_snapshot,
    guard_id_for,
    merge_state,
    period_key,
    scenario_admission,
    scope_identity,
    tier_state,
)

LIMIT = DEFAULT_SCENARIO_TOKEN_LIMIT["B"]  # 2026-12-04 重基后为 20000


@pytest.mark.parametrize(
    ("used", "expected"),
    [
        (0, "NORMAL"),
        (int(LIMIT * 0.79), "NORMAL"),
        (int(LIMIT * 0.80), "WARN"),        # 80% 整点进入告警
        (int(LIMIT * 0.95) - 1, "WARN"),
        (int(LIMIT * 0.95), "DEGRADE_C"),   # 95% 整点
        (LIMIT - 1, "DEGRADE_C"),
        (LIMIT, "DEGRADED_RULE_ONLY"),  # 100% 整点，rtnl 超限也停在这一档
        (LIMIT * 2, "DEGRADED_RULE_ONLY"),
    ],
)
def test_tier_state_boundaries(used: int, expected: str) -> None:
    assert tier_state(used, LIMIT) == expected


def test_tier_state_rejects_non_positive_limit() -> None:
    with pytest.raises(BudgetKeyError):
        tier_state(0, 0)
    with pytest.raises(BudgetKeyError):
        tier_state(-1, LIMIT)


def test_merge_state_never_downgrades() -> None:
    assert merge_state(None, "WARN") == "WARN"
    assert merge_state("DEGRADE_C", "NORMAL") == "DEGRADE_C"
    assert merge_state("WARN", "DEGRADED_RULE_ONLY") == "DEGRADED_RULE_ONLY"
    # 记录损坏（未知档位）时以当前计算为准，不抛异常卡死调用方
    assert merge_state("BROKEN", "WARN") == "WARN"


@pytest.mark.parametrize(
    ("state", "scenario", "expected"),
    [
        ("NORMAL", "B", "ALLOW"),
        ("WARN", "C", "ALLOW"),
        ("DEGRADE_C", "B", "ALLOW"),   # 95% 保 B
        ("DEGRADE_C", "C", "DEGRADE"),  # 95% 降 C
        ("DEGRADED_RULE_ONLY", "B", "DEGRADE"),
        ("DEGRADED_RULE_ONLY", "C", "DEGRADE"),
    ],
)
def test_scenario_admission(state: str, scenario: str, expected: str) -> None:
    assert scenario_admission(state, scenario) == expected


def test_scenario_admission_rejects_unknown_scenario() -> None:
    with pytest.raises(BudgetKeyError):
        scenario_admission("NORMAL", "A1")


def test_period_key_by_scope() -> None:
    at = datetime(2026, 12, 4, 23, 30, tzinfo=timezone.utc)
    assert period_key("SCENARIO_DAY", at) == "2026-12-04"
    assert period_key("GLOBAL_MONTH", at) == "2026-12"
    assert period_key("SCENARIO_DAY", date(2026, 1, 2)) == "2026-01-02"
    with pytest.raises(BudgetKeyError):
        period_key("WEEK", at)


def test_guard_id_is_deterministic_and_short() -> None:
    first = guard_id_for("SCENARIO_DAY", "W01", "B", "2026-12-04")
    second = guard_id_for("SCENARIO_DAY", "W01", "B", "2026-12-04")
    assert first == second
    assert first.startswith("bg-") and len(first) == 27
    assert guard_id_for("SCENARIO_DAY", "W02", "B", "2026-12-04") != first


def test_guard_id_rejects_blank_parts() -> None:
    with pytest.raises(BudgetKeyError):
        guard_id_for("SCENARIO_DAY", "", "B", "2026-12-04")
    with pytest.raises(BudgetKeyError):
        guard_id_for("WEEK", "W01", "B", "2026-12-04")


def test_scope_identity_for_global_and_scenario() -> None:
    assert scope_identity("GLOBAL_MONTH", "whatever", "B") == (GLOBAL_WAREHOUSE, GLOBAL_SCENARIO)
    assert scope_identity("SCENARIO_DAY", "W01", "C") == ("W01", "C")
    with pytest.raises(BudgetKeyError):
        scope_identity("SCENARIO_DAY", "W01", "A1")
    with pytest.raises(BudgetKeyError):
        scope_identity("SCENARIO_DAY", "", "B")


def _row(**overrides: object) -> dict:
    base = {
        "guard_id": guard_id_for("SCENARIO_DAY", "W01", "B", "2026-12-04"),
        "scope_kind": "SCENARIO_DAY",
        "warehouse": "W01",
        "scenario": "B",
        "period_key": "2026-12-04",
        "token_limit": LIMIT,
        "tokens_used": int(LIMIT * 0.95),  # 95% 整点 → DEGRADE_C
        "state": "DEGRADE_C",
        "version": 3,
    }
    base.update(overrides)
    return base


def test_snapshot_derives_ratio_remaining_and_admission() -> None:
    snapshot = build_snapshot(_row())
    assert snapshot.ratio == 0.95
    assert snapshot.remaining == LIMIT - int(LIMIT * 0.95)
    assert snapshot.admission() == {"B": "ALLOW", "C": "DEGRADE"}
    payload = snapshot.as_dict()
    assert payload["state"] == "DEGRADE_C"
    assert payload["admission"]["C"] == "DEGRADE"


def test_snapshot_flags_state_below_floor() -> None:
    # 有人绕过本层直接改小档位：读取时失败关闭，避免把已降级的桶当正常放行
    with pytest.raises(BudgetError):
        build_snapshot(_row(state="NORMAL"))


def test_snapshot_global_scope_has_no_admission() -> None:
    snapshot = BudgetSnapshot(
        guard_id=guard_id_for("GLOBAL_MONTH", GLOBAL_WAREHOUSE, GLOBAL_SCENARIO, "2026-12"),
        scope_kind="GLOBAL_MONTH",
        warehouse=GLOBAL_WAREHOUSE,
        scenario=GLOBAL_SCENARIO,
        period_key="2026-12",
        token_limit=10_000,
        tokens_used=0,
        state="NORMAL",
        version=1,
    )
    assert snapshot.admission() == {}
    assert snapshot.as_dict()["admission"] == {}
