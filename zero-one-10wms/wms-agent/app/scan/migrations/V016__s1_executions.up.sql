-- S1 Saga 执行与步骤：活动执行按卡片互斥，终态执行允许保留历史。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_executions (
    execution_id           TEXT         PRIMARY KEY,
    card_id                TEXT         NOT NULL REFERENCES wms_agent.agent_s1_cards (card_id),
    action_code            TEXT         NOT NULL,
    plan_id                TEXT,
    trigger_channel        TEXT         NOT NULL,
    execution_mode         TEXT         NOT NULL,
    approver_user_id       TEXT,
    approver_role          TEXT,
    approval_snapshot_hash CHAR(64),
    target_scope_hash      CHAR(64)     NOT NULL,
    status                 TEXT         NOT NULL,
    undoable_until         TIMESTAMPTZ,
    hard_rule_report       JSONB        NOT NULL,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_s1_execution_status CHECK (
        status IN ('RUNNING', 'SUCCEEDED', 'PARTIAL_FAILED', 'COMPENSATING', 'COMPENSATED', 'UNDONE', 'FAILED_FINAL')
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_s1_active_exec_per_card
    ON wms_agent.agent_s1_executions (card_id)
    WHERE status IN ('RUNNING', 'PARTIAL_FAILED', 'COMPENSATING');

CREATE INDEX IF NOT EXISTS idx_s1_executions_card_created
    ON wms_agent.agent_s1_executions (card_id, created_at);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_execution_steps (
    execution_id      TEXT        NOT NULL REFERENCES wms_agent.agent_s1_executions (execution_id),
    step_seq          INTEGER     NOT NULL,
    action_code       TEXT        NOT NULL,
    status            TEXT        NOT NULL DEFAULT 'PENDING',
    idempotency_key   TEXT        NOT NULL,
    request_hash      CHAR(64),
    response_snapshot JSONB,
    error_code        TEXT,
    error_message     TEXT,
    started_at        TIMESTAMPTZ,
    completed_at      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_execution_steps UNIQUE (execution_id, step_seq),
    CONSTRAINT chk_s1_execution_step_seq_positive CHECK (step_seq > 0)
);
