-- 回滚 V013：先备份，再删除租约与快照表。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_tick_leases') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_tick_leases_v013_backup AS
            SELECT * FROM wms_agent.agent_s1_tick_leases;
        DROP TABLE wms_agent.agent_s1_tick_leases;
    END IF;

    IF to_regclass('wms_agent.agent_s1_snapshots') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_snapshots_v013_backup AS
            SELECT * FROM wms_agent.agent_s1_snapshots;
        DROP INDEX IF EXISTS wms_agent.idx_s1_snapshots_expires_at;
        DROP TABLE wms_agent.agent_s1_snapshots;
    END IF;
END $$;
