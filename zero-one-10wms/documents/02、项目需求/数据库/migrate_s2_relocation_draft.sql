-- S2-M0b 移库腾位草稿表（主表 11）
-- 事实源：wms-agent/docs/implement/S2_入库预约与智能上架Agent_代码实施设计文档_v2.2.md §2.6
-- 可重复执行；dev 已实测两次均成功。

CREATE TABLE IF NOT EXISTS `wm_s2_relocation_draft` (
        `draft_id`            VARCHAR(40)   NOT NULL,
        `correlation_id`      VARCHAR(64)   NOT NULL,
        `proposal_id`         VARCHAR(64)   NOT NULL,
        `putaway_task_id`     VARCHAR(40)   NOT NULL,
        `warehouse_code`      VARCHAR(32)   NOT NULL DEFAULT 'W01',
        `src_location_code`   VARCHAR(64)   NOT NULL,
        `src_pallet_id`       VARCHAR(64)   NOT NULL,
        `dst_location_code`   VARCHAR(64)   NOT NULL,
        `cus_code`            VARCHAR(32)   NOT NULL,
        `goods_id`            VARCHAR(64)   NOT NULL,
        `goods_batch`         VARCHAR(64)   NOT NULL DEFAULT '',
        `pro_data`            VARCHAR(32)   NOT NULL DEFAULT '',
        `move_qty`            DECIMAL(14,3) NOT NULL,
        `dst_reservation_id`  VARCHAR(40)   NOT NULL,
        `wait_reservation_id` VARCHAR(40)   NOT NULL,
        `wm_move_goods_id`    VARCHAR(36)   NULL,
        `status`              VARCHAR(24)   NOT NULL DEFAULT 'PREPARED' COMMENT 'PREPARED | DISPATCHED | DONE | CANCELLED | PARTIAL_FAILED | FAILED_FINAL',
        `reconcile_status`    VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | MANUAL_VERIFIED | OK | DRIFT_FROZEN',
        `data_origin`         VARCHAR(16)   NOT NULL DEFAULT 'REAL',
        `version`             INT           NOT NULL DEFAULT 1,
        `created_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
        `updated_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
        PRIMARY KEY (`draft_id`),
        UNIQUE KEY `uk_reloc_corr` (`correlation_id`),
        KEY `idx_reloc_task_sta` (`putaway_task_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2 移库腾位草稿表(落 MySQL zo_wms)';

SELECT
    (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_s2_relocation_draft') AS column_count,
    (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_s2_relocation_draft'
        AND INDEX_NAME = 'uk_reloc_corr' AND NON_UNIQUE = 0) AS unique_key_columns,
    (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_s2_relocation_draft'
        AND INDEX_NAME = 'idx_reloc_task_sta') AS task_status_index_columns;
