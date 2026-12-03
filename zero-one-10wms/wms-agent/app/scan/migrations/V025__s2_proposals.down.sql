-- 回滚 V025：先备份再删除（与 V013 / V024 同口径），提案与签章可恢复。
-- 顺序：先删签章、再删修订、最后删提案（外键为 CASCADE，显式顺序更易复核）。
DO $$
BEGIN
    IF to_regclass('wms_agent.agent_s2_proposal_signatures') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_signatures_v025_backup AS
            SELECT * FROM wms_agent.agent_s2_proposal_signatures;
        DROP INDEX IF EXISTS wms_agent.uq_s2_sig_effective_approval;
        DROP INDEX IF EXISTS wms_agent.idx_s2_sig_proposal;
        DROP TABLE wms_agent.agent_s2_proposal_signatures;
    END IF;

    IF to_regclass('wms_agent.agent_s2_proposal_revisions') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_revisions_v025_backup AS
            SELECT * FROM wms_agent.agent_s2_proposal_revisions;
        DROP INDEX IF EXISTS wms_agent.idx_s2_rev_proposal;
        DROP TABLE wms_agent.agent_s2_proposal_revisions;
    END IF;

    IF to_regclass('wms_agent.agent_s2_proposals') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposals_v025_backup AS
            SELECT * FROM wms_agent.agent_s2_proposals;
        DROP INDEX IF EXISTS wms_agent.uq_s2_proposal_dedup;
        DROP INDEX IF EXISTS wms_agent.idx_s2_proposal_state;
        DROP INDEX IF EXISTS wms_agent.idx_s2_proposal_expires;
        DROP TABLE wms_agent.agent_s2_proposals;
    END IF;
END $$;
