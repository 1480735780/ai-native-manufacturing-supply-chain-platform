-- S1 TBD-3 抽检协议：抽检批次 + 抽检样本（双人复核 + 仲裁）。
-- 只落入 wms_agent 审计面，不触碰业务库存表；生产验收证据必须来自真实业务抽样，
-- DEV_FIXTURE 批次需在 attributes.fixture=true 上显式标注。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_audit_batches (
    batch_id       TEXT         PRIMARY KEY,
    warehouse      TEXT         NOT NULL,
    policy_version TEXT         NOT NULL,
    sample_target  INTEGER      NOT NULL,
    seed           BIGINT       NOT NULL,
    channel_floor  NUMERIC(4,3) NOT NULL DEFAULT 0.400,
    created_by     TEXT,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    attributes     JSONB,
    CONSTRAINT chk_s1_audit_batch_target_positive CHECK (sample_target > 0),
    CONSTRAINT chk_s1_audit_batch_floor_range CHECK (channel_floor > 0 AND channel_floor <= 1)
);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_audit_samples (
    sample_id        BIGSERIAL   PRIMARY KEY,
    batch_id         TEXT        NOT NULL REFERENCES wms_agent.agent_s1_audit_batches (batch_id) ON DELETE CASCADE,
    warehouse        TEXT        NOT NULL,
    stratum          TEXT        NOT NULL,
    channel          TEXT        NOT NULL,
    channel_source   TEXT        NOT NULL,
    entity_key       TEXT        NOT NULL,
    card_type        TEXT,
    predicted_level  TEXT        NOT NULL,
    is_high_gate     BOOLEAN     NOT NULL DEFAULT FALSE,
    severity         TEXT        NOT NULL DEFAULT 'NORMAL',
    observed_at      TIMESTAMPTZ NOT NULL,
    reviewer_a       TEXT,
    reviewer_a_level TEXT,
    reviewer_a_at    TIMESTAMPTZ,
    reviewer_b       TEXT,
    reviewer_b_level TEXT,
    reviewer_b_at    TIMESTAMPTZ,
    reviewer_c       TEXT,
    reviewer_c_level TEXT,
    reviewer_c_at    TIMESTAMPTZ,
    consensus_level  TEXT,
    verdict          TEXT        NOT NULL DEFAULT 'PENDING',
    attributes       JSONB,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_audit_sample UNIQUE (batch_id, entity_key),
    CONSTRAINT chk_s1_audit_predicted_level CHECK (
        predicted_level IN ('high', 'medium', 'low', 'unknown')
    ),
    CONSTRAINT chk_s1_audit_consensus_level CHECK (
        consensus_level IS NULL OR consensus_level IN ('high', 'medium', 'low', 'unknown')
    ),
    CONSTRAINT chk_s1_audit_verdict CHECK (
        verdict IN ('PENDING', 'MATCH', 'MISMATCH', 'CONFLICT', 'ADJUDICATED')
    ),
    CONSTRAINT chk_s1_audit_severity CHECK (severity IN ('NORMAL', 'HIGH_GATE', 'SEVERE_PROTECTION')),
    CONSTRAINT chk_s1_audit_reviewers_differ CHECK (
        reviewer_a IS NULL OR reviewer_b IS NULL OR reviewer_a <> reviewer_b
    )
);

CREATE INDEX IF NOT EXISTS idx_s1_audit_samples_batch
    ON wms_agent.agent_s1_audit_samples (warehouse, batch_id, verdict);

CREATE INDEX IF NOT EXISTS idx_s1_audit_samples_observed
    ON wms_agent.agent_s1_audit_samples (warehouse, observed_at);
