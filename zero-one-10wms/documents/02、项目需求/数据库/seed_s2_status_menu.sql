-- S2（入库预约与智能上架 Agent）「S2 审批就绪」页面的菜单登记种子
--
-- 背景：前端就绪页 /inspection/s2-status（F-142）落在 /inspection 敏感前缀下，
--   路由守卫（wms-frontend/src/composables/menu-access.ts）要求该路径在 t_s_function
--   有菜单行、且调用者角色在 t_s_role_function 有绑定，否则一律进 403 页。
--   2026-12-05 之前库里 /inspection 下只有 /inspection/alerts 一行，兄弟路径不放行，
--   任何角色（含管理员）都打不开该页。
--
-- 角色口径：与后端 GET /agent/s2/readiness/summary 的校验集合严格 1:1 ——
--   wms-agent/app/s2/proposals.py 的 APPROVAL_ROLES = {gly, ckjl, s1_sup, s1_ldr, s1_ops, s2_qa}。
--   刻意不含 cg：cg 即使绑了菜单，接口也会 403；前后端权限集合必须一致，不让菜单先放行再被接口挡回。
--   后端改 APPROVAL_ROLES 时必须同步改本文件并重新执行。
--
-- 与 seed_s1_day0_ops_endpoints.sql 的区别：本行 functiontype=0（菜单行，与 /inspection/alerts 同型），
--   不进入 oauth2 的 AUTH:RESOURCE_ROLES（那里只加载 functiontype=1 的接口资源）；
--   页面数据走网关 inner-paths 的 /agent/s2/**，权限仍由 Agent 侧按 APPROVAL_ROLES 校验。
--
-- 【纯增量契约】
-- 1) 六个 rolecode 必须各恰好一行（0 或 >1 直接 SIGNAL 中止）；本种子不创建角色
--    （s1_sup / s1_ldr / s1_ops 由 F-027 验收种子创建，s2_qa 由 seed_s2_qa_role.sql 创建）。
-- 2) ID 冲突（MENU-S2-STATUS 指向别的 URL）或 URL 冲突（/inspection/s2-status 被别的 ID 占用）
--    → SIGNAL 中止，绝不覆盖既有行。
-- 3) 父菜单 MENU-DAILY-CHECK 必须恰好一行，否则中止（不替别的环境猜父级）。
-- 4) 若本菜单已被 APPROVAL_ROLES 之外的角色绑定 → SIGNAL 中止，由人工清理后重跑；
--    本种子不 DELETE / UPDATE 既有行，只补缺失的菜单行与六条绑定（可重复执行且幂等）。
-- 5) 父菜单组 MENU-DAILY-CHECK 也补绑定到缺它的 APPROVAL_ROLES 角色：`GET /login/get-menus` 只返回
--    角色绑定的行并按父子关系组树（TreeUtils.listToTree），父行没绑定时子行成孤儿被丢弃，
--    角色就拿不到本页路径（2026-12-05 实测：s1_ops 只绑子行时菜单为空、页面仍是 403）。
--    组本身没有 URL，不影响路由守卫；组下其它子菜单（收货未上架、异常巡检等）仍按各自绑定显示，
--    不随本种子放开。
-- 6) 全部写入在一个事务里，异常 EXIT HANDLER ROLLBACK + RESIGNAL，杜绝部分写入。
--
-- 【执行方式（本文件不自动执行，init.sh 也不执行种子）】
--   mysql -h <host> -u <user> -p zo_wms < seed_s2_status_menu.sql
--   程序化执行需按 DELIMITER 拆分；执行后用户刷新页面或重新登录即可在「每日检查」下看到本页。
--   回滚：
--     DELETE FROM t_s_role_function WHERE functionid = 'MENU-S2-STATUS';
--     DELETE FROM t_s_function WHERE ID = 'MENU-S2-STATUS';
--     DELETE FROM t_s_role_function WHERE ID IN (
--       'RF-MENU-DAILY-CHECK-S1-SUP', 'RF-MENU-DAILY-CHECK-S1-LDR',
--       'RF-MENU-DAILY-CHECK-S1-OPS', 'RF-MENU-DAILY-CHECK-S2-QA');

USE `zo_wms`;
SET NAMES utf8mb4;

DROP PROCEDURE IF EXISTS `p_seed_s2_status_menu`;

DELIMITER //
CREATE PROCEDURE `p_seed_s2_status_menu`()
BEGIN
    DECLARE v_count INT DEFAULT 0;
    DECLARE v_probe VARCHAR(512) DEFAULT NULL;
    DECLARE v_parent_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_gly_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_ckjl_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_s1_sup_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_s1_ldr_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_s1_ops_id VARCHAR(32) DEFAULT NULL;
    DECLARE v_s2_qa_id VARCHAR(32) DEFAULT NULL;

    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        RESIGNAL;
    END;

    START TRANSACTION;

    -- (1) 父菜单必须存在且唯一；只引用，不创建。
    SELECT COUNT(*) INTO v_count FROM `t_s_function` WHERE `ID` = 'MENU-DAILY-CHECK';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_function row MENU-DAILY-CHECK (parent menu)';
    END IF;

    -- (2) 六个 APPROVAL_ROLES 角色各恰好一行；按 rolecode 动态取 ID，不硬编码。
    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 'gly';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=gly';
    END IF;
    SELECT `ID` INTO v_gly_id FROM `t_s_role` WHERE `rolecode` = 'gly';

    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 'ckjl';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=ckjl';
    END IF;
    SELECT `ID` INTO v_ckjl_id FROM `t_s_role` WHERE `rolecode` = 'ckjl';

    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 's1_sup';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=s1_sup';
    END IF;
    SELECT `ID` INTO v_s1_sup_id FROM `t_s_role` WHERE `rolecode` = 's1_sup';

    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 's1_ldr';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=s1_ldr';
    END IF;
    SELECT `ID` INTO v_s1_ldr_id FROM `t_s_role` WHERE `rolecode` = 's1_ldr';

    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 's1_ops';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=s1_ops';
    END IF;
    SELECT `ID` INTO v_s1_ops_id FROM `t_s_role` WHERE `rolecode` = 's1_ops';

    SELECT COUNT(*) INTO v_count FROM `t_s_role` WHERE `rolecode` = 's2_qa';
    IF v_count <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=s2_qa';
    END IF;
    SELECT `ID` INTO v_s2_qa_id FROM `t_s_role` WHERE `rolecode` = 's2_qa';

    -- (3) ID / URL 双向冲突检测（冲突即中止，不覆盖既有映射）。
    SET v_probe = NULL;
    SELECT `functionurl` INTO v_probe FROM `t_s_function` WHERE `ID` = 'MENU-S2-STATUS';
    IF v_probe IS NOT NULL AND v_probe <> '/inspection/s2-status' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: MENU-S2-STATUS already maps to a different URL';
    END IF;
    SET v_probe = NULL;
    SELECT `ID` INTO v_probe FROM `t_s_function`
        WHERE `functionurl` = '/inspection/s2-status' AND `ID` <> 'MENU-S2-STATUS' LIMIT 1;
    IF v_probe IS NOT NULL THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: /inspection/s2-status already mapped to a different function id';
    END IF;

    -- (4) 已绑定本菜单的角色不得超出 APPROVAL_ROLES（否则前后端权限集合就不是 1:1）。
    SELECT COUNT(*) INTO v_count
    FROM `t_s_role_function` rf
    JOIN `t_s_role` r ON r.`ID` = rf.`roleid`
    WHERE rf.`functionid` = 'MENU-S2-STATUS'
      AND r.`rolecode` NOT IN ('gly', 'ckjl', 's1_sup', 's1_ldr', 's1_ops', 's2_qa');
    IF v_count > 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: MENU-S2-STATUS is bound to roles outside APPROVAL_ROLES; clean up first';
    END IF;

    -- (5) 纯增量插入菜单行（存在即跳过，不覆盖既有字段）；与 /inspection/alerts 同型。
    INSERT INTO `t_s_function`
        (`ID`, `functioniframe`, `functionlevel`, `functionname`, `functionorder`,
         `functionurl`, `parentfunctionid`, `functiontype`, `create_by`, `create_name`, `create_date`)
    SELECT 'MENU-S2-STATUS', 0, 1, 'S2 审批就绪', '6',
           '/inspection/s2-status', 'MENU-DAILY-CHECK', 0, 's2-seed', 'S2 种子', NOW()
    WHERE NOT EXISTS (SELECT 1 FROM `t_s_function` WHERE `ID` = 'MENU-S2-STATUS');

    -- (6) 纯增量绑定 APPROVAL_ROLES 六角色：只补缺失的绑定。
    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-GLY', 'MENU-S2-STATUS', v_gly_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_gly_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-CKJL', 'MENU-S2-STATUS', v_ckjl_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_ckjl_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-S1-SUP', 'MENU-S2-STATUS', v_s1_sup_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_s1_sup_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-S1-LDR', 'MENU-S2-STATUS', v_s1_ldr_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_s1_ldr_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-S1-OPS', 'MENU-S2-STATUS', v_s1_ops_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_s1_ops_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-S2-STATUS-S2-QA', 'MENU-S2-STATUS', v_s2_qa_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-S2-STATUS' AND `roleid` = v_s2_qa_id);

    -- (7) 父菜单组补绑定：组树时父行缺失会让子行成孤儿（gly / ckjl 已有绑定，cg 的绑定不在此处增减）。
    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-DAILY-CHECK-S1-SUP', 'MENU-DAILY-CHECK', v_s1_sup_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-DAILY-CHECK' AND `roleid` = v_s1_sup_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-DAILY-CHECK-S1-LDR', 'MENU-DAILY-CHECK', v_s1_ldr_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-DAILY-CHECK' AND `roleid` = v_s1_ldr_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-DAILY-CHECK-S1-OPS', 'MENU-DAILY-CHECK', v_s1_ops_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-DAILY-CHECK' AND `roleid` = v_s1_ops_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-MENU-DAILY-CHECK-S2-QA', 'MENU-DAILY-CHECK', v_s2_qa_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'MENU-DAILY-CHECK' AND `roleid` = v_s2_qa_id);

    COMMIT;
END //
DELIMITER ;

CALL `p_seed_s2_status_menu`();
DROP PROCEDURE IF EXISTS `p_seed_s2_status_menu`;

-- 落地核对：应恰好 6 行，rolecode 全部落在 APPROVAL_ROLES 内（in_approval_roles 必须全为 1）。
SELECT r.`rolecode`, rf.`ID` AS binding_id,
       r.`rolecode` IN ('gly', 'ckjl', 's1_sup', 's1_ldr', 's1_ops', 's2_qa') AS in_approval_roles
FROM `t_s_role_function` rf
JOIN `t_s_role` r ON r.`ID` = rf.`roleid`
WHERE rf.`functionid` = 'MENU-S2-STATUS'
ORDER BY FIELD(r.`rolecode`, 'gly', 'ckjl', 's1_sup', 's1_ldr', 's1_ops', 's2_qa'), r.`rolecode`;

-- 落地核对（父组）：六个 APPROVAL_ROLES 角色都应出现在 MENU-DAILY-CHECK 的绑定里（cg 的既有绑定保持不变）。
SELECT r.`rolecode`, rf.`ID` AS parent_binding_id
FROM `t_s_role_function` rf
JOIN `t_s_role` r ON r.`ID` = rf.`roleid`
WHERE rf.`functionid` = 'MENU-DAILY-CHECK'
ORDER BY FIELD(r.`rolecode`, 'gly', 'ckjl', 's1_sup', 's1_ldr', 's1_ops', 's2_qa'), r.`rolecode`;
