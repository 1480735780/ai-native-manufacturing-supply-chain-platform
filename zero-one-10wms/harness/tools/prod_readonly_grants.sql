-- ============================================================================
-- 生产只读采样账号：授权参考（由 DBA / 运维在生产库执行）
-- ----------------------------------------------------------------------------
-- 用途：S1 M1b 退出证据采集（TBD-1 轴一回测样本 / TBD-3 影子抽检）
-- 账号：wms_s1_ro
-- 原则：
--   1. 只给「直接授予」的 SELECT，不给任何角色、不给库级权限、不给 GRANT OPTION；
--      harness/tools/prod_sampling.py 的只读闸门（SHOW GRANTS 校验）会拒绝其它形态。
--   2. 口令由 DBA 现场设置或由密钥管理注入，**不写进本文件、不写进仓库**；
--      采集时通过环境变量 WMS_PROD_RO_DB_PASSWORD 传给工具。
--   3. 建议 host 收紧到采集机出口 IP；用完即撤销（见文末 REVOKE）。
-- ============================================================================

-- ---- 第 1 步：建账号（口令占位，务必替换；或用 ALTER USER 在现场设置） ----
CREATE USER 'wms_s1_ro'@'%' IDENTIFIED BY '<由DBA现场设置>';

-- ---- 第 2 步：Tier A（TBD-1 最小授权，采集 TBD-1 回测样本必需） ----
-- 采集脚本只查这一张表：SELECT ... FROM wm_ops_state_event WHERE warehouse_code = ? ...
GRANT SELECT ON `zo_wms`.`wm_ops_state_event` TO 'wms_s1_ro'@'%';

-- ---- 第 3 步（可选）：Tier B（M2 冻结评审的对账证据，见 EVIDENCE-GAP.md） ----
-- 只在需要为 M2 第 6 组检查（对账 1/2/3）取数时追加；不需要就别加，授权越小越好。
-- GRANT SELECT ON `zo_wms`.`wv_stock`            TO 'wms_s1_ro'@'%';  -- 对账 1：ON_HAND 余额
-- GRANT SELECT ON `zo_wms`.`wm_to_up_goods`      TO 'wms_s1_ro'@'%';  -- 对账 2：旁路改数嫌疑行
-- GRANT SELECT ON `zo_wms`.`wm_to_down_goods`    TO 'wms_s1_ro'@'%';  -- 对账 3：在途（未回单）
-- GRANT SELECT ON `zo_wms`.`md_goods`            TO 'wms_s1_ro'@'%';  -- 对账 2：chl_shl 换算率
-- GRANT SELECT ON `zo_wms`.`wm_om_qm_i`          TO 'wms_s1_ro'@'%';  -- 期初回填：已分配
-- GRANT SELECT ON `zo_wms`.`wm_in_qm_i`          TO 'wms_s1_ro'@'%';  -- 期初回填：入库批次
-- GRANT SELECT ON `zo_wms`.`wm_notice_conf`      TO 'wms_s1_ro'@'%';  -- 对账 3：已回单

-- ============================================================================
-- 自检（执行完上面的 GRANT 后，用该账号连一次，输出应当只有两行）：
--   SHOW GRANTS FOR 'wms_s1_ro'@'%';
--   期望：
--     GRANT USAGE ON *.* TO `wms_s1_ro`@`%`
--     GRANT SELECT ON `zo_wms`.`wm_ops_state_event` TO `wms_s1_ro`@`%`
--   只要出现下列任一形态，采集闸门会直接拒绝（退出码 2）：
--     * GRANT ... ON `zo_wms`.*        （库级）
--     * GRANT `role`@`%` TO ...        （角色）
--     * ... WITH GRANT OPTION
--     * 任何 INSERT/UPDATE/DELETE/CREATE/DROP/ALTER/TRUNCATE/FILE/PROCESS/EXECUTE
-- ============================================================================
--
-- 用完撤销（采集结束、或窗口过期后立即执行）：
--   REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'wms_s1_ro'@'%';
--   DROP USER 'wms_s1_ro'@'%';
