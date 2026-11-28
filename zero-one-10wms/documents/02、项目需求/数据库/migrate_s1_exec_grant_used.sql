USE `zo_wms`;
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS `s1_exec_grant_used` (
    `jti`          VARCHAR(64)  NOT NULL COMMENT '一次性执行授权 ID',
    `execution_id` VARCHAR(40)  NOT NULL COMMENT 'S1 执行 ID',
    `action_code`  VARCHAR(48)  NOT NULL COMMENT '原子动作编码',
    `consumed_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `expires_at`   DATETIME(3)  NOT NULL,
    PRIMARY KEY (`jti`),
    KEY `idx_grant_exp` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S1 ExecGrant 一次性执行授权防重放表';

-- 回滚（会删除防重放审计，执行前必须整表备份）：
-- CREATE TABLE IF NOT EXISTS `s1_exec_grant_used_backup` AS SELECT * FROM `s1_exec_grant_used`;
-- DROP TABLE IF EXISTS `s1_exec_grant_used`;
