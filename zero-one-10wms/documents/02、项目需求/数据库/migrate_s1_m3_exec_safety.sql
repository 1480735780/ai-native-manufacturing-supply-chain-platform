-- =====================================================================================
-- S1 M3 执行安全表（增量迁移脚本 · 当前为**部分落地**）
-- =====================================================================================
-- 阶段状态：M3「逐动作安全评审切 live」在设计文档里仍是 🔴 未放行。
-- 本脚本**只建表，不改变任何 execution_mode**；DBA 执行它不会让任何动作变成 live。
--
-- 已建（本次）：
--   1. s1_idempotency_record        先插后写唯一键幂等表（终态幂等门闩）
--   2. s1_idempotency_failure_log   不可重试业务失败的独立账本
--   3. s1_notice_outbox             Outbox 发信状态机（PENDING/SENDING/SENT/CANCELLED/MANUAL_CHECK/DEAD）
--   4. s1_outsource_dispatch        外包派工台账（M3 首个真实写端点 OUTSOURCE_CALL 的业务主表）
-- 已单独存在，不在本文件重复：
--   s1_exec_grant_used              migrate_s1_exec_grant_used.sql
--   s1_stock_lot_balance / s1_stock_reservation_ledger   migrate_s1_stock_*.sql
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

-- -------------------------------------------------------------------------------------
-- 3. 客户通知 Outbox（At-Least-Once 发信状态机）
--    PENDING → SENDING → SENT / DEAD / MANUAL_CHECK；PENDING 可被 CANCELLED 打断。
--    抢占语义（设计文档 §6.3 契约 2）：
--      SELECT ... WHERE status='PENDING' AND next_retry_at <= NOW(3)
--        ORDER BY created_at, outbox_id LIMIT 20 FOR UPDATE SKIP LOCKED
--      同事务 UPDATE 置 SENDING + lease_owner/lease_until + fencing_token+1 + provider_req_id
--    回写 SENT 必须带 WHERE outbox_id=? AND status='SENDING' AND fencing_token=?，
--      fencing_token 不匹配的写回一律 0 行（丢租约的 worker 不许覆盖新 worker 的结果）。
--    租约过期（已发出去但结果未知）**绝不自动重试**，由 sweep 转 MANUAL_CHECK 等人工裁决。
--    provider_req_id 是内部关联号 {outbox_id}:f{fencing_token}，不对 provider 宣称幂等。
--    dedupe_window_key = {cus}:{wave}:{tpl}:{yyyymmdd}，24h 业务去重（唯一键兜底）。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_notice_outbox` (
    `outbox_id`         VARCHAR(40)  NOT NULL,
    `idempotency_key`   VARCHAR(128) NOT NULL,
    `dedupe_window_key` VARCHAR(128) NOT NULL COMMENT '24h业务去重键: {cus}:{wave}:{tpl}:{yyyymmdd}',
    `execution_id`      VARCHAR(40)  NOT NULL,
    `cus_code`          VARCHAR(32)  NOT NULL,
    `channel`           VARCHAR(16)  NOT NULL COMMENT 'SMS | EMAIL | IN_APP',
    `template_code`     VARCHAR(64)  NOT NULL,
    `payload_json`      MEDIUMTEXT   NOT NULL,
    `status`            VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | SENDING | SENT | CANCELLED | MANUAL_CHECK | DEAD',
    `lease_owner`       VARCHAR(64)  NULL,
    `lease_until`       DATETIME(3)  NULL,
    `fencing_token`     BIGINT       NOT NULL DEFAULT 0,
    `provider_req_id`   VARCHAR(80)  NULL     COMMENT '内部关联请求号: {outbox_id}:f{fencing_token} (非provider幂等承诺)',
    `provider_biz_id`   VARCHAR(128) NULL     COMMENT '外部网关返回回执ID',
    `manual_evidence`   TEXT         NULL     COMMENT 'MANUAL_CHECK人工复核凭证',
    `retry_count`       INT          NOT NULL DEFAULT 0,
    `next_retry_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `created_at`        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`outbox_id`),
    UNIQUE KEY `uk_outbox_idem` (`idempotency_key`),
    UNIQUE KEY `uk_outbox_dedupe` (`dedupe_window_key`),
    KEY `idx_outbox_poll` (`status`, `next_retry_at`, `created_at`, `outbox_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M3 客户通知Outbox表';

-- -------------------------------------------------------------------------------------
-- 4. 外包派工台账（M3 首个真实写端点 OUTSOURCE_CALL 的业务主表）
--    为什么选这张表做 M3 的第一个写端点：它是设计文档 §6.5 明确「归属 wms-j7、
--    不侵入 C++ 计费」的**本侧新表**，写它不需要猜任何 legacy 业务表的状态值语义，
--    补偿就是把 status 从 DISPATCHED 置 CANCELLED 这一条可逆操作。
--    uk_outsource_exec(execution_id) 是补偿对账的锚点：一次执行只能派一次工，
--    重复派工在数据库层就被拒（不是靠应用层判重）。
--    本表不改库存、不写 C++ 计费，所以它落在 M3 第一个被评审的动作上是安全的。
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_outsource_dispatch` (
    `dispatch_id`      VARCHAR(40)   NOT NULL,
    `execution_id`     VARCHAR(40)   NOT NULL,
    `warehouse_code`   VARCHAR(32)   NOT NULL,
    `wave_id`          VARCHAR(64)   NOT NULL,
    `headcount`        INT           NOT NULL,
    `duration_hours`   DECIMAL(6,2)  NOT NULL,
    `unit_price`       DECIMAL(10,2) NOT NULL,
    `estimated_cost`   DECIMAL(12,2) NOT NULL,
    `status`           VARCHAR(16)   NOT NULL DEFAULT 'DISPATCHED' COMMENT 'DISPATCHED | CANCELLED | COMPLETED',
    `created_by`       VARCHAR(64)   NOT NULL,
    `created_at`       DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`dispatch_id`),
    UNIQUE KEY `uk_outsource_exec` (`execution_id`),
    KEY `idx_outsource_wave` (`warehouse_code`, `wave_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M3 归属wms-j7的外包派工台账(不侵入C++计费)';