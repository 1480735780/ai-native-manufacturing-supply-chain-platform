"""F-130 S2 证据 Manifest：真实 PG 落库、幂等重放、冲突判定与只读复核。

连真实测试库（`WMS_AGENT_TEST_DB_URL`，库名必须含 test），只写
`wms_agent.agent_s2_snapshot_manifests`；建表只走版本化迁移 V024。
"""

from __future__ import annotations

import copy
import json
import os
from datetime import datetime, timedelta, timezone
from typing import Any

import psycopg
import pytest
from psycopg.rows import dict_row

from app.scan.migrations.runner import apply_migrations_sync
from app.s2.manifest_store import (
    ManifestConflict,
    PostgresS2ManifestStore,
    S2ManifestStoreUnavailableError,
)
from app.s2.manifests import build_manifest, verify_manifest

WAREHOUSE = "F130"
SCENARIO = "B"
TICK = datetime(2026, 12, 3, 2, 0, tzinfo=timezone.utc)
POLICY_HASH = "a" * 64
REFS = [
    {"kind": "java-read", "ref": "GET /stock/s1/reconcile/status", "sha256": "b" * 64, "rows": 7},
    {"kind": "mysql-snapshot", "ref": "wm_to_up_goods@2026-12-03", "sha256": "c" * 64},
]


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        # 未设置 DSN 属于「本机没有测试库」，跳过而不是失败：`init.sh --agent` 不注入该变量。
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库；未设置时跳过真 PG 用例")
    database = dsn.rsplit("/", 1)[-1] if dsn else ""
    if "test" not in database:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT to_regclass('wms_agent.agent_s2_snapshot_manifests') IS NOT NULL AS present"
        )
        if not cur.fetchone()["present"]:
            return
        cur.execute(
            "DELETE FROM wms_agent.agent_s2_snapshot_manifests WHERE warehouse = %s",
            (WAREHOUSE,),
        )


def _manifest(**overrides: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "warehouse": WAREHOUSE,
        "scenario": SCENARIO,
        "tick_at": TICK,
        "policy_version": "v0.1.0-draft",
        "policy_hash": POLICY_HASH,
        "source_refs": copy.deepcopy(REFS),
        "captured_by": "pytest",
    }
    payload.update(overrides)
    return build_manifest(**payload)


@pytest.fixture
async def store() -> Any:
    dsn = _dsn()
    apply_migrations_sync(dsn)
    _cleanup(dsn)
    value = PostgresS2ManifestStore(dsn)
    try:
        yield value
    finally:
        _cleanup(dsn)


async def test_table_present_after_migration(store):
    assert await store.table_present() is True


async def test_save_and_get_roundtrip(store):
    manifest = _manifest()
    result = await store.save(manifest)
    assert result.replayed is False
    assert result.manifest["manifest_id"] == manifest["manifest_id"]

    row = await store.get(manifest["manifest_id"])
    assert row is not None
    assert row["warehouse"] == WAREHOUSE
    assert row["scenario"] == SCENARIO
    assert row["tick_at"] == TICK
    assert row["source_count"] == 2
    assert row["source_refs"] == manifest["source_refs"]
    assert row["index_hash"] == manifest["index_hash"]
    assert verify_manifest(row).ok


async def test_replay_is_idempotent(store):
    manifest = _manifest()
    first = await store.save(manifest)
    second = await store.save(_manifest())
    assert first.replayed is False
    assert second.replayed is True
    assert second.manifest["manifest_id"] == manifest["manifest_id"]
    rows = await store.list_recent(warehouse=WAREHOUSE, scenario=SCENARIO)
    assert len(rows) == 1


async def test_conflicting_content_raises(store):
    await store.save(_manifest())
    conflicting = _manifest(
        source_refs=[{"kind": "java-read", "ref": "GET /stock/s1/reconcile/status", "sha256": "d" * 64}]
    )
    with pytest.raises(ManifestConflict):
        await store.save(conflicting)


async def test_verify_clean_then_detects_tamper(store):
    manifest = _manifest()
    await store.save(manifest)
    report = await store.verify(warehouse=WAREHOUSE, scenario=SCENARIO)
    assert report.ok
    assert report.checked == 1

    tampered_refs = copy.deepcopy(manifest["source_refs"])
    tampered_refs[0]["ref"] = "GET /stock/s1/reconcile/status?tampered=1"
    with psycopg.connect(_dsn()) as conn:
        conn.execute(
            "UPDATE wms_agent.agent_s2_snapshot_manifests SET source_refs = %s::jsonb"
            " WHERE manifest_id = %s",
            (json.dumps(tampered_refs, ensure_ascii=False), manifest["manifest_id"]),
        )
        conn.commit()

    report = await store.verify(warehouse=WAREHOUSE, scenario=SCENARIO)
    assert not report.ok
    assert len(report.tampered) == 1
    assert report.tampered[0]["manifest_id"] == manifest["manifest_id"]
    assert any("index_hash" in problem for problem in report.tampered[0]["problems"])


async def test_verify_reports_missing_expected(store):
    await store.save(_manifest())
    later = TICK + timedelta(hours=1)
    report = await store.verify(
        warehouse=WAREHOUSE,
        scenario=SCENARIO,
        expected=[
            {"warehouse": WAREHOUSE, "scenario": SCENARIO, "tick_at": TICK.isoformat()},
            {"warehouse": WAREHOUSE, "scenario": SCENARIO, "tick_at": later.isoformat()},
            {"warehouse": WAREHOUSE, "scenario": SCENARIO, "tick_at": "not-a-time"},
        ],
    )
    assert report.checked == 1
    assert not report.ok
    assert len(report.missing) == 2
    assert report.missing[0]["problems"] == ["该拍没有 Manifest"]
    assert "期望项非法" in report.missing[1]["problems"][0]


async def test_find_and_list_recent_order(store):
    first = _manifest()
    second = _manifest(tick_at=TICK + timedelta(hours=1))
    await store.save(first)
    await store.save(second)

    found = await store.find(warehouse=WAREHOUSE, scenario=SCENARIO, tick_at=TICK)
    assert found is not None and found["manifest_id"] == first["manifest_id"]

    rows = await store.list_recent(warehouse=WAREHOUSE, scenario=SCENARIO)
    assert [row["manifest_id"] for row in rows] == [second["manifest_id"], first["manifest_id"]]


async def test_verify_window_filters_by_tick_at(store):
    await store.save(_manifest())
    await store.save(_manifest(tick_at=TICK + timedelta(hours=1)))
    report = await store.verify(
        warehouse=WAREHOUSE, scenario=SCENARIO, since=TICK + timedelta(minutes=30)
    )
    assert report.checked == 1
    assert report.ok


async def test_unreachable_dsn_fails_closed():
    store = PostgresS2ManifestStore("postgresql://nobody:nobody@127.0.0.1:1/none")
    with pytest.raises(S2ManifestStoreUnavailableError):
        await store.table_present()
