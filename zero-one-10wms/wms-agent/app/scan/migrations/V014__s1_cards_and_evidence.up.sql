-- S1 卡片与冷热证据：卡片不物理引用快照，避免 D+7 清理阻塞；证据按 card_id + doc_id 去重。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_cards (
    card_id                TEXT         PRIMARY KEY,
    snapshot_id            TEXT         NOT NULL,
    snapshot_summary       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    warehouse              TEXT         NOT NULL,
    axis                   TEXT         NOT NULL,
    card_type              TEXT         NOT NULL,
    priority               TEXT,
    risk_level             TEXT,
    origin_role            TEXT,
    current_owner_role     TEXT,
    current_owner_user_id  TEXT,
    cus_code               TEXT,
    team_code              TEXT,
    fingerprint            TEXT         NOT NULL,
    state                  TEXT         NOT NULL,
    version                INTEGER      NOT NULL DEFAULT 1,
    evidence_checklist     JSONB,
    evidence_complete      BOOLEAN      NOT NULL DEFAULT FALSE,
    formula_trace          JSONB,
    plans                  JSONB,
    selected_plan_id       TEXT,
    data_source_badge      TEXT,
    escalate_at            TIMESTAMPTZ,
    fallback_at            TIMESTAMPTZ,
    claim_deadline_at      TIMESTAMPTZ,
    escalation_level       INTEGER      NOT NULL DEFAULT 0,
    timeout_fallback_action TEXT,
    cooldown_until         TIMESTAMPTZ,
    verify_due_at          TIMESTAMPTZ,
    verify_status          TEXT,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_s1_card_version_positive CHECK (version > 0),
    CONSTRAINT chk_s1_card_escalation_nonnegative CHECK (escalation_level >= 0)
);

CREATE INDEX IF NOT EXISTS idx_s1_cards_warehouse_state_created
    ON wms_agent.agent_s1_cards (warehouse, state, created_at);
CREATE INDEX IF NOT EXISTS idx_s1_cards_snapshot
    ON wms_agent.agent_s1_cards (snapshot_id);
CREATE INDEX IF NOT EXISTS idx_s1_cards_owner_state
    ON wms_agent.agent_s1_cards (current_owner_role, state);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_evidence_slices (
    card_id       TEXT        NOT NULL,
    doc_id        TEXT        NOT NULL,
    doc_kind      TEXT        NOT NULL,
    source_ref    TEXT,
    payload       JSONB       NOT NULL,
    content_hash  CHAR(64),
    captured_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_evidence_slices UNIQUE (card_id, doc_id)
);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_evidence_archive (
    card_id       TEXT        NOT NULL,
    doc_id        TEXT        NOT NULL,
    doc_kind      TEXT        NOT NULL,
    source_ref    TEXT,
    payload       JSONB       NOT NULL,
    content_hash  CHAR(64),
    captured_at   TIMESTAMPTZ  NOT NULL,
    archived_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_evidence_archive UNIQUE (card_id, doc_id)
);

CREATE INDEX IF NOT EXISTS idx_s1_evidence_archive_archived_at
    ON wms_agent.agent_s1_evidence_archive (archived_at);
