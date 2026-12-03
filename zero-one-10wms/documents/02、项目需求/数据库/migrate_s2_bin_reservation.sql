-- S2-M0b 库位物理预占表（落 MySQL zo_wms；运行态受 M2 冻结约束，先建表不接线）
-- 依据：wms-agent/docs/implement/S2_入库预约与智能上架Agent_代码实施设计文档_v2.1.md §2.3 表4
-- 幂等：全部 IF NOT EXISTS，可重复执行。

CREATE TABLE IF NOT EXISTS `wm_bin_reservation` (
    `id`               VARCHAR(40)   NOT NULL,
    `holder_id`        VARCHAR(40)   NOT NULL COMMENT '占用持有者：task_id / acceptance_record_id / relocation_draft_id',
    `reservation_kind` VARCHAR(32)   NOT NULL DEFAULT 'PUTAWAY'
        COMMENT 'PUTAWAY | CROSS_DOCK_BUFFER | QUARANTINE_HOLD | RELOCATION_DEST | RELOCATION_WAIT',
    `warehouse_code`   VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `location_code`    VARCHAR(64)   NOT NULL COMMENT '规范库位编码(md_bin.ku_wei_bian_ma)',
    `cus_code`         VARCHAR(32)   NOT NULL COMMENT '货主编码',
    `pallet_id`        VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '托盘唯一码；空串表示整位占用',
    `goods_id`         VARCHAR(64)   NOT NULL,
    `goods_batch`      VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`         VARCHAR(32)   NOT NULL DEFAULT '',
    `qty`              DECIMAL(14,3) NOT NULL COMMENT '基本单位数量',
    `pallet_count`     INT           NOT NULL DEFAULT 1,
    `volume_cm3`       DECIMAL(16,3) NOT NULL DEFAULT 0,
    `weight_kg`        DECIMAL(14,3) NOT NULL DEFAULT 0,
    `status`           VARCHAR(24)   NOT NULL
        COMMENT 'PENDING_CAPACITY | ACTIVE | IN_PROGRESS | CONFIRMED | RELEASED | EXPIRED | FAILED',
    `active_flag`      TINYINT GENERATED ALWAYS AS (
        CASE WHEN `status` IN ('PENDING_CAPACITY', 'ACTIVE', 'IN_PROGRESS') THEN 1 ELSE NULL END
    ) STORED COMMENT '业务活性标记：活跃态为1、终态为NULL（NULL 不参与唯一约束比较，故释放后可再次占用同一槽位）',
    `reserved_by`      VARCHAR(64)   NOT NULL,
    `reserved_at`      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `expires_at`       DATETIME(3)   NOT NULL COMMENT 'PUTAWAY/CROSS_DOCK_BUFFER/RELOCATION_DEST 的常规到期',
    `max_hold_until`   DATETIME(3)   NOT NULL COMMENT 'QUARANTINE_HOLD/RELOCATION_WAIT 的硬上限；扫描必须按 reservation_kind 选列',
    `renew_count`      INT           NOT NULL DEFAULT 0,
    `max_renew_count`  INT           NOT NULL DEFAULT 1,
    `release_reason`   VARCHAR(128)  NULL,
    `data_origin`      VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`          INT           NOT NULL DEFAULT 1,
    `updated_at`       DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_res_wh_holder_loc_pallet_kind_active`
        (`warehouse_code`, `holder_id`, `location_code`, `pallet_id`, `reservation_kind`, `active_flag`),
    KEY `idx_res_wh_loc_kind_sta`
        (`warehouse_code`, `location_code`, `reservation_kind`, `status`, `expires_at`, `max_hold_until`),
    KEY `idx_res_orphan_scan` (`reservation_kind`, `status`, `max_hold_until`),
    CONSTRAINT `chk_res_qty_pos` CHECK (`qty` > 0 AND `pallet_count` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0b 库位物理预占表(落 MySQL zo_wms)';

-- 落地核对：应为 1 行，且 active_flag 是 GENERATED 列。
SELECT COUNT(*) AS reservation_table_present,
       SUM(CASE WHEN generation_expression <> '' THEN 1 ELSE 0 END) AS generated_columns
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'wm_bin_reservation';
