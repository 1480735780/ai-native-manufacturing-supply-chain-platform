-- =============================================================================
-- S2 S0 写安全底座 DDL
-- 目标库：MySQL zo_wms（仅 Java 领域服务访问，Python Agent 一律走 Java API，ADR-005）
-- 依据：wms-agent/docs/implement/S2_入库预约与智能上架Agent_代码实施设计文档_v2.1.md §2.1 §2.2
--
-- 与 S1 的关系（重要）：
--   S1 已落地 s1_idempotency_record / s1_idempotency_failure_log / s1_exec_grant_used，
--   其状态机是「同事务先插后写」（COMMITTED_PENDING_RESP）。S2 是「三阶段」：
--   Phase1 REQUIRES_NEW 占位 IN_PROGRESS 必须活过业务回滚，故状态枚举与 S1 不同。
--   两者不合并：s1_* 表保留不动，本文件新增 agent_* 表，用 scenario_code 区分 S1/S2/S3。
--   历史前置数据由 migrate_s2_exec_grant_backfill.sql 单独迁移（可审计、可回滚核对）。
--
-- 本文件只做 DDL，全部 IF NOT EXISTS，可重复执行。
-- 执行：mysql -h <host> -u <user> -p zo_wms < migrate_s2_s0_write_safety.sql
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. 幂等主表：一条 (scenario_code, idempotency_key) 对应一次命令请求
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_idempotency_record (
    scenario_code   VARCHAR(16)   NOT NULL COMMENT '场景：S1 | S2 | S3',
    idempotency_key VARCHAR(128)  NOT NULL COMMENT '调用方幂等键',
    command_name    VARCHAR(64)   NOT NULL COMMENT '命令/端点名，用于审计与失败排查',
    request_hash    CHAR(64)      NOT NULL COMMENT 'Canonical JSON 的 SHA-256（hex）',
    status          VARCHAR(20)   NOT NULL DEFAULT 'IN_PROGRESS'
                    COMMENT 'IN_PROGRESS | SUCCEEDED | FAILED | FAILED_TIMEOUT',
    http_status     INT           NULL     COMMENT 'SUCCEEDED 时回放用的 HTTP 状态码',
    error_code      VARCHAR(64)   NULL     COMMENT 'FAILED/FAILED_TIMEOUT 的稳定错误码',
    response_json   MEDIUMTEXT    NULL     COMMENT 'SUCCEEDED 的响应快照，用于重放',
    data_origin     VARCHAR(16)   NOT NULL DEFAULT 'REAL' COMMENT 'REAL | FIXTURE | SHADOW',
    created_at      DATETIME(3)   DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)   DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    expires_at      DATETIME(3)   NOT NULL COMMENT '默认 created_at + 30 天，到期迁归档表',
    PRIMARY KEY (scenario_code, idempotency_key),
    KEY idx_idem_exp (expires_at),
    KEY idx_idem_stale_prog (status, updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'S1/S2/S3 通用命令幂等台账';

CREATE TABLE IF NOT EXISTS agent_idempotency_record_archive
    LIKE agent_idempotency_record;

-- -----------------------------------------------------------------------------
-- 2. 失败明细表：只追加，不覆盖；终态失败（FAILED/FAILED_TIMEOUT）必须留证
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_idempotency_failure_log (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    scenario_code   VARCHAR(16)   NOT NULL,
    idempotency_key VARCHAR(128)  NOT NULL,
    command_name    VARCHAR(64)   NOT NULL,
    request_hash    CHAR(64)      NOT NULL,
    error_code      VARCHAR(64)   NOT NULL,
    error_message   VARCHAR(512)  NULL,
    data_origin     VARCHAR(16)   DEFAULT 'REAL',
    created_at      DATETIME(3)   DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_idem_fail_key (scenario_code, idempotency_key, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '幂等终态失败明细';

-- -----------------------------------------------------------------------------
-- 3. ExecGrant 一次性消费表：jti 为自然主键，撞主键即重放
--    相对 s1_exec_grant_used：execution_id 40→64、action_code 48→64，
--    并补 grant_version 与 S2 提案字段（proposal/revision/option/决策单元/审批人/各类 hash）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_exec_grant_used (
    jti                   VARCHAR(64) NOT NULL COMMENT '授权令牌唯一 id，一次性',
    grant_version         VARCHAR(20) NOT NULL COMMENT 'LEGACY_MIGRATED | v1 | v2',
    scenario_code         VARCHAR(16) NOT NULL,
    execution_id          VARCHAR(64) NOT NULL,
    action_code           VARCHAR(64) NOT NULL,
    proposal_id           VARCHAR(64) NULL,
    revision              INT         NULL,
    option_id             VARCHAR(64) NULL,
    decision_unit_ids_json TEXT       NULL,
    issuer                VARCHAR(64) NULL,
    audience              VARCHAR(64) NULL,
    approver_id           VARCHAR(64) NULL,
    target_scope_hash     CHAR(64)    NULL,
    precondition_hash     CHAR(64)    NULL,
    request_hash          CHAR(64)    NULL,
    data_origin           VARCHAR(16) DEFAULT 'REAL',
    expires_at            DATETIME(3) NOT NULL,
    consumed_at           DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (jti),
    KEY idx_grant_used_exp (expires_at),
    KEY idx_grant_scenario_exec (scenario_code, execution_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '场景级 ExecGrant 一次性消费台账';

CREATE TABLE IF NOT EXISTS agent_exec_grant_used_archive
    LIKE agent_exec_grant_used;

-- -----------------------------------------------------------------------------
-- 4. 落地核对（执行后应看到 4 张表）
-- -----------------------------------------------------------------------------
SELECT table_name, table_rows
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name LIKE 'agent\_%'
ORDER BY table_name;
