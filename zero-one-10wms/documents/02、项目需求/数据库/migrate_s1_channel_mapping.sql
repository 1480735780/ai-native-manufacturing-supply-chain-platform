USE `zo_wms`;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- F-039 / M2 切片 1：渠道业务映射表（归属 wms-j6-stockln）
--
-- 依据：设计文档 v2.3-rc1 §3.1(2) / §6.6 附录 F；M2 冻结会签 D5（双轨）
-- 双轨口径：
--   * 上游透传轨：`wm_om_notice_h.channel_code`（P1）。该列**当前不存在**，
--     需上游 OMS/ERP 新增并透传；未就位前 P1 永不命中（这是已会签的显式已知缺口，
--     对应整改项 R4，不在本迁移内 ALTER 上游表）。
--   * 业务映射轨：本表承载 P2~P5（客户 / 货主 / 仓库 / 订单类型），由业务方维护。
-- 优先级固定 P1 > P2 > P3 > P4 > P5；全部未命中 → UNKNOWN。
-- **UNKNOWN 不得进入高门槛预留**（状态机不变量 I-5）。
-- 验收线（Q5 两档，勿混用）：
--   初版导入准入 = 人工核对一致率 ≥95%（100 单抽样）、UNMAPPED ≤10%；
--   TBD-3 切硬预留 = 200 单总准确率 ≥98% 且高门槛识别率 ≥99%（80 单时允许错判 0）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_channel_mapping` (
    `mapping_id`     BIGINT        NOT NULL AUTO_INCREMENT COMMENT '映射规则 ID',
    `warehouse_code` VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '空串=全局规则；非空=仓库专属规则(优先于全局)',
    `priority`       VARCHAR(8)    NOT NULL COMMENT 'P1(单据自带 channel_code) | P2(客户) | P3(货主) | P4(仓库) | P5(订单类型)',
    `match_key`      VARCHAR(128)  NOT NULL COMMENT '匹配键：P1=单据号 / P2=客户编码 / P3=货主编码 / P4=仓库编码 / P5=订单类型',
    `channel_code`   VARCHAR(32)   NOT NULL COMMENT '命中渠道(如 JD / TMALL / OTHER)',
    `is_high_gate`   TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '1=高门槛渠道(京东/猫超等)；高门槛预留不得来自 UNKNOWN',
    `effective_from` DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '生效时间',
    `effective_to`   DATETIME(3)   NULL COMMENT 'NULL=长期有效；非空=到期后不再命中',
    `remark`         VARCHAR(255)  NULL COMMENT '备注/规则来源说明',
    `created_at`     DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`mapping_id`),
    UNIQUE KEY `uk_channel_mapping` (`priority`, `warehouse_code`, `match_key`),
    KEY `idx_channel_lookup` (`warehouse_code`, `priority`, `match_key`, `effective_to`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='S1 M2 渠道业务映射表(D5 双轨中的业务规则轨)';

-- 规则集来源：harness/plans/M2-outbound-01-channel-mapping-rulesheet.md（外发清单）
--             与 harness/plans/channel-rules-template.csv（CSV 落地模板）。
-- 注意：本表只存"业务规则"，不存历史命中快照；命中轨迹靠
--       s1_stock_reservation_ledger.channel_code 反查（不可变流水，见上一迁移）。

-- 回滚（会丢失业务规则，执行前必须整表备份）：
-- CREATE TABLE IF NOT EXISTS `s1_channel_mapping_backup` AS SELECT * FROM `s1_channel_mapping`;
-- DROP TABLE IF EXISTS `s1_channel_mapping`;
