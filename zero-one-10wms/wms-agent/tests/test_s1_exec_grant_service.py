"""签发闸的契约：只有「live + 策略未变」才拿得到票据。"""

from __future__ import annotations

import pytest

from app.s1.exec_grant import ExecGrantError, S1ExecGrantSigner
from app.s1.exec_grant_service import (
    CODE_INVALID_ACTION,
    CODE_MODE_NOT_LIVE,
    CODE_MODE_UNAVAILABLE,
    CODE_POLICY_CHANGED,
    ExecGrantIssuanceRefused,
    S1ExecGrantService,
)

SECRET = "s1-exec-grant-secret-for-tests-0123456789"
HASH_A = "a" * 64
HASH_B = "b" * 64


def signer() -> S1ExecGrantSigner:
    return S1ExecGrantSigner(current_secret=SECRET, current_kid="kid-1")


def service(modes, *, default_mode="disabled"):
    return S1ExecGrantService(
        signer=signer(),
        modes_provider=lambda: modes,
        default_mode=default_mode,
    )


def issue(svc, **overrides):
    kwargs = {
        "execution_id": "EXEC-1",
        "action_code": "OUTSOURCE_CALL",
        "warehouse": "W01",
        "decided_policy_hash": HASH_A,
        "current_policy_hash": HASH_A,
        "cus_codes": ["C1"],
        "entity_ids": ["O1"],
        "now": 1_800_000_000,
        "jti": "jti-1",
    }
    kwargs.update(overrides)
    return svc.issue(**kwargs)


def test_live_with_unchanged_policy_issues_a_token():
    svc = service({"OUTSOURCE_CALL": "live"})

    issued = issue(svc)

    assert issued.execution_mode == "live"
    assert issued.token.count(".") == 2
    assert issued.claims["action_code"] == "OUTSOURCE_CALL"
    assert issued.claims["execution_id"] == "EXEC-1"
    assert issued.claims["warehouse"] == "W01"
    assert issued.claims["jti"] == "jti-1"
    assert issued.claims["iat"] == 1_800_000_000
    assert issued.claims["exp"] == 1_800_000_060
    assert issued.claims["target_scope_hash"]


def test_dry_run_never_gets_a_ticket():
    svc = service({"OUTSOURCE_CALL": "dry_run"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_NOT_LIVE
    assert err.value.execution_mode == "dry_run"
    assert "dry_run" in err.value.detail


def test_disabled_never_gets_a_ticket():
    svc = service({"OUTSOURCE_CALL": "disabled"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_NOT_LIVE
    assert err.value.execution_mode == "disabled"


def test_unregistered_action_is_refused_rather_than_defaulted_to_live():
    svc = service({"GRAY_HOLD": "live"}, default_mode="live")

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_UNAVAILABLE
    assert "OUTSOURCE_CALL" in err.value.detail


def test_mode_provider_failure_is_a_refusal_not_a_pass():
    def boom():
        raise RuntimeError("PG 不可用")

    svc = S1ExecGrantService(signer=signer(), modes_provider=boom)

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_UNAVAILABLE
    assert "PG 不可用" in err.value.detail


def test_mode_provider_returning_non_mapping_is_a_refusal():
    svc = S1ExecGrantService(signer=signer(), modes_provider=lambda: ["live"])

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_UNAVAILABLE


def test_policy_drift_blocks_the_ticket():
    svc = service({"OUTSOURCE_CALL": "live"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc, current_policy_hash=HASH_B)

    assert err.value.code == CODE_POLICY_CHANGED
    assert err.value.execution_mode == "live"
    assert "重新决策" in err.value.detail


def test_missing_decided_hash_blocks_the_ticket():
    svc = service({"OUTSOURCE_CALL": "live"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc, decided_policy_hash="")

    assert err.value.code == CODE_POLICY_CHANGED


def test_missing_current_hash_blocks_the_ticket():
    svc = service({"OUTSOURCE_CALL": "live"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc, current_policy_hash="   ")

    assert err.value.code == CODE_POLICY_CHANGED


def test_unknown_mode_spelling_is_not_treated_as_live():
    svc = service({"OUTSOURCE_CALL": "model_live"})

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc)

    assert err.value.code == CODE_MODE_UNAVAILABLE


def test_mode_matching_is_case_and_whitespace_insensitive():
    svc = service({"OUTSOURCE_CALL": "  LIVE "})

    issued = issue(svc)

    assert issued.execution_mode == "live"


def test_blank_action_code_is_refused_before_reading_modes():
    calls: list[int] = []

    def modes():
        calls.append(1)
        return {"": "live"}

    svc = S1ExecGrantService(signer=signer(), modes_provider=modes)

    with pytest.raises(ExecGrantIssuanceRefused) as err:
        issue(svc, action_code="   ")

    assert err.value.code == CODE_INVALID_ACTION
    assert calls == []


def test_signer_is_not_called_when_the_gate_refuses(monkeypatch):
    svc = service({"OUTSOURCE_CALL": "dry_run"})
    called: list[dict] = []

    def spy(**kwargs):
        called.append(kwargs)
        raise AssertionError("签票方法不该被调用")

    monkeypatch.setattr(svc._signer, "issue", spy)

    with pytest.raises(ExecGrantIssuanceRefused):
        issue(svc)

    assert called == []


def test_signer_still_validates_its_own_inputs():
    svc = service({"OUTSOURCE_CALL": "live"})

    with pytest.raises(ExecGrantError):
        issue(svc, execution_id="   ")


def test_execution_mode_helper_defaults_to_disabled():
    svc = service({}, default_mode="disabled")

    assert svc.execution_mode("OUTSOURCE_CALL") == "disabled"
    assert svc.execution_mode("  ") == "disabled"
    assert service({"X": "live"}).execution_mode("x") == "live"
