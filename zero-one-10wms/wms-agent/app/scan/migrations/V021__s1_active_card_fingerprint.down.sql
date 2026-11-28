-- 回滚 V021：仅删除去重索引，不删除卡片或审计数据。
DROP INDEX IF EXISTS wms_agent.uq_s1_active_card_fingerprint;
