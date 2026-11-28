-- 回滚 V020：先备份事件 ID 与请求哈希，再删除列。
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'wms_agent'
          AND table_name = 'agent_s1_card_events'
          AND column_name = 'request_hash'
    ) THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_card_events_request_hash_v020_backup AS
            SELECT event_id, card_id, idempotency_token, request_hash
            FROM wms_agent.agent_s1_card_events;
        ALTER TABLE wms_agent.agent_s1_card_events DROP COLUMN request_hash;
    END IF;
END $$;
