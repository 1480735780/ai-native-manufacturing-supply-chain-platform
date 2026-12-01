-- =============================================================================
-- M2 权威库存预留账本 DDL 草案（MySQL `zo_wms`，归属 `wms-j6-stockln`）—— 2026-12-01 修订版
-- 状态：**草案。未纳入任何迁移目录，不会被执行；不得放进 PG 迁移。**
-- 修订原因（2026-11-30 纠偏）：
--   上一版 `M2-ledger-ddl-draft-V023.sql` 把账本放到了 PG `wms_agent`（`agent_s1_stock_*`），
--   与设计文档 §3.1(2)「USE zo_wms」和 §6.1 全局锁序冲突 —— 权威余额必须与
--   `wm_to_up_goods` / `wm_om_qm_i` / `wm_to_down_goods` / `wm_notice_conf` 在同一个
--   MySQL 本地事务里才能保证账实守恒；放 PG 会引入跨库分布式事务漏洞。
--   本文件按设计文档 §3.1(2) 的表结构逐列对齐，只补注释与落位说明。
--
-- 依据：设计文档 §3.1(2)（权威预留账本 DDL）与 §6.6 附录 F（状态机 + 三方对账）
-- 关联：harness/plans/M2-reconciliation-sql-draft.sql（对账 1~4，MySQL 版）
--       harness/plans/M2-appendix-F-revision-draft.md（附录 F 修订草案）
--       harness/plans/M2-freeze-checklist.md（冻结评审清单）
--
-- 落位（冻结通过后）：
--   zero-one-10wms/wms-java/wms-j6-stockln/src/main/resources/db/migration/
--     V023__s1_stock_reservation_ledger.sql      （本文件 up）
--     V023__s1_stock_reservation_ledger.down.sql （down：先 *_v023_backup 备份再 DROP）
--   注意：j6 当前没有 Flyway 迁移目录；落位方式需在评审时确认（Flyway / 手工 SQL / 启动时 DDL），
--   但**无论哪种方式都必须与 j6 主业务同库同事务**，这是不可协商的约束。
--
-- 2026-11-30 评审裁定落位（本轮已按裁定收敛，评审会只需终签）：
--   D1 主键与并发：8 列组合主键 + `version` 乐观锁 + `SELECT ... FOR UPDATE`，
--      与本文件现状**一致**（主键见 §1，version 见 §1，FOR UPDATE 约定见 §2 注释与接口契约 §1）；
--      `wm_to_up_goods` 中 `ku_wei_bian_ma` = 库位、`bin_id` = 托盘，已由源码核实
--      （j6 `ToShelvesServiceImpl.batchShelf`：`up.setKuWeiBianMa(item.getBinId())`、
--       `up.setBinId(item.getTinId())`），见 harness/plans/M2-five-path-impact-list.md §2.1。
--   D5 渠道：上游透传 + 业务映射表双轨 → 见本文件 §4 `s1_channel_mapping` 草案；
--      `wm_om_notice_h.channel_code` 是**上游需新增的列**，不在本 DDL 内实施，
--      但映射表的 P1 规则依赖它（未就位前 P1 永不命中，须在评审记录里写明）。
--   D6 货值单价：`md_goods.unit_cost_ref` 由商品主数据/财务补录（硬门禁
--      `cost_missing_ratio < 5%`），属**上游前置**，本 DDL 不擅自 ALTER `md_goods`。
-- =============================================================================

USE `zo_wms`;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- 1) 批次余额表：一行 = 一个仓库 × 桶 × 库位 × 托盘 × 货主 × 商品 × 批次 × 生产日期
--    键口径按 §3.1(2)：PK 是 8 列组合键，**没有 um_id / balance_id 代理键**；
--    `bin_id` 在不同表语义不同，这里一律拆成 location_code 与 pallet_id 两列：
--      location_code ← wm_to_up_goods.ku_wei_bian_ma / wm_om_qm_i.bin_id / wv_stock.ku_wei_bian_ma
--      pallet_id     ← wm_to_up_goods.bin_id / wm_to_down_goods.bin_id_from / wm_om_qm_i.tin_id
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_stock_lot_balance` (
    `warehouse_code`         VARCHAR(32)   NOT NULL,
    `location_code`          VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '库位编码(映射 wm_to_up_goods/wm_to_down_goods.ku_wei_bian_ma 与 wm_om_qm_i.bin_id; 在途虚拟位为 IN_TRANSIT)',
    `pallet_id`              VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '托盘码(映射 wm_to_up_goods.bin_id / wm_to_down_goods.bin_id_from / wm_om_qm_i.tin_id)',
    `cus_code`               VARCHAR(32)   NOT NULL,
    `goods_id`               VARCHAR(64)   NOT NULL,
    `goods_batch`            VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`               VARCHAR(32)   NOT NULL DEFAULT '',
    `storage_bucket`         VARCHAR(16)   NOT NULL DEFAULT 'ON_HAND' COMMENT 'ON_HAND(在库) | IN_TRANSIT(下架未回单在途)',
    `base_unit`              VARCHAR(32)   NOT NULL COMMENT '统一基本单位(所有数量按基本单位核算)',
    `lot_trust_level`        VARCHAR(16)   NOT NULL DEFAULT 'LEGACY' COMMENT 'HIGH | MEDIUM | LOW | LEGACY',
    `physical_qty`           DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '当前库位+托盘实物基本单位数量',
    `reserved_high_qty`      DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '高门槛渠道预留量(>2/3, 仅ON_HAND)',
    `reserved_mid_qty`       DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '中门槛渠道预留量(>1/2, 仅ON_HAND)',
    `locked_temp_qty`        DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '低可信/灰区临时锁定量(仅ON_HAND)',
    `allocated_outbound_qty` DECIMAL(14,3) NOT NULL DEFAULT 0 COMMENT '已生成待下架任务(wm_om_qm_i)分配占用量(仅ON_HAND)',
    `promo_lock_until`       DATETIME(3)   NULL,
    `ttl_expires_at`         DATETIME(3)   NULL,
    `reconcile_status`       VARCHAR(16)   NOT NULL DEFAULT 'OK' COMMENT 'OK | DRIFT_FROZEN(三方对账偏差自动熔断)',
    `version`                INT           NOT NULL DEFAULT 1,
    `updated_at`             DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `storage_bucket`, `location_code`, `pallet_id`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`),
    KEY `idx_lot_ttl` (`warehouse_code`, `storage_bucket`, `ttl_expires_at`),
    KEY `idx_lot_sku` (`warehouse_code`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`),
    CONSTRAINT `chk_lot_qty_non_neg` CHECK (
        `physical_qty` >= 0 AND `reserved_high_qty` >= 0 AND `reserved_mid_qty` >= 0
        AND `locked_temp_qty` >= 0 AND `allocated_outbound_qty` >= 0
    ),
    CONSTRAINT `chk_lot_qty_conserve` CHECK (
        (`reserved_high_qty` + `reserved_mid_qty` + `locked_temp_qty` + `allocated_outbound_qty`) <= `physical_qty`
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M2 权威库位+托盘+批次库存预留余额表(待冻结草案,归属wms-j6)';

-- ---------------------------------------------------------------------------
-- 2) 预留与库存流水表：只追加，不 UPDATE/DELETE
--    幂等：`uk_ledger_biz_idem`（业务键）+ `uk_ledger_idem`（调用方重放键）双保险；
--    并发：余额行 `SELECT ... FOR UPDATE` + `version` 乐观锁，不引入额外锁表。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_stock_reservation_ledger` (
    `ledger_id`       BIGINT        NOT NULL AUTO_INCREMENT,
    `biz_idem_key`    VARCHAR(128)  NOT NULL COMMENT '业务幂等键(防重复记账/重复释放)',
    `execution_id`    VARCHAR(40)   NULL     COMMENT 'S1执行ID(常规WMS作业可为空)',
    `order_id`        VARCHAR(64)   NULL     COMMENT '关联出入库单号 / 在途桶归属键',
    `warehouse_code`  VARCHAR(32)   NOT NULL,
    `storage_bucket`  VARCHAR(16)   NOT NULL DEFAULT 'ON_HAND',
    `location_code`   VARCHAR(64)   NOT NULL DEFAULT '',
    `pallet_id`       VARCHAR(64)   NOT NULL DEFAULT '',
    `cus_code`        VARCHAR(32)   NOT NULL,
    `channel_code`    VARCHAR(32)   NULL,
    `goods_id`        VARCHAR(64)   NOT NULL,
    `goods_batch`     VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`        VARCHAR(32)   NOT NULL DEFAULT '',
    `op_type`         VARCHAR(24)   NOT NULL COMMENT 'PUTAWAY | ALLOCATE | RELEASE | TRANSFER_OUT | TRANSFER_IN | TRANSFER_REVERT | DEDUCT | RESERVE | TTL_RELEASE | TTL_RESTORE | LOCK | UNLOCK | RECONCILE_FIX',
    `delta_qty`       DECIMAL(14,3) NOT NULL COMMENT '本次变动基本单位数量(带符号)',
    `base_unit`       VARCHAR(32)   NOT NULL,
    `operator_id`     VARCHAR(64)   NOT NULL,
    `created_at`      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`ledger_id`),
    UNIQUE KEY `uk_ledger_biz_idem` (`biz_idem_key`),
    KEY `idx_ledger_exec` (`execution_id`),
    KEY `idx_ledger_lot` (`warehouse_code`, `location_code`, `pallet_id`, `cus_code`, `goods_id`, `goods_batch`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M2 权威库存与预留不可变明细流水表(待冻结草案)';

-- ---------------------------------------------------------------------------
-- 3) 不进本 DDL 但评审必须一起裁定的两项（避免冻结时才发现）
-- ---------------------------------------------------------------------------
-- (a) 期初回填：ON_HAND 按 (ku_wei_bian_ma, bin_id, cus_code, goods_id, goods_batch, goods_pro_data)
--     聚合 wv_stock 净量；allocated 由 wm_om_qm_i(bin_sta IN ('N','I')) 聚合；
--     IN_TRANSIT 由 wm_to_down_goods WHERE order_id NOT IN (SELECT wm_notice_id FROM wm_notice_conf) 聚合。
--     **回填必须在停窗期执行**，且回填前后各做一次三方对账快照留档。
-- (b) 对账结果落点：本草案**不新建** reconcile_run 表（设计文档 §3.1(2) 只有两张表）；
--     对账结论写回 `s1_stock_lot_balance.reconcile_status`，明细进
--     `s1_stock_reservation_ledger(op_type='RECONCILE_FIX')`，避免冻结前擅增表。
--
-- down（草案约定）：先 `CREATE TABLE s1_stock_lot_balance_v023_backup AS SELECT * FROM s1_stock_lot_balance;`
--                  与同样方式备份流水表，再 `DROP TABLE`；审计数据不删，只离线归档。

-- ---------------------------------------------------------------------------
-- 4) D5 裁定落地：业务映射表 `s1_channel_mapping`（MySQL `zo_wms`）
--    裁定：上游透传 + 业务映射表**双轨**。
--      * 上游透传轨：`wm_om_notice_h.channel_code`（P1）——该列**当前不存在**，
--        需上游 OMS/ERP 新增/透传；未就位前 P1 永不命中（已在评审记录里写明）。
--      * 业务映射轨：本表承载 P2~P5（客户/货主/仓库/订单类型规则），由业务方维护。
--    优先级顺序固定为 P1 > P2 > P3 > P4 > P5；全部未命中 → `UNKNOWN`，
--    `UNKNOWN` 不得落入高门槛预留（见状态机不变量 I-5）。
--    规则集来源：harness/plans/channel-rules-template.csv（评审前用 CSV 落地）。
--    字段口径沿用 harness/plans/s1-channel-mapping-acceptance.md 的验收约定。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `s1_channel_mapping` (
    `mapping_id`     BIGINT        NOT NULL AUTO_INCREMENT,
    `warehouse_code` VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '空串=全局规则; 非空=仓库专属规则(优先于全局)',
    `priority`       VARCHAR(8)    NOT NULL COMMENT 'P1(单据自带channel_code) | P2(客户) | P3(货主) | P4(仓库) | P5(订单类型)',
    `match_key`      VARCHAR(128)  NOT NULL COMMENT '匹配键: P1=单据号 | P2=客户编码 | P3=货主编码 | P4=仓库编码 | P5=订单类型',
    `channel_code`   VARCHAR(32)   NOT NULL COMMENT '命中渠道(如 JD / TMALL / OTHER)',
    `is_high_gate`   TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '1=高门槛渠道(京东/猫超等), 高门槛预留不得来自 UNKNOWN',
    `effective_from` DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `effective_to`   DATETIME(3)   NULL COMMENT 'NULL=长期有效; 非空=到期后不再命中',
    `remark`         VARCHAR(255)  NULL,
    `created_at`     DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`mapping_id`),
    UNIQUE KEY `uk_channel_mapping` (`priority`, `warehouse_code`, `match_key`),
    KEY `idx_channel_lookup` (`warehouse_code`, `priority`, `match_key`, `effective_to`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 M2 渠道业务映射表(D5 裁定: 上游透传之外的业务规则轨)';

-- D5 配套的账本侧约束（写流水时校验，落 DDL 层兜底）：
--   高门槛预留流水若 `channel_code IS NULL OR channel_code = 'UNKNOWN'` → 拒绝写入。
--   （状态机不变量 I-5；实现可在应用层 + 触发器双保险，触发器属上线后事项，不在本草案实施范围。）
