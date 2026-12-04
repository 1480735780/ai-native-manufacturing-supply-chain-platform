"""`global_admission` / `combined_admission` 的离线用例（B6 签署时的接线备注）。"""

from __future__ import annotations

import pytest

from app.s2.budget import BudgetKeyError, combined_admission, global_admission


def test_global_95_degrades_c_only() -> None:
    assert global_admission("DEGRADE_C") == {"B": "ALLOW", "C": "DEGRADE"}


def test_global_100_degrades_both() -> None:
    assert global_admission("DEGRADED_RULE_ONLY") == {"B": "DEGRADE", "C": "DEGRADE"}


def test_global_normal_allows_both() -> None:
    assert global_admission("NORMAL") == {"B": "ALLOW", "C": "ALLOW"}
    assert global_admission("WARN") == {"B": "ALLOW", "C": "ALLOW"}


def test_combined_takes_worse_of_two_scopes() -> None:
    # 当天正常但全局 95%：C 被压，B 仍放行
    assert combined_admission("NORMAL", "DEGRADE_C", "C") == "DEGRADE"
    assert combined_admission("NORMAL", "DEGRADE_C", "B") == "ALLOW"
    # 当天已 100% 但全局正常：两个场景都压
    assert combined_admission("DEGRADED_RULE_ONLY", "NORMAL", "B") == "DEGRADE"
    # 全局未校验（None）时只看当天
    assert combined_admission("NORMAL", None, "B") == "ALLOW"


def test_combined_rejects_unknown_scenario() -> None:
    with pytest.raises(BudgetKeyError):
        combined_admission("NORMAL", None, "X")
