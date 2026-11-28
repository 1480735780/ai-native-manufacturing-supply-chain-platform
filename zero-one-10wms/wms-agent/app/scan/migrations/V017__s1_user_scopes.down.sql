-- 回滚 V017：班组与货主范围分别备份后删除。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_user_team_scope') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_user_team_scope_v017_backup AS
            SELECT * FROM wms_agent.agent_user_team_scope;
        DROP TABLE wms_agent.agent_user_team_scope;
    END IF;

    IF to_regclass('wms_agent.agent_user_customer_scope') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_user_customer_scope_v017_backup AS
            SELECT * FROM wms_agent.agent_user_customer_scope;
        DROP TABLE wms_agent.agent_user_customer_scope;
    END IF;
END $$;
