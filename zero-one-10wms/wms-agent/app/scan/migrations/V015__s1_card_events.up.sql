-- S1 卡片事件：同一卡片的同一幂等令牌只能落一次，事件表保留完整状态迁移审计。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_card_events (
    event_id           BIGSERIAL   PRIMARY KEY,
    card_id            TEXT        NOT NULL REFERENCES wms_agent.agent_s1_cards (card_id),
    from_state         TEXT,
    to_state           TEXT        NOT NULL,
    actor_type         TEXT        NOT NULL,
    actor_user_id      TEXT,
    actor_role         TEXT,
    idempotency_token  TEXT        NOT NULL,
    reject_category    TEXT,
    site_causes        JSONB,
    note               TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_card_event_idempotency UNIQUE (card_id, idempotency_token)
);

CREATE INDEX IF NOT EXISTS idx_s1_card_events_card_created
    ON wms_agent.agent_s1_card_events (card_id, created_at);
