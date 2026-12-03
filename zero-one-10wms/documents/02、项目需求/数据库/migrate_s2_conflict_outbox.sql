-- S2-M1 灰区冲突事务 Outbox 表（主表 12，落 MySQL zo_wms）
-- 设计依据：S2 代码实施设计文档 v2.2 §2.6
-- 幂等键口径：{sceneType}:{decisionUnitId}:{entityVersion}:{ruleHash}
--   entityVersion 进键，保证同一决策单元「复发到新版本」时是一条新事件，而不是把已 ACK 的旧事件改回来。
-- 状态机：PENDING -> CLAIMED -> ACKED / (nack) -> PENDING 或 DEAD
--   claim_until 过期由重投递方 requeue 回 PENDING；fencing_token 每次领取 +1，
--   ack/nack 必须带领取时拿到的 token，防止「上一任 owner 迟到提交」覆盖新 owner 的结果。

CREATE TABLE IF NOT EXISTS `s2_conflict_outbox` (
    `event_id`        VARCHAR(40)  NOT NULL,
    `idempotency_key` VARCHAR(128) NOT NULL COMMENT '{sceneType}:{decisionUnitId}:{entityVersion}:{ruleHash}',
    `scene_type`      VARCHAR(32)  NOT NULL COMMENT 'ACCEPTANCE_GRAY | BIN_CONFLICT',
    `warehouse_code`  VARCHAR(32)  NOT NULL DEFAULT 'W01',
    `subject_type`    VARCHAR(32)  NOT NULL COMMENT 'ACCEPTANCE_UNIT | PUTAWAY_TASK',
    `subject_id`      VARCHAR(64)  NOT NULL,
    `merge_group_key` VARCHAR(128) NULL,
    `payload_json`    MEDIUMTEXT   NOT NULL,
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | CLAIMED | ACKED | DEAD',
    `claim_owner`     VARCHAR(64)  NULL,
    `claim_until`     DATETIME(3)  NULL,
    `fencing_token`   BIGINT       NOT NULL DEFAULT 0,
    `retry_count`     INT          NOT NULL DEFAULT 0,
    `next_retry_at`   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `last_error`      VARCHAR(512) NULL,
    `data_origin`     VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`event_id`),
    UNIQUE KEY `uk_s2_outbox_idem` (`idempotency_key`),
    KEY `idx_s2_outbox_claim` (`status`, `next_retry_at`, `claim_until`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2 灰区冲突事件 Outbox 表(落 MySQL zo_wms)';

SELECT COUNT(*) AS columns_present,
       SUM(CASE WHEN column_name = 'fencing_token' THEN 1 ELSE 0 END) AS fencing_token_present,
       SUM(CASE WHEN column_name = 'claim_until' THEN 1 ELSE 0 END) AS claim_until_present
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 's2_conflict_outbox';
