"""S2 证据 Manifest 纯函数用例（无 I/O）：规范化、顺序无关哈希、确定性 id 与只读校验。"""

from __future__ import annotations

import copy
from datetime import datetime, timedelta, timezone

import pytest

from app.s2.manifests import (
    ManifestError,
    build_manifest,
    canonical_json,
    index_hash_for,
    manifest_id_for,
    normalize_source_refs,
    sha256_hex,
    verify_manifest,
)

TICK = datetime(2026, 12, 3, 2, 0, tzinfo=timezone.utc)
POLICY_HASH = "a" * 64
REFS = [
    {"kind": "java-read", "ref": "GET /stock/s1/reconcile/status", "sha256": "b" * 64, "rows": 7},
    {"kind": "mysql-snapshot", "ref": "wm_to_up_goods@2026-12-03", "sha256": "c" * 64},
]


def _manifest(**overrides):
    payload = {
        "warehouse": "W01",
        "scenario": "B",
        "tick_at": TICK,
        "policy_version": "v0.1.0-draft",
        "policy_hash": POLICY_HASH,
        "source_refs": copy.deepcopy(REFS),
        "captured_by": "s2-cli",
    }
    payload.update(overrides)
    return build_manifest(**payload)


def test_canonical_json_is_stable_and_compact():
    assert canonical_json({"b": 1, "a": [2, 3]}) == '{"a":[2,3],"b":1}'
    assert sha256_hex({"b": 1, "a": 2}) == sha256_hex({"a": 2, "b": 1})


def test_build_then_verify_ok():
    row = _manifest()
    assert row["source_count"] == 2
    assert row["index_hash"] == index_hash_for(row["source_refs"])
    result = verify_manifest(row)
    assert result.ok, result.problems
    assert result.problems == ()
    assert result.manifest_id == row["manifest_id"]


def test_index_hash_is_order_independent():
    forward = index_hash_for(REFS)
    backward = index_hash_for(list(reversed(REFS)))
    assert forward == backward


def test_index_hash_changes_when_a_ref_changes():
    mutated = copy.deepcopy(REFS)
    mutated[0]["sha256"] = "d" * 64
    assert index_hash_for(mutated) != index_hash_for(REFS)


def test_manifest_id_is_deterministic_and_key_sensitive():
    first = manifest_id_for("W01", "B", TICK)
    assert first == manifest_id_for("W01", "B", TICK)
    assert first != manifest_id_for("W01", "B", TICK + timedelta(minutes=5))
    assert first != manifest_id_for("W02", "B", TICK)
    assert first != manifest_id_for("W01", "A1", TICK)


def test_tick_at_accepts_iso_string_and_normalizes_to_utc():
    row = _manifest(tick_at="2026-12-03T10:00:00+08:00")
    assert row["tick_at"] == TICK
    assert row["manifest_id"] == manifest_id_for("W01", "B", TICK)


def test_empty_source_refs_is_allowed():
    row = _manifest(source_refs=[])
    assert row["source_count"] == 0
    assert verify_manifest(row).ok


def test_verify_detects_tampered_ref():
    row = _manifest()
    row["source_refs"][0]["ref"] = "GET /stock/s1/reconcile/status?tampered=1"
    result = verify_manifest(row)
    assert not result.ok
    assert any("index_hash" in problem for problem in result.problems)


def test_verify_detects_index_hash_mutation():
    row = _manifest()
    row["index_hash"] = "e" * 64
    result = verify_manifest(row)
    assert not result.ok
    assert any("index_hash" in problem for problem in result.problems)


def test_verify_detects_source_count_mismatch():
    row = _manifest()
    row["source_count"] = 5
    result = verify_manifest(row)
    assert not result.ok
    assert any("source_count" in problem for problem in result.problems)


def test_verify_detects_manifest_id_mutation():
    row = _manifest()
    row["manifest_id"] = "f" * 32
    result = verify_manifest(row)
    assert not result.ok
    assert any("manifest_id" in problem for problem in result.problems)


def test_verify_detects_missing_field():
    row = _manifest()
    del row["policy_version"]
    result = verify_manifest(row)
    assert not result.ok
    assert result.problems == ("缺字段 policy_version",)


def test_verify_rejects_non_mapping():
    result = verify_manifest(["not", "a", "row"])  # type: ignore[arg-type]
    assert not result.ok
    assert result.manifest_id is None


def test_verify_detects_bad_policy_hash():
    row = _manifest()
    row["policy_hash"] = "not-a-hash"
    result = verify_manifest(row)
    assert not result.ok
    assert any("policy_hash" in problem for problem in result.problems)


@pytest.mark.parametrize(
    "refs",
    [
        [{"kind": "k", "ref": "r", "sha256": "b" * 64, "unexpected": 1}],
        [{"kind": "k", "ref": "r", "sha256": "B" * 64}],
        [{"kind": "", "ref": "r", "sha256": "b" * 64}],
        [{"kind": "k", "ref": "  ", "sha256": "b" * 64}],
        [{"kind": "k", "ref": "r", "sha256": "b" * 63}],
        [{"kind": "k", "ref": "r", "sha256": "b" * 64, "rows": -1}],
        [{"kind": "k", "ref": "r", "sha256": "b" * 64, "rows": True}],
        ["not-an-object"],
        "not-a-list",
    ],
)
def test_normalize_source_refs_rejects_bad_input(refs):
    with pytest.raises(ManifestError):
        normalize_source_refs(refs)


def test_build_rejects_duplicate_source():
    duplicated = [REFS[0], dict(REFS[0])]
    with pytest.raises(ManifestError, match="重复来源"):
        _manifest(source_refs=duplicated)


def test_build_rejects_naive_tick_at():
    with pytest.raises(ManifestError, match="时区"):
        _manifest(tick_at=datetime(2026, 12, 3, 2, 0))


def test_build_rejects_unknown_scenario():
    with pytest.raises(ManifestError, match="scenario"):
        _manifest(scenario="C")


def test_build_rejects_bad_policy_hash():
    with pytest.raises(ManifestError, match="policy_hash"):
        _manifest(policy_hash="xyz")


def test_build_rejects_empty_warehouse():
    with pytest.raises(ManifestError, match="warehouse"):
        _manifest(warehouse="   ")
