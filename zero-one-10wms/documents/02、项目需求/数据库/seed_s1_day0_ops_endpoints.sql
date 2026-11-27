-- S1 每日巡检与异常自愈 Agent：Day 0（M0）端点资源/角色映射种子
--
-- 覆盖两个端点：
--   1) POST /outbound/s1/ops-start    作业开始上报（写端点，落 wm_ops_state_event 流水）
--      绑定角色：cg（仓管）/ ckjl（仓库经理）/ gly（管理员）
--      注意：设计文档的最终白名单还包含 s1_ldr（班组长）与 s1_sup（调度主管），
--      但这两个 rolecode 由 M1a 阶段的种子创建，当前库里不存在。
--      t_s_role_function 的 roleid 是外键语义，此处不能引用尚不存在的角色，
--      因此本种子只绑定今天已存在的三个角色；M1a 必须在创建 s1_ldr/s1_sup 之后
--      追加绑定（否则届时 denies 会拦住现场作业角色）。
--      Java 侧的 @S1HardAuthorize 已按 {"cg","ckjl","gly","s1_ldr","s1_sup"} 写好，
--      是前向兼容的；这里只是网关的资源角色映射，两者不要混为一谈。
--   2) GET  /outbound/s1/ops-snapshot 作业水位快照（只读，供 Python 巡检查询）
--      绑定角色：insp_read
--      该端点同时在 wms-gateway 的 service-token-paths 里被放行，
--      服务令牌分支在网关上先于资源角色判断返回，因此 insp_read 的 agent_service
--      令牌可以直通；本资源行是为「审计关闭后按角色校验」的场景准备的。
--
-- 背景：oauth2 的 ResourcesServiceImpl.loadData() 从 t_s_function(functiontype=1, functionurl IS NOT NULL)
-- 加载资源，再经 TSRoleMapper.selectRoleByFunctionUrl 连接 t_s_role_function 得到 rolecode，
-- 写入 Redis 哈希 AUTH:RESOURCE_ROLES；网关 LoadResourcesDataImpl.loadRolesByUrlPath 按 URL 读取该映射。
-- 执行后需刷新缓存：PUT http://<oauth2-host>:10400/open/resources/cache/reload
--
-- 【当前实际生效边界】（必须如实记录，不要误以为资源行就是权限）
-- wms-gateway 的 audit-authorization 目前为 true，此时：
--   - 未登记路径（requiredRoles 为空）→ 只写 AUTHZ_AUDIT 日志后放行；
--   - 已登记但角色不匹配 → 同样只审计后放行；
--   - 服务令牌（token_use=agent_service）不受审计影响，仍在 service-token-paths 上硬拦截。
-- 也就是说，M0 阶段 /outbound/s1/ops-start 的**真实**访问控制是应用层的
-- @S1HardAuthorize 运行时切面，网关资源行是为审计关闭后的目标态提前铺路。
--
-- 【纯增量契约】（与 seed_dashboard_pend_snapshot_role.sql 同一契约）
-- 1) 角色 ID 按 rolecode 动态查询，必须恰好一行；为 0 或 >1 直接 SIGNAL 中止；
-- 2) 不使用任何 DELETE；不触碰任何 MENU-* 菜单行；
-- 3) ID 冲突（同一 function_id 指向别的 URL）或 URL 冲突（同一 URL 被别的 function_id 占用）→ SIGNAL 中止，
--    绝不覆盖既有映射；
-- 4) 资源行与角色绑定均为 INSERT ... WHERE NOT EXISTS，可重复执行且幂等。
--
-- 执行方式：mysql CLI 可直接 source 本文件；程序化执行需按 DELIMITER 拆分。

USE `zo_wms`;
SET NAMES utf8mb4;

DROP PROCEDURE IF EXISTS `p_seed_s1_day0_ops_endpoints`;

DELIMITER //
CREATE PROCEDURE `p_seed_s1_day0_ops_endpoints`()
BEGIN
    DECLARE v_role_count INT DEFAULT 0;
    DECLARE v_probe VARCHAR(512);

    -- (1) 按 rolecode 动态取唯一角色 ID；不创建角色、不硬编码 ID。
    SELECT COUNT(*) INTO v_role_count FROM `t_s_role` WHERE `rolecode` = 'cg';
    IF v_role_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=cg';
    END IF;
    SELECT `ID` INTO @s1_cg_role_id FROM `t_s_role` WHERE `rolecode` = 'cg';

    SELECT COUNT(*) INTO v_role_count FROM `t_s_role` WHERE `rolecode` = 'ckjl';
    IF v_role_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=ckjl';
    END IF;
    SELECT `ID` INTO @s1_ckjl_role_id FROM `t_s_role` WHERE `rolecode` = 'ckjl';

    SELECT COUNT(*) INTO v_role_count FROM `t_s_role` WHERE `rolecode` = 'gly';
    IF v_role_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=gly';
    END IF;
    SELECT `ID` INTO @s1_gly_role_id FROM `t_s_role` WHERE `rolecode` = 'gly';

    SELECT COUNT(*) INTO v_role_count FROM `t_s_role` WHERE `rolecode` = 'insp_read';
    IF v_role_count <> 1 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: expected exactly one t_s_role row with rolecode=insp_read';
    END IF;
    SELECT `ID` INTO @s1_insp_read_role_id FROM `t_s_role` WHERE `rolecode` = 'insp_read';

    -- (3) ops-start：ID/URL 双向冲突检测（冲突即中止，不覆盖既有映射）。
    SET v_probe = NULL;
    SELECT `functionurl` INTO v_probe FROM `t_s_function`
        WHERE `ID` = 'FN-S1-OPS-START';
    IF v_probe IS NOT NULL AND v_probe <> '/outbound/s1/ops-start' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: FN-S1-OPS-START already maps to a different URL';
    END IF;
    SET v_probe = NULL;
    SELECT `ID` INTO v_probe FROM `t_s_function`
        WHERE `functionurl` = '/outbound/s1/ops-start'
          AND `ID` <> 'FN-S1-OPS-START' LIMIT 1;
    IF v_probe IS NOT NULL THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: /outbound/s1/ops-start already mapped to a different function id';
    END IF;

    -- (3) ops-snapshot：同样的双向冲突检测。
    SET v_probe = NULL;
    SELECT `functionurl` INTO v_probe FROM `t_s_function`
        WHERE `ID` = 'FN-S1-OPS-SNAPSHOT';
    IF v_probe IS NOT NULL AND v_probe <> '/outbound/s1/ops-snapshot' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: FN-S1-OPS-SNAPSHOT already maps to a different URL';
    END IF;
    SET v_probe = NULL;
    SELECT `ID` INTO v_probe FROM `t_s_function`
        WHERE `functionurl` = '/outbound/s1/ops-snapshot'
          AND `ID` <> 'FN-S1-OPS-SNAPSHOT' LIMIT 1;
    IF v_probe IS NOT NULL THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'seed aborted: /outbound/s1/ops-snapshot already mapped to a different function id';
    END IF;

    -- (4) 纯增量插入资源行（存在即跳过，不覆盖既有字段）。
    INSERT INTO `t_s_function`
        (`ID`, `functioniframe`, `functionlevel`, `functionname`, `functionorder`,
         `functionurl`, `parentfunctionid`, `functiontype`)
    SELECT 'FN-S1-OPS-START', NULL, 2, 'S1 作业开始上报（每日巡检）', '97',
           '/outbound/s1/ops-start', NULL, 1
    WHERE NOT EXISTS (SELECT 1 FROM `t_s_function` WHERE `ID` = 'FN-S1-OPS-START');

    INSERT INTO `t_s_function`
        (`ID`, `functioniframe`, `functionlevel`, `functionname`, `functionorder`,
         `functionurl`, `parentfunctionid`, `functiontype`)
    SELECT 'FN-S1-OPS-SNAPSHOT', NULL, 2, 'S1 作业水位快照（巡检数据源）', '98',
           '/outbound/s1/ops-snapshot', NULL, 1
    WHERE NOT EXISTS (SELECT 1 FROM `t_s_function` WHERE `ID` = 'FN-S1-OPS-SNAPSHOT');

    -- (4) 纯增量绑定 ops-start 的三个作业角色：只新增缺失绑定，保留既有其它角色不变。
    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-S1-OPS-START-CG', 'FN-S1-OPS-START', @s1_cg_role_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'FN-S1-OPS-START' AND `roleid` = @s1_cg_role_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-S1-OPS-START-CKJL', 'FN-S1-OPS-START', @s1_ckjl_role_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'FN-S1-OPS-START' AND `roleid` = @s1_ckjl_role_id);

    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-S1-OPS-START-GLY', 'FN-S1-OPS-START', @s1_gly_role_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'FN-S1-OPS-START' AND `roleid` = @s1_gly_role_id);

    -- (4) 纯增量绑定 ops-snapshot 给巡检只读服务角色。
    INSERT INTO `t_s_role_function` (`ID`, `functionid`, `roleid`)
    SELECT 'RF-S1-OPS-SNAP-INSP', 'FN-S1-OPS-SNAPSHOT', @s1_insp_read_role_id
    WHERE NOT EXISTS (
        SELECT 1 FROM `t_s_role_function`
        WHERE `functionid` = 'FN-S1-OPS-SNAPSHOT' AND `roleid` = @s1_insp_read_role_id);
END//
DELIMITER ;

CALL `p_seed_s1_day0_ops_endpoints`();
DROP PROCEDURE `p_seed_s1_day0_ops_endpoints`;
