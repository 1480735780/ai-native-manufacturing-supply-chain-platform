-- S1 能力开关与切换审计：live 必须已 ready，审计保留前后态和退出证据哈希。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_capability_switches (
    warehouse             TEXT        NOT NULL,
    capability_key        TEXT        NOT NULL,
    maturity_stage        TEXT        NOT NULL DEFAULT 'cold_start',
    execution_mode        TEXT        NOT NULL DEFAULT 'disabled',
    heartbeat_granularity TEXT        NOT NULL DEFAULT 'na',
    version               INTEGER     NOT NULL DEFAULT 1,
    exit_evidence         JSONB,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_s1_capability_switches PRIMARY KEY (warehouse, capability_key),
    CONSTRAINT chk_s1_capability_maturity CHECK (maturity_stage IN ('cold_start', 'shadow', 'ready')),
    CONSTRAINT chk_s1_capability_execution_mode CHECK (execution_mode IN ('disabled', 'dry_run', 'live')),
    CONSTRAINT chk_s1_capability_heartbeat CHECK (heartbeat_granularity IN ('na', 'person_zone_soft', 'workstation_hard')),
    CONSTRAINT chk_s1_capability_version_positive CHECK (version > 0),
    CONSTRAINT chk_s1_live_requires_ready CHECK (execution_mode <> 'live' OR maturity_stage = 'ready')
);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_capability_switch_audits (
    audit_id            BIGSERIAL   PRIMARY KEY,
    warehouse           TEXT        NOT NULL,
    capability_key      TEXT        NOT NULL,
    before_state        JSONB,
    after_state         JSONB       NOT NULL,
    operator_type       TEXT        NOT NULL,
    operator_user_id    TEXT,
    operator_role       TEXT,
    exit_evidence_hash  CHAR(64),
    reason              TEXT,
    changed_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_s1_capability_switch_audits_key
    ON wms_agent.agent_s1_capability_switch_audits (warehouse, capability_key, changed_at);
