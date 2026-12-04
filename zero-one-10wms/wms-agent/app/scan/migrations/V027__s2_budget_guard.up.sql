-- S2 灰区预算三级熔断（设计文档 v2.2 槽位 V027；规则来源 PRD v1.1 §11，2026-12-01 冻结）。
--
-- 冻结口径（PRD §11）：
--   * 预算口径 = 场景 × 仓 × 自然日，另设全局月度上限；
--   * Token 预算三级熔断：80% 告警；95% 优先降级场景 C、保场景 B；100% 全量切入 DEGRADED_RULE_ONLY；
--   * 耗尽时已生成且未过期的 Proposal 保留有效，排队请求转规则兜底（本表只记预算状态，不存 Proposal）。
--
-- 设计取舍：
--   * 一行 = 一个预算桶（场景日 / 全局月），`state` 由消费时按存量 + 增量原子推进；
--   * `version` 供调用方做乐观并发（本月只读端点不写，写入方是后续的 tick / 提案预算结算）；
--   * 全局月桶用 `warehouse = '*'`、`scenario = ''`，避免 NULL 参与唯一键（PG 里 NULL 不相等，会让重复桶共存）。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_budget_guard (
    guard_id     TEXT        PRIMARY KEY,
    scope_kind   TEXT        NOT NULL,
    warehouse    TEXT        NOT NULL,
    scenario     TEXT        NOT NULL DEFAULT '',
    period_key   TEXT        NOT NULL,
    token_limit  BIGINT      NOT NULL,
    tokens_used  BIGINT      NOT NULL DEFAULT 0,
    state        TEXT        NOT NULL DEFAULT 'NORMAL',
    version      BIGINT      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s2_budget_scope UNIQUE (scope_kind, warehouse, scenario, period_key),
    CONSTRAINT chk_s2_budget_scope_kind CHECK (scope_kind IN ('SCENARIO_DAY', 'GLOBAL_MONTH')),
    CONSTRAINT chk_s2_budget_scenario CHECK (
        (scope_kind = 'SCENARIO_DAY' AND scenario IN ('B', 'C'))
        OR (scope_kind = 'GLOBAL_MONTH' AND scenario = '')
    ),
    CONSTRAINT chk_s2_budget_period CHECK (period_key ~ '^[0-9]{4}-[0-9]{2}(-[0-9]{2})?$'),
    CONSTRAINT chk_s2_budget_limit CHECK (token_limit > 0),
    CONSTRAINT chk_s2_budget_used CHECK (tokens_used >= 0),
    CONSTRAINT chk_s2_budget_state CHECK (state IN ('NORMAL', 'WARN', 'DEGRADE_C', 'DEGRADED_RULE_ONLY'))
);

CREATE INDEX IF NOT EXISTS idx_s2_budget_period
    ON wms_agent.agent_s2_budget_guard (scope_kind, period_key, state);

SELECT count(*) AS columns_total,
       SUM(CASE WHEN constraint_type = 'u' THEN 1 ELSE 0 END) AS unique_constraints,
       SUM(CASE WHEN constraint_type = 'c' THEN 1 ELSE 0 END) AS check_constraints
FROM information_schema.columns c
         JOIN information_schema.table_constraints tc
              ON tc.table_schema = c.table_schema AND tc.table_name = c.table_name
WHERE c.table_schema = 'wms_agent'
  AND c.table_name = 'agent_s2_budget_guard'
GROUP BY c.table_name;
