-- S1 运行熔断、对照组/任务级回测样本与 12 项 KPI 日聚合。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_runtime_guard (
    warehouse                   TEXT        PRIMARY KEY,
    degraded                    BOOLEAN     NOT NULL DEFAULT FALSE,
    degrade_reason              TEXT,
    alert_rate_threshold        INTEGER     NOT NULL DEFAULT 30,
    queue_backlog_threshold     INTEGER     NOT NULL DEFAULT 100,
    recover_rate_threshold      INTEGER     NOT NULL DEFAULT 10,
    recover_backlog_threshold   INTEGER     NOT NULL DEFAULT 30,
    recover_hold_minutes        INTEGER     NOT NULL DEFAULT 10,
    degraded_at                 TIMESTAMPTZ,
    recovered_at                TIMESTAMPTZ,
    updated_at                  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_verify_samples (
    sample_id          BIGSERIAL   PRIMARY KEY,
    warehouse          TEXT        NOT NULL,
    cohort_key         TEXT        NOT NULL,
    source_ref_id      TEXT        NOT NULL,
    axis               TEXT        NOT NULL,
    rule_type          TEXT        NOT NULL,
    stage              TEXT        NOT NULL,
    shift              TEXT        NOT NULL,
    complexity_bucket  TEXT        NOT NULL,
    load_band          TEXT        NOT NULL,
    policy_version     TEXT        NOT NULL,
    intervened         BOOLEAN     NOT NULL,
    recovered_20m      BOOLEAN,
    observed_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    attributes         JSONB,
    CONSTRAINT uq_s1_verify_samples UNIQUE (warehouse, cohort_key, source_ref_id)
);

CREATE INDEX IF NOT EXISTS idx_s1_verify_samples_cohort
    ON wms_agent.agent_s1_verify_samples (warehouse, cohort_key, observed_at);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_backtest_samples (
    sample_id               BIGSERIAL     PRIMARY KEY,
    warehouse               TEXT          NOT NULL,
    entity_type             TEXT          NOT NULL,
    entity_id               TEXT          NOT NULL,
    stage                   TEXT          NOT NULL,
    attempt_seq             INTEGER       NOT NULL,
    wave_id                 TEXT,
    complexity_bucket       TEXT          NOT NULL,
    predicted_duration_sec  NUMERIC(12,3),
    actual_duration_sec     NUMERIC(12,3),
    is_peak_day             BOOLEAN       NOT NULL DEFAULT FALSE,
    model_version           TEXT,
    policy_hash             TEXT,
    start_source            TEXT          NOT NULL,
    occurred_at             TIMESTAMPTZ   NOT NULL,
    created_at              TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_backtest_samples UNIQUE (warehouse, entity_type, entity_id, stage, attempt_seq),
    CONSTRAINT chk_s1_backtest_attempt_positive CHECK (attempt_seq > 0),
    CONSTRAINT chk_s1_backtest_duration_nonnegative CHECK (
        (predicted_duration_sec IS NULL OR predicted_duration_sec >= 0)
        AND (actual_duration_sec IS NULL OR actual_duration_sec >= 0)
    ),
    CONSTRAINT chk_s1_backtest_actual_requires_explicit_scan CHECK (
        actual_duration_sec IS NULL OR start_source = 'EXPLICIT_SCAN'
    )
);

CREATE INDEX IF NOT EXISTS idx_s1_backtest_samples_bucket
    ON wms_agent.agent_s1_backtest_samples (warehouse, complexity_bucket, occurred_at);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_metric_daily (
    metric_date  DATE        NOT NULL,
    warehouse    TEXT        NOT NULL,
    timezone     TEXT        NOT NULL DEFAULT 'Asia/Shanghai',
    metrics      JSONB       NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_s1_metric_daily PRIMARY KEY (metric_date, warehouse),
    CONSTRAINT chk_s1_metric_daily_kpis CHECK (metrics ?& ARRAY[
        'soft_heartbeat_fp_rate',
        'decision_adoption_rate',
        'cooldown_repeat_rate',
        'p0_mtta_sec',
        'p0_mttr_sec',
        'net_heal_rate',
        'damping_and_oscillation',
        'r3_timeout_fallback_ratio',
        'verify_fail_ratio',
        'reservation_pair',
        'expiry_health',
        'penalty_per_10k_orders'
    ])
);

CREATE INDEX IF NOT EXISTS idx_s1_metric_daily_warehouse_date
    ON wms_agent.agent_s1_metric_daily (warehouse, metric_date);
