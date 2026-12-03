-- S2-M1 场景 B 验收决策单元与库位×托盘×批次渠道隔离标（F-127）
-- 依据：S2 实施设计文档 v2.2 §2.5（主表 9 ~ 10）+ PRD v1.1 §7.1–7.2
-- 语义：只建表与约束，不建索引以外的业务数据；判定逻辑见 AcceptanceDecisionEngine。
-- 说明：本片不接生产业务入口（AcceptServiceImpl 属后续 M1 片），表结构先行、默认无写入方。

-- 主表 9：到货验收决策单元表
CREATE TABLE IF NOT EXISTS `wm_s2_acceptance_record` (
    `record_id`                 VARCHAR(40)   NOT NULL,
    `idempotency_key`           VARCHAR(128)  NOT NULL,
    `warehouse_code`            VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `im_notice_id`              VARCHAR(36)   NOT NULL,
    `im_notice_item_id`         VARCHAR(36)   NOT NULL,
    `plat_io_id`                VARCHAR(36)   NULL,
    `cus_code`                  VARCHAR(32)   NOT NULL,
    `sup_code`                  VARCHAR(45)   NULL,
    `goods_id`                  VARCHAR(64)   NOT NULL,
    `goods_batch`               VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data_raw`              VARCHAR(32)   NULL,
    `pro_data_norm`             DATE          NULL,
    `pro_source`                VARCHAR(24)   NOT NULL DEFAULT 'MANUAL' COMMENT 'SCAN|QC|MANUAL|RETURN|SUPPLIER|LEGACY',
    `pallet_id`                 VARCHAR(64)   NOT NULL DEFAULT '',
    `qc_conclusion`             VARCHAR(24)   NULL,
    `rec_deg_raw`               VARCHAR(32)   NULL,
    `rec_deg_celsius`           DECIMAL(6,2)  NULL,
    `retest_deg_celsius`        DECIMAL(6,2)  NULL,
    `goods_unit`                VARCHAR(36)   NOT NULL,
    `base_unit`                 VARCHAR(36)   NOT NULL,
    `accept_qty`                DECIMAL(14,3) NOT NULL,
    `base_accept_qty`           DECIMAL(14,3) NOT NULL,
    `target_main_channel`       VARCHAR(32)   NULL,
    `net_ratio_main`            DECIMAL(7,4)  NULL,
    `channel_eval_json`         TEXT          NULL,
    `missing_fields_json`       VARCHAR(512)  NULL,
    `rule_cell_code`            VARCHAR(16)   NOT NULL COMMENT 'B-00 ~ B-07',
    `zone_result`               VARCHAR(28)   NOT NULL
        COMMENT 'DATA_MISSING | RED_REJECT | HOLD_RE_TEST | POLICY_MISSING_MANUAL | GREEN | HOLD_GRAY',
    `hold_cargo_mode`           VARCHAR(24)   NOT NULL DEFAULT 'NA' COMMENT 'NA | QUARANTINE_BIN | ON_VEHICLE',
    `quarantine_location_code`  VARCHAR(64)   NULL,
    `quarantine_reservation_id` VARCHAR(40)   NULL,
    `vehicle_wait_deadline_at`  DATETIME(3)   NULL,
    `retest_deadline_at`        DATETIME(3)   NULL,
    `vetoed_flag`               TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '质量否决硬门闩(锁内阻断一切特采)',
    `veto_reason`               VARCHAR(255)  NULL,
    `veto_by`                   VARCHAR(64)   NULL,
    `decision_status`           VARCHAR(28)   NOT NULL DEFAULT 'OPEN'
        COMMENT 'OPEN | RETEST_PASS | RETEST_FAIL | DIRECT_ACCEPTED | SPECIAL_ACCEPTED | REJECTED_RETURNED | VETOED_REJECTED | TIMEOUT_CONSERVATIVE',
    `wm_in_qm_i_id`             VARCHAR(36)   NULL,
    `proposal_id`               VARCHAR(64)   NULL,
    `applied_approval_seq`      BIGINT        NULL,
    `discount_rate`             DECIMAL(6,4)  NULL,
    `config_hash`               CHAR(64)      NOT NULL,
    `operator_id`               VARCHAR(64)   NOT NULL,
    `data_origin`               VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`                   INT           NOT NULL DEFAULT 1,
    `created_at`                DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`                DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`record_id`),
    UNIQUE KEY `uk_acc_idem` (`idempotency_key`),
    KEY `idx_acc_notice_item_open` (`im_notice_item_id`, `decision_status`),
    KEY `idx_acc_timeout_scan` (`decision_status`, `retest_deadline_at`, `vehicle_wait_deadline_at`),
    CONSTRAINT `chk_acc_qty_pos` CHECK (`accept_qty` > 0 AND `base_accept_qty` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M1 到货验收决策单元与安全否决门闩表(落 MySQL zo_wms)';

-- 主表 10：库位×托盘×批次渠道隔离标表（7 列唯一键：warehouse_code + 6 元业务键，防同托盘双批次撞键）
CREATE TABLE IF NOT EXISTS `wm_lot_channel_policy` (
    `policy_id`           VARCHAR(40)  NOT NULL,
    `warehouse_code`      VARCHAR(32)  NOT NULL DEFAULT 'W01',
    `cus_code`            VARCHAR(32)  NOT NULL,
    `goods_id`            VARCHAR(64)  NOT NULL,
    `goods_batch`         VARCHAR(64)  NOT NULL DEFAULT '',
    `pro_data`            VARCHAR(32)  NOT NULL DEFAULT '',
    `location_code`       VARCHAR(64)  NOT NULL DEFAULT '',
    `pallet_id`           VARCHAR(64)  NOT NULL DEFAULT '',
    `pro_source`          VARCHAR(24)  NOT NULL,
    `allowed_channels`    VARCHAR(255) NOT NULL DEFAULT 'ALL',
    `blocked_channels`    VARCHAR(255) NOT NULL DEFAULT '[]',
    `special_accept_flag` TINYINT(1)   NOT NULL DEFAULT 0,
    `source_record_id`    VARCHAR(40)  NOT NULL,
    `data_origin`         VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `version`             INT          NOT NULL DEFAULT 1,
    `created_at`          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`policy_id`),
    UNIQUE KEY `uk_lot_channel_7tuple` (`warehouse_code`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`, `location_code`, `pallet_id`),
    CONSTRAINT `chk_special_isolation_anchor` CHECK (
        `special_accept_flag` = 0 OR (`pallet_id` <> '' OR `location_code` <> '')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M1 库位+托盘+批次渠道隔离标(落 MySQL zo_wms)';

-- 落地核对：两张表都存在且列数分别为 48 / 17
SELECT t.table_name, COUNT(*) AS column_count
FROM information_schema.columns t
WHERE t.table_schema = DATABASE()
  AND t.table_name IN ('wm_s2_acceptance_record', 'wm_lot_channel_policy')
GROUP BY t.table_name
ORDER BY t.table_name;
