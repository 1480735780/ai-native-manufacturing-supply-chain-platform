"""执行前策略指纹复核：变了要重新决策，缺失要拒，非 live 不拦演练。"""

from __future__ import annotations

import pytest

from app.s1.policy_guard import (
    CODE_POLICY_CHANGED,
    CODE_POLICY_MISSING,
    GuardVerdict,
    PolicyChangedError,
    check_policy,
    require_policy,
)

HASH_A = "a" * 64
HASH_B = "b" * 64


def test_same_hash_passes():
    result = check_policy(decided_hash=HASH_A, current_hash=HASH_A)
    assert result.verdict is GuardVerdict.PASS
    assert result.allowed and result.code is None
    assert result.decided_hash == HASH_A


def test_changed_hash_in_live_requires_redecide():
    result = check_policy(decided_hash=HASH_A, current_hash=HASH_B, execution_mode="live")
    assert result.verdict is GuardVerdict.REDECIDE
    assert result.code == CODE_POLICY_CHANGED == 9996
    assert not result.allowed


def test_changed_hash_in_dry_run_does_not_block():
    result = check_policy(decided_hash=HASH_A, current_hash=HASH_B, execution_mode="dry_run")
    assert result.allowed
    assert "不是 live" in result.message
    assert result.decided_hash == HASH_A and result.current_hash == HASH_B


def test_missing_hash_is_rejected_in_any_mode():
    for mode in ("live", "dry_run", "disabled"):
        result = check_policy(decided_hash=None, current_hash=HASH_A, execution_mode=mode)
        assert not result.allowed, mode
        assert result.code == CODE_POLICY_MISSING
        assert "策略指纹缺失" in result.message


def test_normalisation_ignores_case_and_padding():
    assert check_policy(decided_hash=f"  {HASH_A.upper()} ", current_hash=HASH_A).allowed
    assert not check_policy(decided_hash=" A " * 1, current_hash="b").allowed


def test_require_policy_raises_with_code_and_hashes():
    with pytest.raises(PolicyChangedError) as changed:
        require_policy(decided_hash=HASH_A, current_hash=HASH_B)
    assert changed.value.code == 9996
    assert changed.value.decided_hash == HASH_A
    assert changed.value.current_hash == HASH_B


def test_require_policy_returns_result_when_allowed():
    result = require_policy(decided_hash=HASH_A, current_hash=HASH_A)
    assert result.allowed and result.code is None
