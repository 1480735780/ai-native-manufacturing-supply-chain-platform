-- =====================================================================
-- S2-M0a · 场景 A0 月台并发锁锚表
-- 依据：wms-agent/docs/implement/S2_入库预约与智能上架Agent_代码实施设计文档_v2.1.md §2.4 主表 6
-- 口径：canonical_dock_id 统一归一为 ba_platform.id（DockKeyResolver 负责解析，
--       兼容调用方直接传 plat_id 或传 platform_code 两种存量写法）。
-- 幂等：全部 IF NOT EXISTS，可重复执行；不删不改任何存量对象。
-- 注意：与 wm_bin_lock_anchor（储位锚，属 j6/M0b）分属两张表；同一事务若需混锁，
--       必须先锁本表、再锁储位锚表，严禁反向（§3.3 跨类型锁锚全局序）。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `wm_dock_lock_anchor` (
    `warehouse_code`    VARCHAR(32) NOT NULL DEFAULT 'W01',
    `canonical_dock_id` VARCHAR(36) NOT NULL COMMENT '统一归一为 ba_platform.id(DockKeyResolver)',
    `version`           BIGINT      NOT NULL DEFAULT 1,
    `updated_at`        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `canonical_dock_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 场景A0月台并发锁锚表(落 MySQL zo_wms)';

-- 落地核对：应恰好返回 1 行
SELECT `table_name`, `engine`, `table_collation`, `table_comment`
  FROM `information_schema`.`tables`
 WHERE `table_schema` = DATABASE()
   AND `table_name` = 'wm_dock_lock_anchor';
