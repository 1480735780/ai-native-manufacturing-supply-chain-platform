-- =============================================================================
-- S2 S0 前置数据迁移：s1_exec_grant_used → agent_exec_grant_used
-- 依据：S2 v2.1 §2.2（5 步严格迁移）
--
-- 为什么必须严格：
--   ExecGrant 是「一次性」授权。jti 既是幂等键也是防重放键。若迁移时丢掉一行，
--   该 jti 会变成「从未被消费」，同一张残留令牌可被二次使用；若把已过期的行也搬过来，
--   表会无谓膨胀且掩盖真实在用量。所以先断言、再计数、再搬、再核对零差集。
--
-- 执行前提：
--   1) migrate_s2_s0_write_safety.sql 已执行（agent_exec_grant_used 存在）；
--   2) 已停止 S1 写入口（或确认迁移窗口内无新写入），否则计数会漂移；
--   3) 先整体备份 s1_exec_grant_used。
--   mysqldump -h <host> -u <user> -p zo_wms s1_exec_grant_used > s1_exec_grant_used.bak.sql
--
-- 执行：mysql -h <host> -u <user> -p zo_wms < migrate_s2_exec_grant_backfill.sql
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 第 0 步：前置断言。五项必须全为 0，否则停止迁移并先修数据。
--   blank_jti / blank_exec / blank_action：主键或参与幂等语义的字段为空
--   null_consumed：已过期但无消费时间，说明写入路径异常
--   invalid_time_order：expires_at 早于 consumed_at，时间倒挂
-- -----------------------------------------------------------------------------
SELECT
    COUNT(*)                                                   AS src_active_cnt,
    SUM(CASE WHEN jti IS NULL OR TRIM(jti) = '' THEN 1 ELSE 0 END)              AS blank_jti,
    SUM(CASE WHEN execution_id IS NULL OR TRIM(execution_id) = '' THEN 1 ELSE 0 END) AS blank_exec,
    SUM(CASE WHEN action_code IS NULL OR TRIM(action_code) = '' THEN 1 ELSE 0 END)   AS blank_action,
    SUM(CASE WHEN consumed_at IS NULL THEN 1 ELSE 0 END)      AS null_consumed,
    SUM(CASE WHEN expires_at < consumed_at THEN 1 ELSE 0 END) AS invalid_time_order
FROM s1_exec_grant_used
WHERE expires_at > NOW(3);

-- -----------------------------------------------------------------------------
-- 第 1 步：记录源端在用量（把这里的数字抄下来，第 4 步要对账）
-- -----------------------------------------------------------------------------
SELECT COUNT(*) AS src_active_cnt FROM s1_exec_grant_used WHERE expires_at > NOW(3);

-- -----------------------------------------------------------------------------
-- 第 2 步：迁移在用行，标记 LEGACY_MIGRATED 并挂到 S1 场景
--   只搬未过期行；ON DUPLICATE KEY UPDATE 使脚本可重跑（不覆盖已存在的行）
-- -----------------------------------------------------------------------------
INSERT INTO agent_exec_grant_used
    (jti, grant_version, scenario_code, execution_id, action_code, expires_at, consumed_at)
SELECT jti, 'LEGACY_MIGRATED', 'S1', execution_id, action_code, expires_at, consumed_at
FROM s1_exec_grant_used
WHERE expires_at > NOW(3)
ON DUPLICATE KEY UPDATE jti = agent_exec_grant_used.jti;

-- -----------------------------------------------------------------------------
-- 第 3 步：重复 jti 明细。结果应为 0 行。
--   出现行说明同一 jti 在源端有多次消费记录（源表本应主键唯一），必须人工判定取哪条。
-- -----------------------------------------------------------------------------
SELECT jti, COUNT(*) AS cnt
FROM agent_exec_grant_used
WHERE grant_version <> 'LEGACY_MIGRATED'
GROUP BY jti
HAVING COUNT(*) > 1;

-- -----------------------------------------------------------------------------
-- 第 4 步：迁移后零差集核对。两条都必须返回 0。
--   missing_in_target：源端在用但目标端没有 —— 会放重放，最危险
--   unexpected_in_target：目标端有但源端没有 —— 可能来自别的场景，属正常扰动，需肉眼确认
-- -----------------------------------------------------------------------------
SELECT COUNT(*) AS missing_in_target
FROM s1_exec_grant_used s
         LEFT JOIN agent_exec_grant_used a
                   ON a.jti = s.jti AND a.grant_version = 'LEGACY_MIGRATED'
WHERE s.expires_at > NOW(3)
  AND a.jti IS NULL;

SELECT COUNT(*) AS unexpected_in_target
FROM agent_exec_grant_used a
         LEFT JOIN s1_exec_grant_used s
                   ON s.jti = a.jti
WHERE a.grant_version = 'LEGACY_MIGRATED'
  AND s.jti IS NULL;

-- -----------------------------------------------------------------------------
-- 第 5 步：迁移后形态核对
--   切换期 Java 侧按 jti 双读（agent_exec_grant_used → s1_exec_grant_used 兜底），
--   本步确认目标端可独立承载读取，才允许关掉 s1_* 兜底。
-- -----------------------------------------------------------------------------
SELECT grant_version, scenario_code, COUNT(*) AS cnt
FROM agent_exec_grant_used
GROUP BY grant_version, scenario_code
ORDER BY grant_version, scenario_code;
