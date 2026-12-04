"""F-133 S2 预算熔断桶：V027 迁移、建桶幂等、档位原子推进与版本守卫（真 PG）。

连真实测试库（`WMS_AGENT_TEST_DB_URL`，库名必须含 test）；建表只走版本化迁移 V027。
"""

from __future__ import annotations

import os
from datetime import datetime, timezone

import psycopg
import pytest
from psycopg.rows import dict_row

from app.scan.migrations.runner import apply_migrations_sync
from app.s2.budget import DEFAULT_SCENARIO_TOKEN_LIMIT, BudgetKeyError
from app.s2.budget_store import (
    BudgetConflict,
    BudgetNotFound,
    PostgresS2BudgetStore,
    S2BudgetStoreUnavailableError,
)

WAREHOUSE = "F133"
AT = datetime(2026, 12, 4, 9, 0, tzinfo=timezone.utc)
TABLE = "wms_agent.agent_s2_budget_guard"


def _dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL", "")
    if not dsn:
        pytest.skip("需要 WMS_AGENT_TEST_DB_URL 指向测试库；未设置时跳过真 PG 用例")
    database = dsn.rsplit("/", 1)[-1] if dsn else ""
    if "test" not in database:
        pytest.fail("WMS_AGENT_TEST_DB_URL 的库名必须含 test，避免误连业务库")
    return dsn


def _cleanup(dsn: str) -> None:
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute("SELECT to_regclass(%s) IS NOT NULL AS present", (TABLE,))
        if not cur.fetchone()["present"]:
            return
        cur.execute("DELETE FROM " + TABLE + " WHERE warehouse = %s", (WAREHOUSE,))
        cur.execute("DELETE FROM " + TABLE + " WHERE warehouse = '*' AND period_key = '2026-12'")
        conn.commit()


@pytest.fixture(scope="module", autouse=True)
def _schema() -> None:
    dsn = _dsn()
    _ensure_schema(dsn)
    _cleanup(dsn)
    yield
    _cleanup(dsn)


def _ensure_schema(dsn: str) -> None:
    """迁表先行；若表被用例删掉过（版本已记录不再重跑），删掉版本记录后重新应用 V027。"""
    apply_migrations_sync(dsn)
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute("SELECT to_regclass(%s) IS NOT NULL AS present", ("wms_agent.schema_migrations",))
        if cur.fetchone()["present"]:
            cur.execute("DELETE FROM wms_agent.schema_migrations WHERE version = 27")
            conn.commit()
    apply_migrations_sync(dsn)


@pytest.fixture()
def store() -> PostgresS2BudgetStore:
    return PostgresS2BudgetStore(_dsn())


def test_migration_rerun_is_idempotent() -> None:
    dsn = _dsn()
    assert apply_migrations_sync(dsn) == []  # 已应用
    assert apply_migrations_sync(dsn) == []
    with psycopg.connect(dsn, row_factory=dict_row) as conn, conn.cursor() as cur:
        cur.execute(
            """
            SELECT count(*) AS columns
            FROM information_schema.columns
            WHERE table_schema = 'wms_agent' AND table_name = 'agent_s2_budget_guard'
            """
        )
        assert cur.fetchone()["columns"] == 11
        cur.execute(
            """
            SELECT count(*) AS checks
            FROM pg_constraint
            WHERE conrelid = 'wms_agent.agent_s2_budget_guard'::regclass
              AND contype = 'c'
            """
        )
        assert cur.fetchone()["checks"] >= 5
        cur.execute(
            """
            SELECT indexdef FROM pg_indexes
            WHERE schemaname = 'wms_agent' AND tablename = 'agent_s2_budget_guard'
              AND indexname = 'uq_s2_budget_scope'
            """
        )
        row = cur.fetchone()
    assert row is not None and "UNIQUE" in row["indexdef"]


def test_ensure_is_idempotent_and_uses_prd_defaults(store: PostgresS2BudgetStore) -> None:
    first = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "B", AT))
    assert first.created is True
    assert first.snapshot.token_limit == DEFAULT_SCENARIO_TOKEN_LIMIT["B"]  # PRD §11 r1：B ≤ 20,000
    assert first.snapshot.tokens_used == 0
    assert first.snapshot.state == "NORMAL"

    second = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "B", AT))
    assert second.created is False
    assert second.snapshot.guard_id == first.snapshot.guard_id


def test_ensure_scenario_c_default_limit(store: PostgresS2BudgetStore) -> None:
    result = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "C", AT))
    assert result.snapshot.token_limit == DEFAULT_SCENARIO_TOKEN_LIMIT["C"]  # PRD §11 r1：C ≤ 18,000


def test_consume_advances_state_at_thresholds(store: PostgresS2BudgetStore) -> None:
    guard = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "B", AT)).snapshot
    step = guard.token_limit // 100

    after_80 = _call(store.consume(guard.guard_id, step * 80))
    assert after_80.state == "WARN"
    assert after_80.tokens_used == step * 80

    after_95 = _call(store.consume(guard.guard_id, step * 15))
    assert after_95.state == "DEGRADE_C"
    assert after_95.admission() == {"B": "ALLOW", "C": "DEGRADE"}

    after_100 = _call(store.consume(guard.guard_id, step * 5))
    assert after_100.state == "DEGRADED_RULE_ONLY"
    assert after_100.admission() == {"B": "DEGRADE", "C": "DEGRADE"}


def test_consume_never_downgrades(store: PostgresS2BudgetStore) -> None:
    guard = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "C", AT)).snapshot
    _call(store.consume(guard.guard_id, guard.token_limit))  # 直接打满
    # 再消费 0：按用量重算仍是 NORMAL，但桶已满档，必须保持 DEGRADED_RULE_ONLY
    again = _call(store.consume(guard.guard_id, 0))
    assert again.state == "DEGRADED_RULE_ONLY"


def test_consume_rejects_stale_version(store: PostgresS2BudgetStore) -> None:
    guard = _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "B", AT)).snapshot
    with pytest.raises(BudgetConflict):
        _call(store.consume(guard.guard_id, 10, expected_version=guard.version + 5))


def test_consume_unknown_guard_raises_not_found(store: PostgresS2BudgetStore) -> None:
    with pytest.raises(BudgetNotFound):
        _call(store.consume("bg-000000000000000000000000", 1))


def test_global_month_bucket_requires_explicit_limit(store: PostgresS2BudgetStore) -> None:
    with pytest.raises(BudgetKeyError):
        _call(store.ensure("GLOBAL_MONTH", WAREHOUSE, None, AT))
    result = _call(store.ensure("GLOBAL_MONTH", WAREHOUSE, None, AT, token_limit=100_000))
    assert result.snapshot.warehouse == "*"
    assert result.snapshot.scenario == ""
    assert result.snapshot.period_key == "2026-12"
    assert result.snapshot.admission() == {}


def test_list_filters_and_orders(store: PostgresS2BudgetStore) -> None:
    _call(store.ensure("SCENARIO_DAY", WAREHOUSE, "B", AT))
    _call(store.ensure("GLOBAL_MONTH", WAREHOUSE, None, AT, token_limit=100_000))

    day_buckets = _call(store.list(warehouse=WAREHOUSE, period="2026-12-04"))
    assert day_buckets and {item.scope_kind for item in day_buckets} == {"SCENARIO_DAY"}
    assert {item.scenario for item in day_buckets} <= {"B", "C"}

    only_day = _call(store.list(warehouse=WAREHOUSE, scope_kind="SCENARIO_DAY"))
    assert only_day and all(item.scope_kind == "SCENARIO_DAY" for item in only_day)

    only_global = _call(store.list(warehouse="*", scope_kind="GLOBAL_MONTH", period="2026-12"))
    assert len(only_global) == 1 and only_global[0].warehouse == "*"


def test_missing_table_fails_closed(store: PostgresS2BudgetStore) -> None:
    dsn = _dsn()
    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute("DROP TABLE IF EXISTS " + TABLE)
        conn.commit()
    try:
        with pytest.raises(S2BudgetStoreUnavailableError):
            _call(store.list(warehouse=WAREHOUSE))
    finally:
        _ensure_schema(dsn)


# ---------- 小工具：把 async 方法在同步用例里跑起来 ----------


def _call(coro):
    import asyncio

    return asyncio.run(coro)
