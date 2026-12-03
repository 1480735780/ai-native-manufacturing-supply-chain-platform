-- 回滚 V024：先备份再删除（与 V013 同口径），证据可恢复。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s2_snapshot_manifests') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_snapshot_manifests_v024_backup AS
            SELECT * FROM wms_agent.agent_s2_snapshot_manifests;
        DROP INDEX IF EXISTS wms_agent.idx_s2_manifest_recent;
        DROP TABLE wms_agent.agent_s2_snapshot_manifests;
    END IF;
END $$;
