-- 回滚 V018：日指标、回测、验证样本、熔断状态依次备份后删除。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s1_metric_daily') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_metric_daily_v018_backup AS
            SELECT * FROM wms_agent.agent_s1_metric_daily;
        DROP INDEX IF EXISTS wms_agent.idx_s1_metric_daily_warehouse_date;
        DROP TABLE wms_agent.agent_s1_metric_daily;
    END IF;

    IF to_regclass('wms_agent.agent_s1_backtest_samples') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_backtest_samples_v018_backup AS
            SELECT * FROM wms_agent.agent_s1_backtest_samples;
        DROP INDEX IF EXISTS wms_agent.idx_s1_backtest_samples_bucket;
        DROP TABLE wms_agent.agent_s1_backtest_samples;
    END IF;

    IF to_regclass('wms_agent.agent_s1_verify_samples') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_verify_samples_v018_backup AS
            SELECT * FROM wms_agent.agent_s1_verify_samples;
        DROP INDEX IF EXISTS wms_agent.idx_s1_verify_samples_cohort;
        DROP TABLE wms_agent.agent_s1_verify_samples;
    END IF;

    IF to_regclass('wms_agent.agent_s1_runtime_guard') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_runtime_guard_v018_backup AS
            SELECT * FROM wms_agent.agent_s1_runtime_guard;
        DROP TABLE wms_agent.agent_s1_runtime_guard;
    END IF;
END $$;
