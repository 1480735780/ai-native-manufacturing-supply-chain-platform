from __future__ import annotations

import pytest

from app.s1.exec_grant import (
    TOKEN_TTL_SECONDS,
    ExecGrantError,
    S1ExecGrantSigner,
    canonical_scope_json,
    scope_hash,
)

SECRET = "test-only-s1-exec-grant-secret-32-bytes"
EXPECTED_HASH = "620e4af66505a06efe24f48aa05469d8db46b9087954949635399d65bd7b134a"
EXPECTED_TOKEN = (
    "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtY3VycmVudCIsInR5cCI6IkpXVCJ9."
    "eyJhY3Rpb25fY29kZSI6IkNIRUNLX0JBVENIIiwiYXVkIjoid21zLXMxLWV4ZWMiLCJjdXNfY29kZXMiOlsiQzAwMSIsIkMwMDIiXSwiZW50aXR5X2lkcyI6WyJFMSIsIkUyIl0sImV4ZWN1dGlvbl9pZCI6ImV4ZWMtMSIsImV4cCI6MTcwMDAwMDA2MCwiaWF0IjoxNzAwMDAwMDAwLCJpc3MiOiJ3bXMtYWdlbnQtczEiLCJqdGkiOiJqdGktMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNjIwZTRhZjY2NTA1YTA2ZWZlMjRmNDhhYTA1NDY5ZDhkYjQ2YjkwODc5NTQ5NDk2MzUzOTlkNjViZDdiMTM0YSIsIndhcmVob3VzZSI6IlcwMiJ9."
    "yRpgQ8G15mfOYwNsQX4-3aCoaKsIYU3atzEeCgv_4Fk"
)


def test_scope_hash_is_canonical_order_independent_and_deduplicated() -> None:
    assert canonical_scope_json("W02", ["C002", "C001", "C002"], ["E2", "E1"]) == (
        '{"cusCodes":["C001","C002"],"entityIds":["E1","E2"],"warehouse":"W02"}'
    )
    assert scope_hash("W02", ["C002", "C001", "C002"], ["E2", "E1"]) == EXPECTED_HASH
    assert scope_hash("W02", ["C001", "C002"], ["E1", "E2"]) == EXPECTED_HASH


def test_unicode_scope_sorting_uses_utf16_code_units() -> None:
    assert canonical_scope_json("W02", ["\ue000", "\U00010000"], []) == (
        '{"cusCodes":["𐀀","\ue000"],"entityIds":[],"warehouse":"W02"}'
    )
    assert scope_hash("W02", ["\ue000", "\U00010000"], []) == (
        "56a30a955302db828a18f0f69c349bdf8a1c11ef17d83ca51bd860c45fe601f5"
    )


def test_signer_matches_java_interoperability_vector() -> None:
    signer = S1ExecGrantSigner(current_secret=SECRET, current_kid="test-current")
    issued = signer.issue(
        execution_id="exec-1",
        action_code="CHECK_BATCH",
        warehouse="W02",
        cus_codes=["C002", "C001", "C002"],
        entity_ids=["E2", "E1"],
        now=1700000000,
        jti="jti-1",
    )
    assert issued.token == EXPECTED_TOKEN
    assert issued.claims["target_scope_hash"] == EXPECTED_HASH
    assert issued.claims["exp"] - issued.claims["iat"] == TOKEN_TTL_SECONDS


@pytest.mark.parametrize(
    "kwargs",
    [
        {"current_secret": "too-short", "current_kid": "kid"},
        {"current_secret": SECRET, "current_kid": ""},
        {"current_secret": SECRET, "current_kid": "kid", "ttl_seconds": 30},
    ],
)
def test_signer_rejects_invalid_configuration(kwargs: dict) -> None:
    with pytest.raises(ExecGrantError):
        S1ExecGrantSigner(**kwargs)


def test_signer_rejects_blank_scope_and_oversized_identifiers() -> None:
    signer = S1ExecGrantSigner(current_secret=SECRET, current_kid="test-current")
    base = {
        "execution_id": "exec-1",
        "action_code": "CHECK_BATCH",
        "warehouse": "W02",
        "cus_codes": ["C001"],
        "entity_ids": ["E1"],
    }
    with pytest.raises(ExecGrantError):
        signer.issue(**{**base, "warehouse": " "})
    with pytest.raises(ExecGrantError):
        signer.issue(**{**base, "cus_codes": [""]})
    with pytest.raises(ExecGrantError):
        signer.issue(**{**base, "execution_id": "x" * 41})
    with pytest.raises(ExecGrantError):
        signer.issue(**{**base, "jti": "x" * 65})
