USE `zo_wms`;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- F-047 / M2 切片 8：出库单终态白名单表（归属 wms-j7-outgoodsmanage）
--
-- 依据：设计文档 v2.3-rc1 附录 F §4.2；M2 会签 Q2 与
--       harness/plans/M2-om-sta-whitelist-draft.md（方案 A，84 行草案）
-- 语义：**默认拒绝**。DEDUCT（复核后扣减在途实物）只在终态命中
--       effect='DEDUCT_ALLOW' 时发生；命中 'DEDUCT_DENY' 一律不扣减实物，
--       且**禁止先扣后冲正**（硬规则 D3：0 容忍）。
-- 优先级：仓库专属行(warehouse_code 非空) > 全局行(warehouse_code='')；
--         同层级内 DENY 优先于 ALLOW（即使有人把作废类错配进 ALLOW 也不扣减）。
-- 归属改造项：R6（本表此前只有草案、未建表、代码用常量兜底）。
--
-- 种子说明：下面 7 行是从 `S1DeductLedgerHook` 的常量桶原样搬进表，
--          **行为与改造前完全一致**（ALLOW 仍只有 `复核完成` 一个字面量）。
--          搬表的目的不是放宽，而是让业务方能在不改代码的前提下维护枚举，
--          并给 R6 一个可验收的落点。种子用 INSERT IGNORE，可重复执行。
--          若业务方后续要新增 ALLOW 行，必须同时填 require_qty_src，
--          否则该行只能用于说明、不得用于扣减（校验见
--          S1OmStaWhitelistResolver#isAllowed 的 allowRequiresQtySrc 判定）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `md_om_sta_whitelist` (
    `warehouse_code`   VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '空串=全局规则；非空=仓库专属规则(优先于全局)',
    `om_sta`           VARCHAR(64)  NOT NULL COMMENT '出库单终态字面量(wm_om_notice_h.om_sta)',
    `effect`           VARCHAR(16)  NOT NULL COMMENT 'DEDUCT_ALLOW=允许扣减在途实物 | DEDUCT_DENY=禁止扣减',
    `require_qty_src`  VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'DEDUCT_ALLOW 必填：数量口径来源(本仓固定 base_goodscount；留空则该行不生效)',
    `effective_from`   DATETIME(3)  NULL COMMENT 'NULL=立即生效',
    `effective_to`     DATETIME(3)  NULL COMMENT 'NULL=长期有效；非空=到期后不再命中',
    `remark`           VARCHAR(255) NOT NULL DEFAULT '' COMMENT '证据来源/维护人',
    `created_at`       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `om_sta`),
    KEY `idx_om_sta_lookup` (`om_sta`, `effective_to`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='S1 M2 出库单终态白名单(默认拒绝；DEDUCT 扣减在途实物前的唯一放行依据)';

-- 种子 1/7：唯一可证据化的允许终态。
-- 证据：LoadCheckServiceImpl:56（OM_STA_REVIEWED 常量）与 LoadCheckMapper.xml:13
--       （复核写入该字面量的 SQL）。本仓再无第二个有代码或真库证据的允许终态。
INSERT IGNORE INTO `md_om_sta_whitelist`
    (`warehouse_code`, `om_sta`, `effect`, `require_qty_src`, `remark`)
VALUES
    ('', '复核完成', 'DEDUCT_ALLOW', 'base_goodscount',
     'F-047 种子：LoadCheckServiceImpl:56 / LoadCheckMapper.xml:13；方案 A 认定等同于出库确认完成');

-- 种子 2~7：作废类终态。措辞与改造前 S1DeductLedgerHook.DENIED_OM_STA 完全一致，
-- 不擅自扩充字典。显式落表是为了让"拒绝优先"在表层面也可见、可运维。
INSERT IGNORE INTO `md_om_sta_whitelist`
    (`warehouse_code`, `om_sta`, `effect`, `remark`)
VALUES
    ('', '已删除', 'DEDUCT_DENY', 'F-047 种子：zowms_views.sql:47；作废类一律不扣减且禁止先扣后冲正'),
    ('', '作废',   'DEDUCT_DENY', 'F-047 种子：作废类语义，沿用改造前常量桶'),
    ('', '已作废', 'DEDUCT_DENY', 'F-047 种子：作废类语义，沿用改造前常量桶'),
    ('', '取消',   'DEDUCT_DENY', 'F-047 种子：取消类语义，沿用改造前常量桶'),
    ('', '已取消', 'DEDUCT_DENY', 'F-047 种子：取消类语义，沿用改造前常量桶'),
    ('', '已驳回', 'DEDUCT_DENY', 'F-047 种子：驳回类语义，沿用改造前常量桶');

-- 待业务回答（草案 §5，本迁移不预置任何行，避免凭空造事实）：
--   * `已发运` / `已回单` / `已装车` / `已完成` 在 `om_sta` 里到底是否存在、对应哪个字段
--     —— 无代码与真库证据，**一律不进表**，查询时按"默认拒绝"处理；
--   * `复核完成` 是否等同于"实物已离库"（方案 A 是待会签的临时认定，见 F-046 未验证边界）。
--
-- 灰度开关：本表只在 `s1.ledger.enabled=true` 时才有意义（账本关闭时钩子直接跳过）；
--          表空或不可读时 S1OmStaWhitelistResolver 回退到代码常量桶并打 WARN，
--          因此"建表但未装载"不会静默放行、也不会静默全拒。
