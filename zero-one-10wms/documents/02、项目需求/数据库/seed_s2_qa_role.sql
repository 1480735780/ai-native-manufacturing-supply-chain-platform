-- S2（入库预约与智能上架 Agent）新增人类角色 s2_qa 的登记种子
--
-- 背景：V025 提案审批把「质量」拆成独立角色，不能与商业/班组角色混用
--   （签章口径见 harness/plans/s2-v025-signoff-sheet.md 的 Q7 结论与
--     wms-agent/app/s2/proposals.py 的 APPROVAL_ROLES / ROLES_ALLOWED_TO_APPROVE）。
--   角色码 s2_qa 在 Python 侧已生效（会签 = SIGN_OFF、否决 = VETO，
--   不能落 APPROVE_*、不能改写方案），但 JWT 的 authorities 来自 OAuth2 的
--   t_s_role 行，缺这行角色就无法下发，质量会签链路等于不可用。
--
-- 本文件只做一件事：在 t_s_role 里增量写入 s2_qa 角色行。
--   不写 t_s_function / t_s_role_function：/agent/s2/** 走网关 inner-paths，
--   权限由 Agent 侧角色校验（与 /agent/s1/** 同口径），不参与 AUTH:RESOURCE_ROLES。
--   不写 t_s_user_role：把谁设为质量会签人是业务运营动作，不在代码仓里决定。
--
-- 【纯增量契约】
-- 1) rolecode='s2_qa' 必须至多一行：0 行 → 插入；1 行 → 校验 ID/名称后跳过（可重复执行）；
--    >1 行 → SIGNAL 中止（角色码已滥用，必须先人工清理，本种子不猜哪一行是对的）。
-- 2) 若目标 ID 'ROLE-S2-QA' 已被别的 rolecode 占用 → SIGNAL 中止，绝不覆盖既有角色。
-- 3) 不使用 DELETE / UPDATE 既有行。
-- 4) 全部 INSERT 包在事务里，异常 EXIT HANDLER ROLLBACK + RESIGNAL，杜绝部分写入。
--
-- 【执行方式（本文件不自动执行，init.sh 也不执行种子）】
--   mysql -h <host> -u <user> -p zo_wms < seed_s2_qa_role.sql
--   程序化执行需按 DELIMITER 拆分；执行后用户重新登录才会拿到含 s2_qa 的令牌。
--   回滚：DELETE FROM t_s_role WHERE ID = 'ROLE-S2-QA';（前提是该角色尚未授予任何用户）

USE `zo_wms`;
SET NAMES utf8mb4;

DROP PROCEDURE IF EXISTS `p_seed_s2_qa_role`;

DELIMITER //
CREATE PROCEDURE `p_seed_s2_qa_role`()
BEGIN
    DECLARE v_role_count INT DEFAULT 0;
    DECLARE v_id_owner VARCHAR(32) DEFAULT NULL;
    DECLARE v_existing_id VARCHAR(32) DEFAULT NULL;

    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        RESIGNAL;
    END;

    START TRANSACTION;

    -- (1) 目标 ID 不得被别的角色码占用。
    SELECT `rolecode` INTO v_id_owner FROM `t_s_role` WHERE `ID` = 'ROLE-S2-QA';
    IF v_id_owner IS NOT NULL AND v_id_owner <> 's2_qa' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: t_s_role.ID=ROLE-S2-QA is taken by another rolecode';
    END IF;

    -- (2) 角色码必须至多一行。
    SELECT COUNT(*) INTO v_role_count FROM `t_s_role` WHERE `rolecode` = 's2_qa';
    IF v_role_count > 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected at most one t_s_role row with rolecode=s2_qa';
    END IF;

    IF v_role_count = 0 THEN
        INSERT INTO `t_s_role` (`ID`, `rolecode`, `rolename`, `create_name`, `create_date`)
        VALUES ('ROLE-S2-QA', 's2_qa', 'S2 质量会签（只能会签/否决）', 's2-seed', NOW());
    ELSE
        -- 已存在：允许名称不同（业务可改名），但 ID 必须是本种子约定的那个，
        -- 否则「s2_qa → ROLE-S2-QA」的可重复执行前提就不成立了。
        SELECT `ID` INTO v_existing_id FROM `t_s_role` WHERE `rolecode` = 's2_qa';
        IF v_existing_id <> 'ROLE-S2-QA' THEN
            SIGNAL SQLSTATE '45000'
                SET MESSAGE_TEXT = 'seed aborted: rolecode=s2_qa exists with an unexpected ID';
        END IF;
    END IF;

    COMMIT;
END //
DELIMITER ;

CALL `p_seed_s2_qa_role`();
DROP PROCEDURE IF EXISTS `p_seed_s2_qa_role`;

-- 落地核对：期望恰好 1 行，且 rolecode='s2_qa'。
SELECT COUNT(*) AS s2_qa_rows FROM `t_s_role` WHERE `rolecode` = 's2_qa';
