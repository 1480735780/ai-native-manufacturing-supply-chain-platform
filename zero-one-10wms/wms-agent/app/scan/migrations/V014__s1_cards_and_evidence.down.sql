-- 回滚 V014：证据归档、热证据切片、卡片依次备份后删除。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_evidence_archive') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_evidence_archive_v014_backup AS
            SELECT * FROM wms_agent.agent_s1_evidence_archive;
        DROP INDEX IF EXISTS wms_agent.idx_s1_evidence_archive_archived_at;
        DROP TABLE wms_agent.agent_s1_evidence_archive;
    END IF;

    IF to_regclass('wms_agent.agent_s1_evidence_slices') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_evidence_slices_v014_backup AS
            SELECT * FROM wms_agent.agent_s1_evidence_slices;
        DROP TABLE wms_agent.agent_s1_evidence_slices;
    END IF;

    IF to_regclass('wms_agent.agent_s1_cards') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_cards_v014_backup AS
            SELECT * FROM wms_agent.agent_s1_cards;
        DROP INDEX IF EXISTS wms_agent.idx_s1_cards_warehouse_state_created;
        DROP INDEX IF EXISTS wms_agent.idx_s1_cards_snapshot;
        DROP INDEX IF EXISTS wms_agent.idx_s1_cards_owner_state;
        DROP TABLE wms_agent.agent_s1_cards;
    END IF;
END $$;
