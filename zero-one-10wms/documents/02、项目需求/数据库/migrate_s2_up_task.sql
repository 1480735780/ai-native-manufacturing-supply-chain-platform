-- =============================================================================
-- S2-M0a · 主表 7 / 主表 8：独立上架作业任务 + 历史待上架异常裁定清单
-- =============================================================================
-- 对应 S2 实施文档 v2.1 §2.4（:238-289）。
-- 落库位置：MySQL zo_wms（仅 Java 领域服务访问，Python 侧严守 ADR-005 不得直连）。
-- 幂等：两条语句均为 IF NOT EXISTS，可重复执行。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `wm_up_task` (
    `task_id`               VARCHAR(40)   NOT NULL,
    `idempotency_key`       VARCHAR(128)  NOT NULL,
    `warehouse_code`        VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `im_notice_id`          VARCHAR(36)   NOT NULL,
    `order_type_code`       VARCHAR(16)   NOT NULL DEFAULT '01' COMMENT '01普通入库 | 04越库通知 | 03退货',
    `wm_in_qm_i_id`         VARCHAR(36)   NOT NULL COMMENT '引用 wm_in_qm_i.id(无物理FK)',
    `acceptance_record_id`  VARCHAR(40)   NULL,
    `cus_code`              VARCHAR(32)   NOT NULL,
    `goods_id`              VARCHAR(64)   NOT NULL,
    `goods_batch`           VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`              VARCHAR(32)   NOT NULL DEFAULT '',
    `special_accept_flag`   TINYINT(1)    NOT NULL DEFAULT 0,
    `pallet_id`             VARCHAR(64)   NOT NULL DEFAULT '',
    `base_unit`             VARCHAR(32)   NOT NULL,
    `total_qty`             DECIMAL(14,3) NOT NULL COMMENT '任务总数量(创建后不可下调，防阻塞 chk_up_task_qty)',
    `shelved_qty`           DECIMAL(14,3) NOT NULL DEFAULT 0,
    `pallet_count`          INT           NOT NULL DEFAULT 1,
    `soft_criteria_missing` TINYINT(1)    NOT NULL DEFAULT 0,
    `target_location_code`  VARCHAR(64)   NULL,
    `status`                VARCHAR(28)   NOT NULL DEFAULT 'CREATED'
        COMMENT 'CREATED | DATA_MISSING | DIRECT_DISPATCH_READY | RESERVED | WAIT_CAPACITY | IN_PROGRESS | CONFLICT_PENDING | COMPLETED | CANCELLED | EXPIRED',
    `recommend_plan_json`   MEDIUMTEXT    NULL,
    `proposal_id`           VARCHAR(64)   NULL,
    `data_origin`           VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`               INT           NOT NULL DEFAULT 1,
    `created_at`            DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`            DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`task_id`),
    UNIQUE KEY `uk_up_task_idem` (`idempotency_key`),
    KEY `idx_up_task_qmi` (`wm_in_qm_i_id`),
    KEY `idx_up_task_wh_sta` (`warehouse_code`, `status`, `created_at`),
    CONSTRAINT `chk_up_task_qty` CHECK (`total_qty` > 0 AND `shelved_qty` >= 0 AND `shelved_qty` <= `total_qty`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 独立上架作业任务表(落 MySQL zo_wms)';

CREATE TABLE IF NOT EXISTS `wm_s2_legacy_up_anomaly` (
    `wm_in_qm_i_id`        VARCHAR(36)   NOT NULL,
    `anomaly_type`         VARCHAR(32)   NOT NULL
        COMMENT 'NULL_OR_INVALID_BASE_QTY | OVER_SHELVED | STATUS_Y_QTY_MISMATCH | MISSING_BALANCE_UNIT_UNKNOWN',
    `raw_base_goodscount`  VARCHAR(45)   NULL,
    `up_row_count`         INT           NOT NULL DEFAULT 0,
    `sum_up_base_qty`      DECIMAL(18,3) NOT NULL DEFAULT 0,
    `bin_sta`              VARCHAR(16)   NULL,
    `resolved_flag`        TINYINT(1)    NOT NULL DEFAULT 0,
    `resolved_by`          VARCHAR(64)   NULL,
    `resolved_note`        VARCHAR(255)  NULL,
    `detected_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`wm_in_qm_i_id`, `anomaly_type`),
    KEY `idx_legacy_anom_resolved` (`resolved_flag`, `detected_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 历史验收与异常人工裁定清单(落 MySQL zo_wms)';

-- 落地核对：应恰好返回 2 行，且列数分别为 27 / 10
SELECT table_name                          AS table_name,
       (SELECT COUNT(*)
          FROM information_schema.columns c
         WHERE c.table_schema = DATABASE()
           AND c.table_name = t.table_name) AS column_count
  FROM information_schema.tables t
 WHERE t.table_schema = DATABASE()
   AND t.table_name IN ('wm_up_task', 'wm_s2_legacy_up_anomaly')
 ORDER BY table_name;
