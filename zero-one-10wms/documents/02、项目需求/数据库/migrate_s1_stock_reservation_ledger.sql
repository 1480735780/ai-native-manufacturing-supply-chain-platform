USE `zo_wms`;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- F-039 / M2 切片 1：库存与预留**不可变**流水表（归属 wms-j6-stockln）
--
-- 依据：设计文档 v2.3-rc1 §3.1(2)；M2 冻结会签（2026-11-30，D1/D3）
-- 硬约束：
--   * 只追加。**不得 UPDATE / DELETE**（修正靠追加反向 delta 的 RECONCILE_FIX 行），
--     否则幂等键与审计链同时失效。
--   * 幂等双保险：`uk_ledger_biz_idem`（业务键，跨重放稳定）+ `ledger_id`（库内自增，
--     仅作排序与分页）。业务键必须由调用方在同一业务事实下稳定生成，不许含时间戳。
--   * 高门槛预留流水若 `channel_code IS NULL OR channel_code = 'UNKNOWN'` 必须**拒绝写入**
--     （状态机不变量 I-5，实现放应用层；DDL 层不做 CHECK，避免历史 RECONCILE_FIX 行被误伤）。
--   * 与余额表同库同事务：任何一次 delta 记账必须和对应业务表（wm_to_up_goods /
--     wm_om_qm_i / wm_to_down_goods / wm_notice_conf）的写入在**同一个 MySQL 本地事务**里完成。
-- 默认关闭：s1.ledger.enabled=false 时不写（冻结放行条件 1）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_stock_reservation_ledger` (
    `ledger_id`       BIGINT        NOT NULL AUTO_INCREMENT COMMENT '库内自增流水号',
    `biz_idem_key`    VARCHAR(128)  NOT NULL COMMENT '业务幂等键(防重复记账/重复释放)',
    `execution_id`    VARCHAR(40)   NULL COMMENT 'S1 执行 ID(常规 WMS 作业可为空)',
    `order_id`        VARCHAR(64)   NULL COMMENT '关联出入库单号 / 在途桶归属键',
    `warehouse_code`  VARCHAR(32)   NOT NULL COMMENT '仓库编码',
    `storage_bucket`  VARCHAR(16)   NOT NULL DEFAULT 'ON_HAND' COMMENT 'ON_HAND | IN_TRANSIT',
    `location_code`   VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '库位编码',
    `pallet_id`       VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '托盘码',
    `cus_code`        VARCHAR(32)   NOT NULL COMMENT '货主编码',
    `channel_code`    VARCHAR(32)   NULL COMMENT '渠道编码(高门槛预留必填且不得为 UNKNOWN)',
    `goods_id`        VARCHAR(64)   NOT NULL COMMENT '商品编码',
    `goods_batch`     VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '商品批次',
    `pro_data`        VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '生产日期',
    `op_type`         VARCHAR(24)   NOT NULL COMMENT 'PUTAWAY|ALLOCATE|RELEASE|TRANSFER_OUT|TRANSFER_IN|TRANSFER_REVERT|DEDUCT|RESERVE|TTL_RELEASE|TTL_RESTORE|LOCK|UNLOCK|RECONCILE_FIX',
    `delta_qty`       DECIMAL(14,3) NOT NULL COMMENT '本次变动基本单位数量(带符号)',
    `base_unit`       VARCHAR(32)   NOT NULL COMMENT '统一基本单位',
    `operator_id`     VARCHAR(64)   NOT NULL COMMENT '操作人(系统作业写 system)',
    `created_at`      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`ledger_id`),
    UNIQUE KEY `uk_ledger_biz_idem` (`biz_idem_key`),
    KEY `idx_ledger_exec` (`execution_id`),
    KEY `idx_ledger_lot` (`warehouse_code`, `location_code`, `pallet_id`, `cus_code`, `goods_id`, `goods_batch`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='S1 M2 权威库存与预留不可变明细流水表(切片 1，默认关闭不写)';

-- 三方对账结论的落点（**不新增 reconcile_run 表**，设计文档 §3.1(2) 只有两张账本表）：
--   结论写回 s1_stock_lot_balance.reconcile_status；
--   差异明细以 op_type='RECONCILE_FIX' 追加到本表，正向修正与反向回滚都不许 UPDATE 旧行。

-- 回滚（会丢失账本审计，执行前必须整表备份）：
-- CREATE TABLE IF NOT EXISTS `s1_stock_reservation_ledger_backup` AS SELECT * FROM `s1_stock_reservation_ledger`;
-- DROP TABLE IF EXISTS `s1_stock_reservation_ledger`;
