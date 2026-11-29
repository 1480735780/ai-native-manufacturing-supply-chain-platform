"""S1 PG V013–V022 迁移契约。

静态用例始终执行；真实 PG 用例要求 WMS_AGENT_TEST_DB_URL 指向库名含 test 的独立库。
约束用例与回滚用例都在事务内运行并显式回滚，不在测试库留下业务夹具。
"""

from __future__ import annotations

import json
import os
from datetime import datetime, timedelta, timezone

import pytest

from app.scan.migrations import runner as migration_runner
from app.storage.postgres import normalize_dsn

S1_TABLES_BY_VERSION = {
    13: ("agent_s1_snapshots", "agent_s1_tick_leases"),
    14: ("agent_s1_cards", "agent_s1_evidence_slices", "agent_s1_evidence_archive"),
    15: ("agent_s1_card_events",),
    16: ("agent_s1_executions", "agent_s1_execution_steps"),
    17: ("agent_user_customer_scope", "agent_user_team_scope"),
    18: (
        "agent_s1_runtime_guard",
        "agent_s1_verify_samples",
        "agent_s1_backtest_samples",
        "agent_s1_metric_daily",
    ),
    19: ("agent_s1_capability_switches", "agent_s1_capability_switch_audits"),
    22: ("agent_s1_audit_batches", "agent_s1_audit_samples"),
}
S1_TABLES = {table for tables in S1_TABLES_BY_VERSION.values() for table in tables}
KPI_KEYS = (
    "soft_heartbeat_fp_rate",
    "decision_adoption_rate",
    "cooldown_repeat_rate",
    "p0_mtta_sec",
    "p0_mttr_sec",
    "net_heal_rate",
    "damping_and_oscillation",
    "r3_timeout_fallback_ratio",
    "verify_fail_ratio",
    "reservation_pair",
    "expiry_health",
    "penalty_per_10k_orders",
)
NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)


def _pg_dsn() -> str:
    dsn = os.environ.get("WMS_AGENT_TEST_DB_URL") or ""
    if not dsn:
        pytest.skip("未设置 WMS_AGENT_TEST_DB_URL，跳过真实 PG 迁移契约测试")
    dbname = dsn.rsplit("/", 1)[-1].split("?")[0].lower()
    if "test" not in dbname:
        pytest.fail("WMS_AGENT_TEST_DB_URL 库名必须包含 test，拒绝在非测试库执行迁移")
    return normalize_dsn(dsn)


def _expect_violation(conn, sql: str, params=()) -> None:
    import psycopg

    conn.execute("SAVEPOINT s1_contract")
    try:
        conn.execute(sql, params)
    except psycopg.IntegrityError:
        conn.execute("ROLLBACK TO SAVEPOINT s1_contract")
        conn.execute("RELEASE SAVEPOINT s1_contract")
        return
    conn.execute("ROLLBACK TO SAVEPOINT s1_contract")
    conn.execute("RELEASE SAVEPOINT s1_contract")
    pytest.fail("预期 PostgreSQL 约束拒绝，但语句执行成功")


def _insert_snapshot(conn, snapshot_id: str = "s1-snapshot", tick_at=NOW) -> None:
    conn.execute(
        """
        INSERT INTO wms_agent.agent_s1_snapshots
            (snapshot_id, warehouse, tick_at, policy_version, policy_hash,
             policy_snapshot, capability_snapshot, expires_at)
        VALUES (%s, 'W02', %s, 'v1', %s, '{}'::jsonb, '{}'::jsonb, %s)
        """,
        (snapshot_id, tick_at, "a" * 64, tick_at + timedelta(days=7)),
    )


def _insert_card(conn, card_id: str = "s1-card", snapshot_id: str = "s1-snapshot") -> None:
    conn.execute(
        """
        INSERT INTO wms_agent.agent_s1_cards
            (card_id, snapshot_id, warehouse, axis, card_type, fingerprint, state)
        VALUES (%s, %s, 'W02', 'outbound', 'STALL_LEADER', 'fingerprint-1', 'PENDING_ACTION')
        """,
        (card_id, snapshot_id),
    )


def _insert_execution(conn, execution_id: str, status: str = "RUNNING") -> None:
    conn.execute(
        """
        INSERT INTO wms_agent.agent_s1_executions
            (execution_id, card_id, action_code, trigger_channel, execution_mode,
             target_scope_hash, status, hard_rule_report)
        VALUES (%s, 's1-card', 'CHECK_BATCH', 'manual', 'dry_run', %s, %s, '{}'::jsonb)
        """,
        (execution_id, "b" * 64, status),
    )


def _insert_metric(conn, metrics: dict) -> None:
    conn.execute(
        """
        INSERT INTO wms_agent.agent_s1_metric_daily (metric_date, warehouse, metrics)
        VALUES (DATE '2026-11-28', 'W02', %s::jsonb)
        """,
        (json.dumps(metrics),),
    )


def test_s1_migrations_are_discovered_in_order_and_paired() -> None:
    migrations = {item.version: item for item in migration_runner.discover_migrations()}
    assert set(range(13, 23)).issubset(migrations)
    assert sorted(migrations)[:22] == list(range(1, 23))
    for version in range(13, 23):
        migration = migrations[version]
        assert migration.up_path.is_file()
        assert migration.down_path.is_file()
        assert "wms_agent." in migration.up_path.read_text(encoding="utf-8")
        assert "wms_agent." in migration.down_path.read_text(encoding="utf-8")
    assert len(S1_TABLES) == 18


def test_s1_schema_catalog_and_idempotent_apply_on_postgres() -> None:
    import psycopg

    dsn = _pg_dsn()
    applied = migration_runner.apply_migrations_sync(dsn)
    known_versions = {item.version for item in migration_runner.discover_migrations()}
    assert set(applied).issubset(known_versions)
    assert migration_runner.apply_migrations_sync(dsn) == []

    with psycopg.connect(dsn) as conn:
        rows = conn.execute(
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'wms_agent' AND table_name = ANY(%s)
            """,
            (list(S1_TABLES),),
        ).fetchall()
        assert {row[0] for row in rows} == S1_TABLES

        versions = {
            row[0]
            for row in conn.execute(
                "SELECT version FROM wms_agent.schema_migrations WHERE version BETWEEN 13 AND 22"
            ).fetchall()
        }
        assert versions == set(range(13, 23))

        snapshot_fk_count = conn.execute(
            """
            SELECT count(*) FROM pg_constraint
            WHERE conrelid = 'wms_agent.agent_s1_cards'::regclass
              AND confrelid = 'wms_agent.agent_s1_snapshots'::regclass
            """
        ).fetchone()[0]
        assert snapshot_fk_count == 0

        active_index = conn.execute(
            """
            SELECT indexdef FROM pg_indexes
            WHERE schemaname = 'wms_agent' AND indexname = 'uq_s1_active_exec_per_card'
            """
        ).fetchone()
        assert active_index is not None
        assert "UNIQUE INDEX" in active_index[0]
        assert "RUNNING" in active_index[0] and "COMPENSATING" in active_index[0]

        constraints = {
            row[0]: row[1]
            for row in conn.execute(
                """
                SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint
                WHERE connamespace = 'wms_agent'::regnamespace
                """
            ).fetchall()
        }
        assert "chk_s1_live_requires_ready" in constraints
        assert "chk_s1_metric_daily_kpis" in constraints
        assert "uq_s1_active_exec_per_card" not in constraints


def test_s1_constraints_accept_valid_rows_and_reject_invalid_rows_on_postgres() -> None:
    import psycopg

    dsn = _pg_dsn()
    migration_runner.apply_migrations_sync(dsn)
    with psycopg.connect(dsn) as conn:
        _insert_snapshot(conn)
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_snapshots
                (snapshot_id, warehouse, tick_at, policy_version, policy_hash,
                 policy_snapshot, capability_snapshot, expires_at)
            VALUES ('s1-snapshot-duplicate', 'W02', %s, 'v1', %s, '{}'::jsonb, '{}'::jsonb, %s)
            """,
            (NOW, "a" * 64, NOW + timedelta(days=7)),
        )
        _insert_card(conn)
        _expect_violation(
            conn,
            """
            UPDATE wms_agent.agent_s1_cards SET version = 0 WHERE card_id = 's1-card'
            """
        )
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_tick_leases (warehouse, fencing_token)
            VALUES ('W02', -1)
            """
        )

        evidence_sql = """
            INSERT INTO wms_agent.agent_s1_evidence_slices (card_id, doc_id, doc_kind, payload)
            VALUES (%s, %s, 'source', '{}'::jsonb)
        """
        conn.execute(evidence_sql, ("s1-card", "doc-1"))
        _expect_violation(conn, evidence_sql, ("s1-card", "doc-1"))
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_evidence_archive
                (card_id, doc_id, doc_kind, payload, captured_at)
            VALUES ('s1-card', 'doc-1', 'source', '{}'::jsonb, %s)
            """,
            (NOW,),
        )

        event_sql = """
            INSERT INTO wms_agent.agent_s1_card_events
                (card_id, to_state, actor_type, idempotency_token)
            VALUES (%s, 'PENDING_ACTION', 'system', 'event-1')
        """
        conn.execute(event_sql, ("s1-card",))
        _expect_violation(conn, event_sql, ("s1-card",))
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_card_events
                (card_id, to_state, actor_type, idempotency_token)
            VALUES ('missing-card', 'PENDING_ACTION', 'system', 'event-fk')
            """
        )

        _insert_execution(conn, "exec-1")
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES ('exec-2', 's1-card', 'CHECK_BATCH', 'manual', 'dry_run',
                    %s, 'RUNNING', '{}'::jsonb)
            """,
            ("b" * 64,),
        )
        _insert_execution(conn, "exec-terminal", "SUCCEEDED")
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES ('exec-bad-status', 's1-card', 'CHECK_BATCH', 'manual', 'dry_run',
                    %s, 'UNKNOWN', '{}'::jsonb)
            """,
            ("b" * 64,),
        )
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES ('exec-fk', 'missing-card', 'CHECK_BATCH', 'manual', 'dry_run',
                    %s, 'RUNNING', '{}'::jsonb)
            """,
            ("b" * 64,),
        )

        step_sql = """
            INSERT INTO wms_agent.agent_s1_execution_steps
                (execution_id, step_seq, action_code, idempotency_key)
            VALUES (%s, 1, 'CHECK_BATCH', 'step-1')
        """
        conn.execute(step_sql, ("exec-1",))
        _expect_violation(conn, step_sql, ("exec-1",))
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_execution_steps
                (execution_id, step_seq, action_code, idempotency_key)
            VALUES ('missing-exec', 1, 'CHECK_BATCH', 'step-fk')
            """
        )

        customer_sql = """
            INSERT INTO wms_agent.agent_user_customer_scope
                (user_id, warehouse, role_code, cus_code)
            VALUES ('user-1', 'W02', 's1_ops', 'C001')
        """
        conn.execute(customer_sql)
        _expect_violation(conn, customer_sql)
        team_sql = """
            INSERT INTO wms_agent.agent_user_team_scope
                (user_id, warehouse, team_code, bin_areas)
            VALUES ('user-1', 'W02', 'TEAM-1', '[]'::jsonb)
        """
        conn.execute(team_sql)
        _expect_violation(conn, team_sql)

        verify_sql = """
            INSERT INTO wms_agent.agent_s1_verify_samples
                (warehouse, cohort_key, source_ref_id, axis, rule_type, stage,
                 shift, complexity_bucket, load_band, policy_version, intervened)
            VALUES ('W02', 'cohort-1', 'source-1', 'outbound', 'STALL', 'before',
                    'DAY', 'NORMAL', 'high', 'v1', TRUE)
        """
        conn.execute(verify_sql)
        _expect_violation(conn, verify_sql)

        backtest_sql = """
            INSERT INTO wms_agent.agent_s1_backtest_samples
                (warehouse, entity_type, entity_id, stage, attempt_seq,
                 complexity_bucket, actual_duration_sec, start_source, occurred_at)
            VALUES ('W02', 'task', 'task-1', 'COMPLETED', 1, 'NORMAL', %s, %s, %s)
        """
        conn.execute(backtest_sql, (12.5, "EXPLICIT_SCAN", NOW))
        _expect_violation(conn, backtest_sql, (12.5, "EXPLICIT_SCAN", NOW))
        _expect_violation(conn, backtest_sql, (12.5, "INFERRED_ASSIGN", NOW))
        _expect_violation(conn, backtest_sql, (-1, "EXPLICIT_SCAN", NOW))

        metric_sql = """
            INSERT INTO wms_agent.agent_s1_metric_daily (metric_date, warehouse, metrics)
            VALUES (DATE '2026-11-28', 'W02', %s::jsonb)
        """
        _insert_metric(conn, {key: None for key in KPI_KEYS})
        _expect_violation(conn, metric_sql, (json.dumps({"p0_mtta_sec": 100}),))

        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_capability_switches (warehouse, capability_key)
            VALUES ('W02', 'axis-1')
            """
        )
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_capability_switches
                (warehouse, capability_key, maturity_stage, execution_mode)
            VALUES ('W02', 'axis-live-cold', 'cold_start', 'live')
            """
        )
        _expect_violation(
            conn,
            """
            INSERT INTO wms_agent.agent_s1_capability_switches
                (warehouse, capability_key, maturity_stage)
            VALUES ('W02', 'axis-bad-stage', 'unknown')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_capability_switches
                (warehouse, capability_key, maturity_stage, execution_mode)
            VALUES ('W02', 'axis-ready-live', 'ready', 'live')
            """
        )
        conn.rollback()


def test_s1_down_scripts_backup_every_table_in_reverse_order_on_postgres() -> None:
    import psycopg

    dsn = _pg_dsn()
    migrations = {item.version: item for item in migration_runner.discover_migrations()}
    migration_runner.apply_migrations_sync(dsn)
    with psycopg.connect(dsn) as conn:
        conn.execute("DROP TABLE IF EXISTS wms_agent.agent_s1_card_events_request_hash_v020_backup")
        for version, tables in S1_TABLES_BY_VERSION.items():
            for table in tables:
                conn.execute(f"DROP TABLE IF EXISTS wms_agent.{table}_v{version:03d}_backup")

        _insert_snapshot(conn, "down-snapshot")
        conn.execute(
            "INSERT INTO wms_agent.agent_s1_tick_leases (warehouse, lease_owner, fencing_token) "
            "VALUES ('W02', 'worker-1', 1)"
        )
        _insert_card(conn, "down-card", "down-snapshot")
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_evidence_slices (card_id, doc_id, doc_kind, payload)
            VALUES ('down-card', 'doc-hot', 'source', '{}'::jsonb)
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_evidence_archive
                (card_id, doc_id, doc_kind, payload, captured_at)
            VALUES ('down-card', 'doc-cold', 'source', '{}'::jsonb, %s)
            """,
            (NOW,),
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_card_events
                (card_id, to_state, actor_type, idempotency_token)
            VALUES ('down-card', 'PENDING_ACTION', 'system', 'down-event')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_executions
                (execution_id, card_id, action_code, trigger_channel, execution_mode,
                 target_scope_hash, status, hard_rule_report)
            VALUES ('down-exec', 'down-card', 'CHECK_BATCH', 'manual', 'dry_run',
                    %s, 'RUNNING', '{}'::jsonb)
            """,
            ("b" * 64,),
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_execution_steps
                (execution_id, step_seq, action_code, idempotency_key)
            VALUES ('down-exec', 1, 'CHECK_BATCH', 'down-step')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_user_customer_scope (user_id, warehouse, role_code, cus_code)
            VALUES ('down-user', 'W02', 's1_ops', 'C001')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_user_team_scope (user_id, warehouse, team_code)
            VALUES ('down-user', 'W02', 'TEAM-1')
            """
        )
        conn.execute(
            "INSERT INTO wms_agent.agent_s1_runtime_guard (warehouse, degraded) VALUES ('W02', TRUE)"
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_verify_samples
                (warehouse, cohort_key, source_ref_id, axis, rule_type, stage,
                 shift, complexity_bucket, load_band, policy_version, intervened)
            VALUES ('W02', 'down-cohort', 'down-source', 'outbound', 'STALL', 'before',
                    'DAY', 'NORMAL', 'high', 'v1', TRUE)
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_backtest_samples
                (warehouse, entity_type, entity_id, stage, attempt_seq,
                 complexity_bucket, actual_duration_sec, start_source, occurred_at)
            VALUES ('W02', 'task', 'down-task', 'COMPLETED', 1, 'NORMAL', 10, 'EXPLICIT_SCAN', %s)
            """,
            (NOW,),
        )
        _insert_metric(conn, {key: None for key in KPI_KEYS})
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_capability_switches (warehouse, capability_key)
            VALUES ('W02', 'down-capability')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_capability_switch_audits
                (warehouse, capability_key, after_state, operator_type)
            VALUES ('W02', 'down-capability', '{}'::jsonb, 'system')
            """
        )

        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_audit_batches
                (batch_id, warehouse, policy_version, sample_target, seed, created_by)
            VALUES ('down-batch', 'W02', 'v1', 10, 1, 'tester')
            """
        )
        conn.execute(
            """
            INSERT INTO wms_agent.agent_s1_audit_samples
                (batch_id, warehouse, stratum, channel, channel_source,
                 entity_key, predicted_level, observed_at)
            VALUES ('down-batch', 'W02', 'JD:high:NONE', 'JD', 'CONFIG_MAP', 'lot-1', 'high', %s)
            """,
            (NOW,),
        )
        conn.execute(migrations[22].down_path.read_text(encoding="utf-8"))
        for table in S1_TABLES_BY_VERSION[22]:
            active_audit = conn.execute(
                "SELECT to_regclass(%s)", (f"wms_agent.{table}",)
            ).fetchone()[0]
            backup_audit = conn.execute(
                "SELECT to_regclass(%s)", (f"wms_agent.{table}_v022_backup",)
            ).fetchone()[0]
            assert active_audit is None
            assert backup_audit is not None
            assert conn.execute(
                f"SELECT count(*) FROM wms_agent.{table}_v022_backup"
            ).fetchone()[0] == 1

        conn.execute(migrations[21].down_path.read_text(encoding="utf-8"))
        assert conn.execute(
            """
            SELECT count(*) FROM pg_indexes
            WHERE schemaname = 'wms_agent' AND indexname = 'uq_s1_active_card_fingerprint'
            """
        ).fetchone()[0] == 0
        conn.execute(migrations[20].down_path.read_text(encoding="utf-8"))
        assert conn.execute(
            """
            SELECT count(*) FROM information_schema.columns
            WHERE table_schema = 'wms_agent' AND table_name = 'agent_s1_card_events'
              AND column_name = 'request_hash'
            """
        ).fetchone()[0] == 0
        assert conn.execute(
            "SELECT count(*) FROM wms_agent.agent_s1_card_events_request_hash_v020_backup"
        ).fetchone()[0] == 1

        for version in range(19, 12, -1):
            conn.execute(migrations[version].down_path.read_text(encoding="utf-8"))
            for table in S1_TABLES_BY_VERSION[version]:
                active = conn.execute(
                    "SELECT to_regclass(%s)", (f"wms_agent.{table}",)
                ).fetchone()[0]
                backup = conn.execute(
                    "SELECT to_regclass(%s)", (f"wms_agent.{table}_v{version:03d}_backup",)
                ).fetchone()[0]
                assert active is None
                assert backup is not None
                count = conn.execute(
                    f"SELECT count(*) FROM wms_agent.{table}_v{version:03d}_backup"
                ).fetchone()[0]
                assert count == 1

        conn.rollback()
        for table in S1_TABLES:
            assert conn.execute(
                "SELECT to_regclass(%s)", (f"wms_agent.{table}",)
            ).fetchone()[0] is not None
