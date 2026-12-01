USE `zo_wms`;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- F-039 / M2 切片 1：权威库位 + 托盘 + 批次库存余额表（归属 wms-j6-stockln）
--
-- 依据：S1 每日巡检与异常自愈 Agent 代码实施设计文档 v2.3-rc1 §3.1(2)
--       M2 冻结会签（2026-11-30，D1~D6 + Q1~Q5，Q2 带条件通过）
-- 口径要点：
--   * 主键是 8 列组合键（D1）。**不要**加 um_id / balance_id 之类代理键，
--     也不要拆出独立 lock 表 —— 并发靠本表 `version` 乐观锁 + `SELECT ... FOR UPDATE`。
--   * `bin_id` 在原业务表里语义不一，此处统一拆成两列：
--       location_code ← wm_to_up_goods.ku_wei_bian_ma / wm_om_qm_i.bin_id / wv_stock.ku_wei_bian_ma
--       pallet_id     ← wm_to_up_goods.bin_id / wm_to_down_goods.bin_id_from / wm_om_qm_i.tin_id
--   * storage_bucket 只有两个取值：ON_HAND（在库）/ IN_TRANSIT（下架未回单在途）。
--     预留类数量列（reserved_* / locked_temp_qty / allocated_outbound_qty）只在 ON_HAND 行有值，
--     IN_TRANSIT 行写 0 —— 由应用层保证，DDL 只兜底非负。
--   * 数量一律按 base_unit 的基本单位记，D3 对账 0 容忍：任何换算差异都必须报差异，
--     **不得自动抹平**（应用层约束，DDL 无法表达）。
--   * reconcile_status 承载三方对账的熔断与解冻滞回四态：
--     OK →(检测到数量漂移)→ DRIFT_FROZEN →(人工确认)→ UNFREEZE_PENDING
--          →(对账正常)→ UNFREEZE_VERIFYING →(再次对账正常)→ OK。
--     账本内核按该列 fail-closed：DRIFT_FROZEN 行拒绝一切写入（RECONCILE_FIX 人工对冲除外）。
--     长度按最长状态名 UNFREEZE_VERIFYING（17 字符）留到 24。
-- 默认关闭：本表在 s1.ledger.enabled=false 时不会有任何写入（冻结放行条件 1）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_stock_lot_balance` (
    `warehouse_code`         VARCHAR(32)   NOT NULL COMMENT '仓库编码',
    `location_code`          VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '库位编码(在途虚拟位写 IN_TRANSIT)',
    `pallet_id`              VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '托盘码(无托盘为空串)',
    `cus_code`               VARCHAR(32)   NOT NULL COMMENT '货主编码',
    `goods_id`               VARCHAR(64)   NOT NULL COMMENT '商品编码',
    `goods_batch`            VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '商品批次',
    `pro_data`               VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '生产日期',
    `storage_bucket`         VARCHAR(16)   NOT NULL DEFAULT 'ON_HAND' COMMENT 'ON_HAND(在库) | IN_TRANSIT(下架未回单在途)',
    `base_unit`              VARCHAR(32)   NOT NULL COMMENT '统一基本单位(所有数量按基本单位核算)',
    `lot_trust_level`        VARCHAR(16)   NOT NULL DEFAULT 'LEGACY' COMMENT 'HIGH | MEDIUM | LOW | LEGACY',
    `physical_qty`           DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '当前库位+托盘实物基本单位数量',
    `reserved_high_qty`      DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '高门槛渠道预留量(>2/3, 仅 ON_HAND)',
    `reserved_mid_qty`       DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '中门槛渠道预留量(>1/2, 仅 ON_HAND)',
    `locked_temp_qty`        DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '低可信/灰区临时锁定量(仅 ON_HAND)',
    `allocated_outbound_qty` DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '已生成待下架任务(wm_om_qm_i bin_sta IN (N,I))的分配占用量(仅 ON_HAND)',
    `promo_lock_until`       DATETIME(3)   NULL COMMENT '促销活动锁到期时间',
    `ttl_expires_at`         DATETIME(3)   NULL COMMENT '保质期到期时间(驱动 TTL_RELEASE/TTL_RESTORE)',
    `reconcile_status`       VARCHAR(24)   NOT NULL DEFAULT 'OK' COMMENT 'OK | DRIFT_FROZEN | UNFREEZE_PENDING | UNFREEZE_VERIFYING（三方对账熔断与解冻滞回状态）',
    `version`                INT           NOT NULL DEFAULT 1 COMMENT '乐观锁版本号(D1)',
    `updated_at`             DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `storage_bucket`, `location_code`, `pallet_id`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`),
    KEY `idx_lot_ttl` (`warehouse_code`, `storage_bucket`, `ttl_expires_at`),
    KEY `idx_lot_sku` (`warehouse_code`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`),
    CONSTRAINT `chk_lot_qty_non_neg` CHECK (
        `physical_qty` >= 0
        AND `reserved_high_qty` >= 0
        AND `reserved_mid_qty` >= 0
        AND `locked_temp_qty` >= 0
        AND `allocated_outbound_qty` >= 0
    ),
    CONSTRAINT `chk_lot_qty_conserve` CHECK (
        (`reserved_high_qty` + `reserved_mid_qty` + `locked_temp_qty` + `allocated_outbound_qty`) <= `physical_qty`
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='S1 M2 权威库位+托盘+批次库存预留余额表(切片 1，默认关闭不写)';

-- 期初回填（不在本文件执行，属停窗期作业）：
--   ON_HAND：按 (ku_wei_bian_ma, bin_id, cus_code, goods_id, goods_batch, goods_pro_data)
--            聚合 wv_stock 净量；
--   allocated：按 wm_om_qm_i(bin_sta IN ('N','I')) 聚合；
--   IN_TRANSIT：按 wm_to_down_goods WHERE order_id NOT IN (SELECT wm_notice_id FROM wm_notice_conf) 聚合。
--   回填前后各做一次三方对账快照留档（D3 0 容忍）。

-- 回滚（会丢失账本审计，执行前必须整表备份）：
-- CREATE TABLE IF NOT EXISTS `s1_stock_lot_balance_backup` AS SELECT * FROM `s1_stock_lot_balance`;
-- DROP TABLE IF EXISTS `s1_stock_lot_balance`;
