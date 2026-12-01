-- S1 用户数据范围：货主按角色隔离，班组范围可带库区列表；唯一键防止重复授权。
CREATE TABLE IF NOT EXISTS wms_agent.agent_user_customer_scope (
    scope_id       BIGSERIAL   PRIMARY KEY,
    user_id        TEXT        NOT NULL,
    warehouse      TEXT        NOT NULL,
    role_code      TEXT        NOT NULL,
    cus_code       TEXT        NOT NULL,
    effective_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    effective_to   TIMESTAMPTZ,
    revoked_at     TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_user_customer_scope UNIQUE (user_id, warehouse, role_code, cus_code)
);

CREATE TABLE IF NOT EXISTS wms_agent.agent_user_team_scope (
    team_scope_id  BIGSERIAL   PRIMARY KEY,
    user_id        TEXT        NOT NULL,
    warehouse      TEXT        NOT NULL,
    team_code      TEXT        NOT NULL,
    bin_areas      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    effective_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    effective_to   TIMESTAMPTZ,
    revoked_at     TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s1_user_team_scope UNIQUE (user_id, warehouse, team_code)
);
