-- S1 每日巡检与异常自愈 Agent · M0 Day 0 作业状态变更流水表
-- 依据：wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md
--       §3.1(1) M0 · Day 0 完整状态变更流水表 + §6.1 附录 A（锁序/SAVEPOINT/Day0 身份）
--
-- 目的：这是全项目唯一「今天不做、明天就少一天数据」的刚性任务。
--       轴二产能与轴三软心跳都依赖「分复杂度实测工时」和「作业人级效率基线」，
--       必须从现在开始按工序记录 状态时间戳 + 真实作业人，攒满 14 天样本才能退出冷启动。
--
-- 【为什么是纯增量新表】
-- 1) 不改任何存量业务表结构，因此对现有收发货主链路零影响，回滚只需停写（s1.event.enabled=false）。
-- 2) 事件与主业务在同一个 MySQL 事务里写（同一 JDBC Connection + SAVEPOINT sp_s1_event），
--    主事务回滚则事件同回滚，不会产生「业务没成功但样本记了一笔」的假样本。
--
-- 【唯一键设计】
-- uk_ops_biz_key_hash = SHA-256(Canonical JSON of
--   {wh, entity_type, entity_id, stage, action, attempt_seq, biz_seq})
-- 作用：同一业务事实重复上报（重试、消息重投、重复点击）只落一行，写入侧命中该唯一键即幂等忽略。
--
-- 【attempt_seq 语义】
-- 该实体在本工序被撤销（REVERTED）的次数 + 1。撤销后重新作业必须产生新的 attempt_seq，
-- 否则「撤销再捡起来」这一轮的真实耗时会污染上一轮的工时统计。
--
-- 【start_source 语义】
-- 只标记「作业开始时刻」的来源，用于剔除推断样本、保证 TBD-1 退出证据里
-- actual_duration_sec 只来自 EXPLICIT_SCAN（真实扫码/点开始），不用推断值冒充实测：
--   EXPLICIT_SCAN   = 作业人显式扫码/点开始，可用于实测工时
--   INFERRED_ASSIGN = 由派工/分配时刻推断，仅作参考，不进 MAPE 分母
--   NA              = 未开始或未采到开始时刻
--
-- 执行方式：mysql CLI 可直接 source 本文件。程序化执行按单条语句拆分（本文件无存储过程）。
-- 回滚：见文件末尾 ROLLBACK 段（默认注释，须人工确认后执行）。

USE `zo_wms`;
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS `wm_ops_state_event` (
    `id`                  BIGINT        NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `event_id`            VARCHAR(40)   NOT NULL COMMENT '事件UUID',
    `biz_key_hash`        CHAR(64)      NOT NULL COMMENT 'SHA-256(Canonical JSON of wh/entity_type/entity_id/stage/action/attempt_seq/biz_seq)',
    `biz_key_raw`         VARCHAR(255)  NOT NULL COMMENT '可读业务键原文(截断留痕)',
    `warehouse_code`      VARCHAR(32)   NOT NULL DEFAULT 'W01' COMMENT '仓库编码',
    `stage`               VARCHAR(24)   NOT NULL COMMENT 'TASK_CONFIRM | DOWN_PICK | LOAD_RECHECK | RETURN_RECEIPT',
    `action`              VARCHAR(24)   NOT NULL COMMENT 'CREATED | ASSIGNED | STARTED | COMPLETED | REVERTED',
    `attempt_seq`         INT           NOT NULL DEFAULT 1 COMMENT '实体在本工序尝试序号(REVERTED后+1)',
    `start_source`        VARCHAR(20)   NOT NULL DEFAULT 'NA' COMMENT 'EXPLICIT_SCAN | INFERRED_ASSIGN | NA',
    `entity_type`         VARCHAR(24)   NOT NULL COMMENT 'WM_OM_QM_I | WM_TO_DOWN | WM_OM_DELV | WM_OM_NOTICE | WM_NOTICE_CONF',
    `entity_id`           VARCHAR(64)   NOT NULL COMMENT '任务/行项目/单据/回单实体主键',
    `order_id`            VARCHAR(64)   NOT NULL COMMENT '出库通知单号 om_notice_id',
    `wave_id`             VARCHAR(64)   NULL     COMMENT '波次号',
    `cus_code`            VARCHAR(32)   NULL     COMMENT '货主编码',
    `ocus_code`           VARCHAR(32)   NULL     COMMENT '三方客户/渠道映射码',
    `operator_id`         VARCHAR(64)   NULL     COMMENT '实际作业人账号',
    `proxy_by`            VARCHAR(64)   NULL     COMMENT '班组长/主管代报账号(非代报为NULL)',
    `team_code`           VARCHAR(32)   NULL     COMMENT '班组编码',
    `bin_area`            VARCHAR(32)   NULL     COMMENT '库区编码',
    `shift_code`          VARCHAR(16)   NOT NULL DEFAULT 'DAY' COMMENT 'DAY | NIGHT | PEAK_EXTRA',
    `is_peak_day`         TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '峰值/大促日(1=是)',
    `sku_count`           INT           NOT NULL DEFAULT 1 COMMENT '本单SKU种数',
    `cross_zone_count`    INT           NOT NULL DEFAULT 1 COMMENT '跨库区数',
    `is_oversize`         TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '大件/异形(1=是)',
    `complexity_bucket`   VARCHAR(16)   NOT NULL DEFAULT 'NORMAL' COMMENT 'SIMPLE | NORMAL | COMPLEX',
    `total_qty`           DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '作业数量',
    `occurred_at`         DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '精确业务时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ops_event_id` (`event_id`),
    UNIQUE KEY `uk_ops_biz_key_hash` (`biz_key_hash`),
    KEY `idx_ops_wh_stage_time` (`warehouse_code`, `stage`, `action`, `occurred_at`),
    KEY `idx_ops_wh_oper_time` (`warehouse_code`, `operator_id`, `stage`, `occurred_at`),
    KEY `idx_ops_entity_pair` (`entity_type`, `entity_id`, `stage`, `attempt_seq`, `action`),
    KEY `idx_ops_wave_bucket` (`wave_id`, `complexity_bucket`, `occurred_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M0 出库与回单全工序状态变更流水表';

-- ---------------------------------------------------------------------------
-- ROLLBACK（默认注释；仅当确认要丢弃全部已采样本时人工执行）
-- 注意：本表是纯追加流水，DROP 会永久丢失已积累的工时样本，且无法从业务表反推。
-- DROP TABLE IF EXISTS `wm_ops_state_event`;
-- ---------------------------------------------------------------------------
