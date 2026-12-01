-- =====================================================================================
-- S1 M3 执行安全表（增量迁移脚本 · 当前为**部分落地**）
-- =====================================================================================
-- 阶段状态：M3「逐动作安全评审切 live」在设计文档里仍是 🔴 未放行。
-- 本脚本**只建表，不改变任何 execution_mode**；DBA 执行它不会让任何动作变成 live。
--
-- 已建（本次）：
--   1. s1_idempotency_record        先插后写唯一键幂等表（终态幂等门闩）
--   2. s1_idempotency_failure_log   不可重试业务失败的独立账本
-- 待建（后续切片，切勿以为本文件已完整）：
--   3. s1_notice_outbox             Outbox 发信状态机（PENDING/SENDING/SENT/CANCELLED/MANUAL_CHECK/DEAD）
--   4. s1_outsource_dispatch        外包派工台账
-- 已单独存在，不在本文件重复：
--   s1_exec_grant_used              migrate_s1_exec_grant_used.sql
--
-- 切 live 前必须先补齐 PG 侧 CHECK(live ⇒ ready) 与逐动作安全评审记录；
-- 本文件只是「执行安全」的地基，不是放行票。
--
-- 依赖关系：j6/j7/msgmw 共用本表；统一只读对账端点
--   j6  GET /stock/s1/idempotency/{key}
--   j7  GET /outbound/s1/idempotency/{key}
--   msgmw GET /msgmw/s1/idempotency/{key}
-- 语义见设计文档 §6.3 附录 C 契约 3。
-- =====================================================================================

USE `zo_wms`;
SET NAMES utf8mb4;

-- -------------------------------------------------------------------------------------
-- 1. 先插后写唯一键幂等表
--    事务内顺序：INSERT(status='COMMITTED_PENDING_RESP') 抢门闩 → 写业务主表
--                → UPDATE(status='SUCCEEDED', response_json=?) → COMMIT
--    并发败者在业务写之前就被唯一键行锁挡住，首事务提交后命中 DuplicateKeyException，
--    再比对 request_hash：一致返 200 缓存响应，不一致返 422。
--    COMPENSATED 由跨库补偿事务写入（补偿幂等键 comp:{exec_id}:{step_seq} 独立成行）。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_idempotency_record` (
    `idempotency_key`  VARCHAR(128) NOT NULL COMMENT '正向: {exec_id}:{step_seq} | 补偿: comp:{exec_id}:{step_seq}',
    `service_name`     VARCHAR(32)  NOT NULL COMMENT 'j6 | j7 | msgmw',
    `endpoint`         VARCHAR(128) NOT NULL,
    `actor_id`         VARCHAR(64)  NOT NULL COMMENT '审批人ID / SYSTEM_AUTO / SYSTEM_FALLBACK',
    `request_hash`     CHAR(64)     NOT NULL COMMENT '请求体Canonical JSON SHA-256',
    `status`           VARCHAR(24)  NOT NULL COMMENT 'COMMITTED_PENDING_RESP(仅事务内暂态) | SUCCEEDED | COMPENSATED',
    `response_json`    MEDIUMTEXT   NULL,
    `created_at`       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`idempotency_key`),
    KEY `idx_idem_svc_status` (`service_name`, `status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M3 先插后写唯一键阻塞幂等表(j6/j7/msgmw共用)';

-- -------------------------------------------------------------------------------------
-- 2. 不可重试业务终态失败独立账本
--    主事务回滚后由**外层独立事务**落库，所以它不随业务回滚消失：
--    业务失败 → 幂等表里没有行（或行随事务回滚），但失败日志留着，人工可查可重放。
--    只读对账端点同时查这两张表：record 有行走 record，只有 failure 行则报 FAILED_TERMINAL。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_idempotency_failure_log` (
    `idempotency_key`  VARCHAR(128) NOT NULL COMMENT '独立失败账本(主事务回滚后由外层事务落库,不随业务回滚消失)',
    `service_name`     VARCHAR(32)  NOT NULL,
    `endpoint`         VARCHAR(128) NOT NULL,
    `error_code`       VARCHAR(32)  NOT NULL,
    `error_message`    VARCHAR(512) NOT NULL,
    `created_at`       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`idempotency_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M3 不可重试业务终态失败独立账本';
