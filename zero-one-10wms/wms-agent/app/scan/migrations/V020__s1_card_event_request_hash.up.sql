-- 状态机幂等重放需要区分“同一请求”与“同一 token 的不同请求”。
ALTER TABLE wms_agent.agent_s1_card_events
    ADD COLUMN IF NOT EXISTS request_hash CHAR(64);
