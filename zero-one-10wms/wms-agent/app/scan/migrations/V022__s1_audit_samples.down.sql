-- 回滚 V022：先备份抽检结果（审计留痕），再按依赖逆序删除。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_audit_samples_v022_backup AS
SELECT * FROM wms_agent.agent_s1_audit_samples;

CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_audit_batches_v022_backup AS
SELECT * FROM wms_agent.agent_s1_audit_batches;

DROP INDEX IF EXISTS wms_agent.idx_s1_audit_samples_observed;
DROP INDEX IF EXISTS wms_agent.idx_s1_audit_samples_batch;
DROP TABLE IF EXISTS wms_agent.agent_s1_audit_samples;
DROP TABLE IF EXISTS wms_agent.agent_s1_audit_batches;
