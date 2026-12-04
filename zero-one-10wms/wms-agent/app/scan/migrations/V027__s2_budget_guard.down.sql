-- V027 回滚：先备份再删表（与 V024/V025 同口径，回滚不静默丢数据）。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_budget_guard_v027_backup AS
SELECT * FROM wms_agent.agent_s2_budget_guard;

DROP TABLE IF EXISTS wms_agent.agent_s2_budget_guard;
