-- S1 快照与节拍租约：快照热存 7 天，租约用 fencing_token 防止旧 worker 覆盖新 worker。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_snapshots (
    snapshot_id        TEXT         PRIMARY KEY,
    warehouse          TEXT         NOT NULL,
    tick_at            TIMESTAMPTZ  NOT NULL,
    wip_payload        JSONB,
    operator_rates     JSONB,
    in_flight_tasks    JSONB,
    slow_budget_hours  JSONB,
    policy_version     TEXT         NOT NULL,
    policy_hash        CHAR(64)     NOT NULL,
    policy_snapshot    JSONB        NOT NULL,
    capability_snapshot JSONB       NOT NULL,
    expires_at         TIMESTAMPTZ  NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_snapshot_warehouse_tick UNIQUE (warehouse, tick_at)
);

CREATE INDEX IF NOT EXISTS idx_s1_snapshots_expires_at
    ON wms_agent.agent_s1_snapshots (expires_at);

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_tick_leases (
    warehouse      TEXT        PRIMARY KEY,
    lease_owner    TEXT,
    fencing_token  BIGINT      NOT NULL DEFAULT 0,
    lease_until    TIMESTAMPTZ,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_s1_tick_lease_fencing_nonnegative CHECK (fencing_token >= 0)
);
