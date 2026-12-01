-- 回滚 V015：卡片事件先备份再删除。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_card_events') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_card_events_v015_backup AS
            SELECT * FROM wms_agent.agent_s1_card_events;
        DROP INDEX IF EXISTS wms_agent.idx_s1_card_events_card_created;
        DROP TABLE wms_agent.agent_s1_card_events;
    END IF;
END $$;
