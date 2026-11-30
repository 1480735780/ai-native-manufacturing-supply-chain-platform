-- =============================================================================
-- M2 三方对账口径定稿草案（RECON_1 ~ RECON_3）—— 2026-12-01 修订版（MySQL）
-- 状态：**草案**。SQL 已在真实库 zo_wms@192.168.89.128 上用只读账号 wms_s1_ro 实跑过，
--       但**未写入任何调度器或仓储**，也未落迁移目录。
--
-- 2026-11-30 纠偏（上一版是 PG 版，作废）：
--   * 账本表在 **MySQL `zo_wms`**（`s1_stock_lot_balance` / `s1_stock_reservation_ledger`），
--     不在 PG `wms_agent`；设计文档 §3.1(2) 明确 `USE zo_wms`，归属 `wms-j6`。
--   * 列名按 §3.1(2)：`warehouse_code` / `location_code` / `pallet_id` / `physical_qty` /
--     `allocated_outbound_qty` / `reserved_high_qty` / `reserved_mid_qty` / `locked_temp_qty`。
--   * 上一版多出的 `agent_s1_stock_reservation`（RECON_4 载体）**设计文档没有这张表**，
--     预留即余额表上的 reserved_* 列，因此 RECON_4 撤销，见文末说明。
--
-- 口径总原则：
--   * 「账本」= `s1_stock_lot_balance`（M2 草案表，尚未建）
--   * 「业务真账」= `wv_stock`；「在途」= `wm_to_down_goods` 未回单行
--   * 数量比对必须引用生产只读采样批次；dev 的 `TEST-*` / `PROBE-*` 行不得作证据
--   * 任一偏移 != 0 → 该仓余额行 `reconcile_status='DRIFT_FROZEN'`，账本停止写入
-- =============================================================================

USE `zo_wms`;
SET NAMES utf8mb4;

-- =============================================================================
-- RECON_1：账本 ON_HAND 桶 vs 业务在库（wv_stock）
-- 口径：按 (location_code, cus_code) 聚合 `wv_stock.base_goodscount`
-- 为什么不用 kuctype：`wv_stock.kuctype` 是 GBK 字节按 latin1 读出（'åº“å­˜'），
--   任何中文等值过滤恒 0 行；储位编码是稳定 ASCII，可直接聚合。
-- 状态：**SQL 已实跑**（库存侧 6 行）；账本侧待建表后对拍。
-- =============================================================================
-- 账本侧（ON_HAND）
SELECT b.warehouse_code, b.cus_code, b.location_code,
       SUM(b.physical_qty)             AS ledger_on_hand,
       SUM(b.allocated_outbound_qty)   AS ledger_allocated
FROM s1_stock_lot_balance b
WHERE b.warehouse_code = %s AND b.storage_bucket = 'ON_HAND'
GROUP BY b.warehouse_code, b.cus_code, b.location_code
ORDER BY b.cus_code, b.location_code;

-- 业务侧
SELECT s.cus_code, s.ku_wei_bian_ma AS location_code,
       SUM(s.base_goodscount) AS stock_on_hand
FROM wv_stock s
WHERE s.cus_code IS NOT NULL
GROUP BY s.cus_code, s.ku_wei_bian_ma
ORDER BY s.cus_code, s.ku_wei_bian_ma;

-- 差异（MySQL 无 FULL JOIN，用 UNION ALL 模拟）
WITH ledger AS (
    SELECT cus_code, location_code, SUM(physical_qty) AS qty
    FROM s1_stock_lot_balance
    WHERE warehouse_code = %s AND storage_bucket = 'ON_HAND'
    GROUP BY cus_code, location_code
), stock AS (
    SELECT cus_code, ku_wei_bian_ma AS location_code, SUM(base_goodscount) AS qty
    FROM wv_stock
    WHERE cus_code IS NOT NULL
    GROUP BY cus_code, ku_wei_bian_ma
)
SELECT COALESCE(l.cus_code, s.cus_code)            AS cus_code,
       COALESCE(l.location_code, s.location_code)  AS location_code,
       COALESCE(l.qty, 0) AS ledger_qty,
       COALESCE(s.qty, 0) AS stock_qty,
       COALESCE(l.qty, 0) - COALESCE(s.qty, 0) AS diff_qty,
       CASE WHEN COALESCE(l.qty, 0) = COALESCE(s.qty, 0) THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM ledger l
LEFT JOIN stock s ON s.cus_code = l.cus_code AND s.location_code = l.location_code
WHERE COALESCE(l.qty, 0) <> COALESCE(s.qty, 0)
UNION ALL
SELECT s.cus_code, s.location_code, 0, s.qty, -s.qty, 'DRIFT'
FROM stock s
LEFT JOIN ledger l ON l.cus_code = s.cus_code AND l.location_code = s.location_code
WHERE l.cus_code IS NULL;

-- =============================================================================
-- RECON_2：换算旁路校验（捕获 C++ `AdjustlistDAO.cpp:148` 只改 goods_qua 未改 base_goodscount）
-- 设计文档 §6.6 原口径：`goods_qua × COALESCE(md_goods.chl_shl,1) = base_goodscount`
-- 状态：**主判定保留设计公式**（2026-11-30 D4 裁定）。
--   D4 裁定要点：保留 `goods_qua × chl_shl = base_goodscount`，
--   **不得因 dev 样本"巧合同单位"就剔除换算**。因此：
--     · 主判定 = 设计公式（下方 (A)）；
--     · 诊断项 = 同单位比较（下方 (B)），只记录不熔断，用来发现"公式恰好不成立"的批次；
--     · `chl_shl` 语义若最终与公式不符，**须走设计文档变更流程修订 §6.6**，而不是在实现里悄悄换公式。
--   D3 裁定（容忍度）：数量差异 **0 容忍** —— 任何非零差异 → 该批次 `DRIFT_FROZEN`（人工处置），
--   **不得自动抹平**（不得写 `UPDATE ... SET physical_qty = 业务值` 自动对平）。
--   已知风险（评审须记录）：dev 6 行里公式只成立 2 行、4 行 DRIFT 全在 `chl_shl=50` 的 RL001，
--   而同单位比较 6/6 成立。若生产只读采样同样大面积 DRIFT，按 D3 走人工处置通道，
--   不得据此自动改公式或自动放宽容忍度。
--   语义澄清方法（不靠拍脑袋）：取 1 个**已知箱规**（如 1 箱 = 12 瓶）的生产 SKU，
--   比对 `goods_qua` 与 `base_goodscount` 的比值是否等于箱规 —— 若等于则公式成立；
--   若两者相等则 `goods_qua` 已是基本单位，**先按 D3 冻结该批次并人工确认**，
--   再走设计文档变更流程修订 §6.6。
-- =============================================================================
-- (A) 设计文档主判定
SELECT s.ku_wei_bian_ma AS location_code, s.cus_code, s.goods_id,
       s.goods_qua, s.base_goodscount, COALESCE(g.chl_shl, 1) AS chl_shl,
       CAST(s.goods_qua AS DECIMAL(14,3)) * COALESCE(g.chl_shl, 1) AS converted,
       CASE WHEN CAST(s.goods_qua AS DECIMAL(14,3)) * COALESCE(g.chl_shl, 1)
                 = CAST(s.base_goodscount AS DECIMAL(14,3)) THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM wv_stock s
LEFT JOIN md_goods g ON g.shp_bian_ma = s.goods_id
WHERE s.goods_qua IS NOT NULL AND s.base_goodscount IS NOT NULL;

-- (B) 诊断项：同单位一致性（只记录，不触发熔断）
SELECT s.ku_wei_bian_ma AS location_code, s.cus_code, s.goods_id,
       s.goods_qua, s.base_goodscount,
       CASE WHEN CAST(s.goods_qua AS DECIMAL(14,3)) = CAST(s.base_goodscount AS DECIMAL(14,3))
            THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM wv_stock s
WHERE s.goods_qua IS NOT NULL AND s.base_goodscount IS NOT NULL;

-- (C) 近 2 小时被旁路改过的行（按 update_date 抓变更面，再逐行跑 A）
SELECT s.ku_wei_bian_ma AS location_code, s.cus_code, s.goods_id, s.goods_pro_data,
       s.goods_qua, s.base_goodscount, s.update_date
FROM wv_stock s
WHERE s.update_date >= DATE_SUB(NOW(), INTERVAL 2 HOUR);

-- =============================================================================
-- RECON_3：在途一致性（已下架未回单）
-- 口径：`wm_to_down_goods` 中没有 `wm_notice_conf` 回单的行 = 在途
-- 状态：**SQL 可跑通，但 dev 不可取证**——46 行里 4 行是真实单、其余为 `TEST-DOWN-*`，
--       且 `order_id` 46/46 为 NULL；污染标记列是 `id`（不是 order_id）。
-- =============================================================================
-- 业务侧
SELECT d.cus_code, d.ku_wei_bian_ma AS location_code,
       COUNT(*) AS down_rows,
       SUM(CASE WHEN c.wm_notice_id IS NULL THEN 1 ELSE 0 END)     AS in_transit_rows,
       SUM(CASE WHEN c.wm_notice_id IS NOT NULL THEN 1 ELSE 0 END) AS confirmed_rows
FROM wm_to_down_goods d
LEFT JOIN wm_notice_conf c ON c.wm_notice_id = d.order_id
WHERE d.id NOT LIKE 'TEST-%' AND d.id NOT LIKE 'PROBE-%'
  AND d.cus_code IS NOT NULL
GROUP BY d.cus_code, d.ku_wei_bian_ma
ORDER BY d.cus_code, d.ku_wei_bian_ma;

-- 账本侧（IN_TRANSIT 桶）
SELECT b.cus_code, b.location_code, SUM(b.physical_qty) AS ledger_in_transit
FROM s1_stock_lot_balance b
WHERE b.warehouse_code = %s AND b.storage_bucket = 'IN_TRANSIT'
GROUP BY b.cus_code, b.location_code;

-- =============================================================================
-- 【撤销】RECON_4「预留池 vs 账本 RESERVED 桶」
-- 上一版依据 `agent_s1_stock_reservation`，但设计文档 §3.1(2) 只有余额表与流水表，
-- 预留就是余额表上的 `reserved_high_qty` / `reserved_mid_qty` / `locked_temp_qty`。
-- 因此不存在「预留池 ↔ 账本」两套数据源，无需对账；
-- 改为**守恒自检**（可进调度，无需新表）：
-- =============================================================================
SELECT b.warehouse_code, b.cus_code, b.location_code, b.pallet_id,
       b.physical_qty, b.reserved_high_qty, b.reserved_mid_qty, b.locked_temp_qty,
       b.allocated_outbound_qty,
       (b.reserved_high_qty + b.reserved_mid_qty + b.locked_temp_qty + b.allocated_outbound_qty) AS occupied,
       CASE WHEN (b.reserved_high_qty + b.reserved_mid_qty + b.locked_temp_qty + b.allocated_outbound_qty)
                 <= b.physical_qty THEN 'OK' ELSE 'VIOLATED' END AS conserve_check,
       CASE WHEN b.storage_bucket = 'ON_HAND' THEN 'OK' ELSE 'BUCKET_HAS_RESERVATION' END AS bucket_check
FROM s1_stock_lot_balance b
WHERE b.warehouse_code = %s;

-- =============================================================================
-- 漂移熔断与容忍度（2026-11-30 D3 裁定：数量 0 容忍）
--   RECON_1 基本单位数量绝对差 = 0                  → OK
--   RECON_2 设计公式绝对差 = 0（D4：主判定保留公式）  → OK
--   RECON_3 行级数量差异 = 0                        → OK
--   守恒自检 VIOLATED = 0、IN_TRANSIT 桶无预留 → OK
--   任一项 DRIFT → 该仓全部余额行 reconcile_status='DRIFT_FROZEN'（写回余额表，不新建表）；
--                  → 账本写入 fail-closed，只允许对账与人工处置
--   **D3 裁定：基本单位数量 0 容忍** —— 任何非零差异即冻结对应批次/储位/托盘/批次，
--     走人工处置（生成 `RECONCILE_FIX` 对冲流水 + 修正）；
--     **不得自动抹平**（禁止 `UPDATE s1_stock_lot_balance SET physical_qty = 业务真账值`）。
--     货值金额口径另有 D6 裁定（见 §M2-freeze-checklist）：金额误差走 TBD-4 货值口径，
--     **不参与数量熔断**，两者不得混算。
--   解除：人工确认后按窗口重跑，连续 2 次 OK 才解冻（滞回与 §4.1 总闸同构）
--   注：设计文档没有 reconcile_run 表；本次结论写回 `s1_stock_lot_balance.reconcile_status`，
--       明细进 `s1_stock_reservation_ledger(op_type='RECONCILE_FIX')`，不擅增表。
-- =============================================================================

-- =============================================================================
-- 实测记录（2026-11-30，只读账号 wms_s1_ro，zo_wms@192.168.89.128:3306）
--   1) RECON_1 库存侧聚合 → 6 行（KW-A-01/1250/120、KW-A-01/710500/150、
--      KW-A-02/1250/80、KW-B-01/1250/60、KW-C-01/710500/40、KW-D-01/X00001/90）
--   2) RECON_2 → join 键 `wv_stock.goods_id = md_goods.shp_bian_ma` 6 行 joined，
--      设计公式 2 MATCH / 4 DRIFT（DRIFT 全为 chl_shl=50 的 RL001）；
--      同单位比较 6/6 MATCH。`wv_stock.shp_bian_ma` 列不存在。
--   3) RECON_3 → 5 组，其中 42 行 `TEST-DOWN-*`（cus_code/ku_wei_bian_ma 全 NULL），
--      4 行真实单；`order_id` 46/46 为 NULL → 回单判定在 dev 无区分度
--   4) 批次左连接：`wv_stock ← wm_in_qm_i`（按 cus_code+goods_id+bin_id）6 行全 unmatched；
--      `← wm_om_qm_i` 同为 6 行全 unmatched → dev 没有真实「库存 ↔ 批次」关联
--   5) 非空率：`wv_stock.base_goodscount` 6/6；`wm_to_up_goods.base_goodscount` 13/13 NULL；
--      `wm_to_down_goods.base_goodscount` 46/46 NULL
--   6) 污染标记列：`wm_to_up_goods.id='TEST-UP-0-*'`、`wm_to_down_goods.id='TEST-DOWN-0-*'`
-- =============================================================================
