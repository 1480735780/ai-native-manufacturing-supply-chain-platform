-- S2 提案 / 修订 / 会签（设计文档 v2.2 §2.0 槽位 V025）。
--
-- 依据：PRD v1.1 §10（2026-12-01 冻结）+ `harness/plans/s2-v025-signoff-sheet.md`（2026-12-03 已签）。
-- 已签口径在本文件里的落点：
--   * Q1 组合哈希：签名行的 precondition_hash = sha256(canonical({base, target}))，
--     revisions.base_precondition_hash 仍只表示 base 单侧，两者语义不同，勿混用；
--   * Q2 审批序号：approval_seq_next 每提案从 1 起，由 proposal_store.sign() 在签章事务内锁行递增；
--   * Q6 防风暴：uq_s2_proposal_dedup 是**部分唯一索引**，只覆盖活跃态，
--     终态（REJECTED / VETOED / STALE / EXPIRED …）之后同一 dedup_key 可再次提案；
--   * Q4 manifest_id 可空，但 live 放行必须非空（应用层门禁，见 proposals.assert_live_ready）。
--
-- 只写审计面 wms_agent：业务真相仍在 MySQL zo_wms（ADR-005，Python 不直连业务库）。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposals (
    proposal_id        TEXT        PRIMARY KEY,
    warehouse          TEXT        NOT NULL,
    scenario           TEXT        NOT NULL,
    action_code        TEXT        NOT NULL,
    state              TEXT        NOT NULL,
    current_revision   INTEGER     NOT NULL DEFAULT 1,
    selected_option_id TEXT,
    selected_revision  INTEGER,
    owner_role         TEXT        NOT NULL,
    owner_actor_id     TEXT,
    required_signoffs  JSONB       NOT NULL DEFAULT '[]'::jsonb,
    veto_roles         JSONB       NOT NULL DEFAULT '[]'::jsonb,
    decision_unit_ids  JSONB       NOT NULL,
    dedup_key          TEXT        NOT NULL,
    snapshot_token     TEXT        NOT NULL,
    manifest_id        TEXT,
    config_hash        CHAR(64)    NOT NULL,
    approval_seq_next  BIGINT      NOT NULL DEFAULT 1,
    expires_at         TIMESTAMPTZ,
    version            INTEGER     NOT NULL DEFAULT 1,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_s2_proposal_scenario CHECK (scenario IN ('B', 'C')),
    CONSTRAINT chk_s2_proposal_state CHECK (state IN (
        'PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'VETOED', 'EXPIRED',
        'EXECUTING', 'EXECUTED', 'PARTIALLY_EXECUTED', 'FAILED', 'STALE')),
    CONSTRAINT chk_s2_proposal_action CHECK (action_code IN (
        'SPECIAL_ACCEPT', 'REJECT_RETURN', 'SUBOPTIMAL_ZONE_PUTAWAY',
        'SPLIT_PUTAWAY', 'MIXED_ZONE_PUTAWAY', 'RELOCATE_THEN_PUTAWAY')),
    CONSTRAINT chk_s2_proposal_units_array CHECK (jsonb_typeof(decision_unit_ids) = 'array'),
    CONSTRAINT chk_s2_proposal_signoffs_array CHECK (
        jsonb_typeof(required_signoffs) = 'array' AND jsonb_typeof(veto_roles) = 'array'),
    CONSTRAINT chk_s2_proposal_config_hash CHECK (config_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_s2_proposal_key_len CHECK (
        char_length(proposal_id) <= 64
        AND (selected_option_id IS NULL OR char_length(selected_option_id) <= 64)),
    CONSTRAINT chk_s2_proposal_selected CHECK (
        (selected_option_id IS NULL) = (state IN ('PENDING_APPROVAL', 'REJECTED', 'VETOED', 'EXPIRED'))),
    CONSTRAINT chk_s2_proposal_approval_seq_next CHECK (approval_seq_next >= 1)
);

-- Q6：只约束活跃态。终态之后同一 dedup_key 可重新提案（5 分钟桶失效后）。
CREATE UNIQUE INDEX IF NOT EXISTS uq_s2_proposal_dedup
    ON wms_agent.agent_s2_proposals (warehouse, scenario, action_code, dedup_key)
    WHERE state IN ('PENDING_APPROVAL', 'APPROVED', 'EXECUTING');

CREATE INDEX IF NOT EXISTS idx_s2_proposal_state
    ON wms_agent.agent_s2_proposals (warehouse, scenario, state, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_s2_proposal_expires
    ON wms_agent.agent_s2_proposals (expires_at) WHERE state = 'PENDING_APPROVAL';

-- 表 2 · 修订（追加写：应用层禁止 UPDATE / DELETE 既有修订）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_revisions (
    proposal_id            TEXT        NOT NULL
        REFERENCES wms_agent.agent_s2_proposals (proposal_id) ON DELETE CASCADE,
    revision               INTEGER     NOT NULL,
    options                JSONB       NOT NULL,
    option_count           INTEGER     NOT NULL,
    fallback_plan          JSONB       NOT NULL,
    base_preconditions     JSONB       NOT NULL,
    base_precondition_hash CHAR(64)    NOT NULL,
    evidence_items         JSONB       NOT NULL DEFAULT '[]'::jsonb,
    rule_hits              JSONB       NOT NULL DEFAULT '[]'::jsonb,
    rationale              TEXT,
    candidate_set_hash     CHAR(64)    NOT NULL,
    config_hash            CHAR(64)    NOT NULL,
    created_by             TEXT        NOT NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (proposal_id, revision),
    CONSTRAINT chk_s2_rev_option_count CHECK (option_count BETWEEN 1 AND 3),
    CONSTRAINT chk_s2_rev_options_array CHECK (jsonb_typeof(options) = 'array'),
    CONSTRAINT chk_s2_rev_arrays CHECK (
        jsonb_typeof(evidence_items) = 'array' AND jsonb_typeof(rule_hits) = 'array'),
    CONSTRAINT chk_s2_rev_hashes CHECK (
        base_precondition_hash ~ '^[0-9a-f]{64}$'
        AND candidate_set_hash ~ '^[0-9a-f]{64}$'
        AND config_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX IF NOT EXISTS idx_s2_rev_proposal
    ON wms_agent.agent_s2_proposal_revisions (proposal_id, revision DESC);

-- 表 3 · 签章（审批 / 会签 / 否决 / 仲裁；追加写）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_signatures (
    signature_id      TEXT        PRIMARY KEY,
    proposal_id       TEXT        NOT NULL,
    revision          INTEGER     NOT NULL,
    option_id         TEXT,
    precondition_hash CHAR(64),
    kind              TEXT        NOT NULL,
    role              TEXT        NOT NULL,
    actor_id          TEXT        NOT NULL,
    reason_code       TEXT,
    reason_detail     TEXT,
    approval_seq      BIGINT      NOT NULL,
    superseded_at     TIMESTAMPTZ,
    grant_jti         TEXT,
    signed_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_s2_sig_revision FOREIGN KEY (proposal_id, revision)
        REFERENCES wms_agent.agent_s2_proposal_revisions (proposal_id, revision) ON DELETE CASCADE,
    CONSTRAINT uq_s2_sig_seq UNIQUE (proposal_id, approval_seq),
    CONSTRAINT uq_s2_sig_idempotency UNIQUE (proposal_id, revision, kind, role, actor_id),
    CONSTRAINT chk_s2_sig_kind CHECK (kind IN (
        'APPROVE_AS_IS', 'APPROVE_MODIFIED', 'REJECT', 'VETO', 'SIGN_OFF', 'ARBITRATE')),
    CONSTRAINT chk_s2_sig_option CHECK (
        (kind IN ('APPROVE_AS_IS', 'APPROVE_MODIFIED')) = (option_id IS NOT NULL)),
    CONSTRAINT chk_s2_sig_reason CHECK (
        (kind IN ('REJECT', 'VETO')) = (reason_code IS NOT NULL)),
    CONSTRAINT chk_s2_sig_hash CHECK (
        precondition_hash IS NULL OR precondition_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_s2_sig_key_len CHECK (
        char_length(proposal_id) <= 64 AND char_length(actor_id) <= 64
        AND (option_id IS NULL OR char_length(option_id) <= 64))
);

CREATE INDEX IF NOT EXISTS idx_s2_sig_proposal
    ON wms_agent.agent_s2_proposal_signatures (proposal_id, signed_at DESC);

-- 同一提案任一时刻只允许一个「生效审批」；历史审批保留但被 superseded
CREATE UNIQUE INDEX IF NOT EXISTS uq_s2_sig_effective_approval
    ON wms_agent.agent_s2_proposal_signatures (proposal_id)
    WHERE kind IN ('APPROVE_AS_IS', 'APPROVE_MODIFIED') AND superseded_at IS NULL;

-- 落地核对：三张表都在、部分唯一索引都在时返回三行 TRUE
SELECT
    to_regclass('wms_agent.agent_s2_proposals') IS NOT NULL AS proposals_ready,
    to_regclass('wms_agent.agent_s2_proposal_revisions') IS NOT NULL AS revisions_ready,
    to_regclass('wms_agent.agent_s2_proposal_signatures') IS NOT NULL AS signatures_ready,
    EXISTS (
        SELECT 1 FROM pg_indexes
        WHERE schemaname = 'wms_agent' AND indexname = 'uq_s2_proposal_dedup'
    ) AS dedup_partial_index_ready;
