-- S2 证据 Manifest（设计文档 v2.2 §2.0「证据 Manifest」，槽位 V024）。
-- 一拍一条：把「这一拍用了哪些输入」钉成可复核的一行。
-- 只写审计面 wms_agent：
--   * 不持有业务库存真相（库存余额与流水唯一归 S1 M2 / MySQL zo_wms）；
--   * source_refs 只登记引用（kind + ref + sha256），不存业务明细，Python 侧不直连 MySQL（ADR-005）；
--   * index_hash 是 source_refs 的规范化 sha256（与顺序无关），复核时重算比对，改一个字节即检出；
--   * manifest_id 由 (warehouse, scenario, tick_at) 确定性派生，同拍重放内容一致即幂等。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_snapshot_manifests (
    manifest_id     TEXT        PRIMARY KEY,
    warehouse       TEXT        NOT NULL,
    scenario        TEXT        NOT NULL,
    tick_at         TIMESTAMPTZ NOT NULL,
    policy_version  TEXT        NOT NULL,
    policy_hash     CHAR(64)    NOT NULL,
    source_refs     JSONB       NOT NULL,
    source_count    INTEGER     NOT NULL,
    index_hash      CHAR(64)    NOT NULL,
    captured_by     TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s2_manifest_warehouse_scenario_tick UNIQUE (warehouse, scenario, tick_at),
    CONSTRAINT chk_s2_manifest_scenario CHECK (scenario IN ('A1', 'B')),
    CONSTRAINT chk_s2_manifest_source_refs_array CHECK (jsonb_typeof(source_refs) = 'array'),
    CONSTRAINT chk_s2_manifest_source_count_nonnegative CHECK (source_count >= 0),
    CONSTRAINT chk_s2_manifest_policy_hash_hex CHECK (policy_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_s2_manifest_index_hash_hex CHECK (index_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX IF NOT EXISTS idx_s2_manifest_recent
    ON wms_agent.agent_s2_snapshot_manifests (warehouse, scenario, tick_at DESC);
