-- 回滚 V016：先删步骤再删执行主表，删除前均整表备份。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_execution_steps') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_execution_steps_v016_backup AS
            SELECT * FROM wms_agent.agent_s1_execution_steps;
        DROP TABLE wms_agent.agent_s1_execution_steps;
    END IF;

    IF to_regclass('wms_agent.agent_s1_executions') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_executions_v016_backup AS
            SELECT * FROM wms_agent.agent_s1_executions;
        DROP INDEX IF EXISTS wms_agent.uq_s1_active_exec_per_card;
        DROP INDEX IF EXISTS wms_agent.idx_s1_executions_card_created;
        DROP TABLE wms_agent.agent_s1_executions;
    END IF;
END $$;
