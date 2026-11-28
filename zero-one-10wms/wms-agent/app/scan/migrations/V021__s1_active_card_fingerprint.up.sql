-- 同一仓库同一活动异常只允许一张卡；结案后复发可重新建卡。
CREATE UNIQUE INDEX IF NOT EXISTS uq_s1_active_card_fingerprint
    ON wms_agent.agent_s1_cards (warehouse, fingerprint)
    WHERE state NOT IN ('CLOSED_EXITED', 'CLOSED_MANUAL', 'CLOSED_CLEARED', 'CLOSED_HEALED');
