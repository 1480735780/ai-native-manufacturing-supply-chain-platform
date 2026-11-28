-- 回滚 V019：切换审计与能力开关分别备份后删除。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_capability_switch_audits') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_capability_switch_audits_v019_backup AS
            SELECT * FROM wms_agent.agent_s1_capability_switch_audits;
        DROP INDEX IF EXISTS wms_agent.idx_s1_capability_switch_audits_key;
        DROP TABLE wms_agent.agent_s1_capability_switch_audits;
    END IF;

    IF to_regclass('wms_agent.agent_s1_capability_switches') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_capability_switches_v019_backup AS
            SELECT * FROM wms_agent.agent_s1_capability_switches;
        DROP TABLE wms_agent.agent_s1_capability_switches;
    END IF;
END $$;
