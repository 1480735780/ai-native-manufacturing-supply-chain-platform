-- =============================================================================
-- M2 三方对账口径定稿草案（RECON_1 ~ RECON_4）—— 2026-11-30
-- 状态：**草案**。每条 SQL 都在真实库 zo_wms@192.168.89.128 上用只读账号
--       wms_s1_ro 实跑过（命令与实测结果见文末「实测记录」），但**尚未写入任何
--       调度器或仓储**，也不落迁移目录。
-- 依据：harness/evidence/M2-freeze-pre-review.md（F-1~F-4）、
--       harness/plans/M2-appendix-F-revision-draft.md、
--       harness/plans/M2-ledger-ddl-draft-V023.sql（agent_s1_stock_reconcile_run 载体）
--
-- 口径总原则：
--   * 「账本」= wms_agent.agent_s1_stock_lot_balance（M2 草案表，尚未建）
--   * 「库存」= wv_stock（业务侧真账）
--   * 任何数量比对都必须引用生产只读采样批次；dev 的 TEST-*/PROBE-* 行不得作证据
--   * 出现 DRIFT → 该仓 agent_s1_stock_lot_balance.reconcile_status = 'DRIFT_FROZEN'，账本停止写入
-- =============================================================================


-- =============================================================================
-- RECON_1：账本 ON_HAND 桶 vs 业务在库（wv_stock）
-- 口径：按 (ku_wei_bian_ma, cus_code) 聚合 wv_stock.base_goodscount
-- 为什么不用 kuctype：wv_stock.kuctype 存的是 GBK 字节（按 latin1 读出为
--   'åº“å­˜'），任何中文等值过滤恒 0 行（F-3）。储位编码 ku_wei_bian_ma 是
--   稳定 ASCII，可直接聚合。
-- 状态：**已实跑通过**（6 行，见实测记录 2）
-- =============================================================================
-- 账本侧
SELECT b.warehouse, b.cus_code, b.ku_wei_bian_ma,
       SUM(b.qty_on_hand) AS ledger_on_hand
FROM wms_agent.agent_s1_stock_lot_balance b
WHERE b.warehouse = %s
GROUP BY b.warehouse, b.cus_code, b.ku_wei_bian_ma
ORDER BY b.cus_code, b.ku_wei_bian_ma;

-- 业务侧
SELECT s.cus_code, s.ku_wei_bian_ma,
       SUM(s.base_goodscount) AS stock_on_hand
FROM wv_stock s
WHERE s.cus_code IS NOT NULL
GROUP BY s.cus_code, s.ku_wei_bian_ma
ORDER BY s.cus_code, s.ku_wei_bian_ma;

-- 差异（FULL OUTER JOIN 语义用 UNION ALL 模拟，MySQL 无 FULL JOIN）
WITH ledger AS (
    SELECT cus_code, ku_wei_bian_ma, SUM(qty_on_hand) AS qty
    FROM wms_agent.agent_s1_stock_lot_balance
    WHERE warehouse = %s
    GROUP BY cus_code, ku_wei_bian_ma
), stock AS (
    SELECT cus_code, ku_wei_bian_ma, SUM(base_goodscount) AS qty
    FROM wv_stock
    WHERE cus_code IS NOT NULL
    GROUP BY cus_code, ku_wei_bian_ma
)
SELECT COALESCE(l.cus_code, s.cus_code)      AS cus_code,
       COALESCE(l.ku_wei_bian_ma, s.ku_wei_bian_ma) AS ku_wei_bian_ma,
       COALESCE(l.qty, 0) AS ledger_qty,
       COALESCE(s.qty, 0) AS stock_qty,
       COALESCE(l.qty, 0) - COALESCE(s.qty, 0) AS diff_qty,
       CASE WHEN COALESCE(l.qty, 0) = COALESCE(s.qty, 0) THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM ledger l
LEFT JOIN stock s ON s.cus_code = l.cus_code AND s.ku_wei_bian_ma = l.ku_wei_bian_ma
WHERE COALESCE(l.qty, 0) <> COALESCE(s.qty, 0)
UNION ALL
SELECT s.cus_code, s.ku_wei_bian_ma, 0, s.qty, -s.qty, 'DRIFT'
FROM stock s
LEFT JOIN ledger l ON l.cus_code = s.cus_code AND l.ku_wei_bian_ma = s.ku_wei_bian_ma
WHERE l.cus_code IS NULL;


-- =============================================================================
-- RECON_2：换算旁路校验（goods_qua × 换算率 vs base_goodscount）
-- 状态：**口径未定，需评审会裁定**。附录 F 原表达式在本库 6 行里只有 2 行成立。
--
-- 候选口径与实测：
--   (A) goods_qua × md_goods.chl_shl = base_goodscount      → 2/6 MATCH，4 行 DRIFT
--   (B) goods_qua × wv_stock.chl_shl = base_goodscount      → 与 (A) 同结果（两处 chl_shl 值一致）
--   (C) goods_qua = base_goodscount（同单位直接比较）          → 6/6 MATCH
--
-- 实测细节（DRIFT 全部集中在 chl_shl=50 的「牛羊肉半成品」）：
--   KW-A-01/710500/RL001  goods_qua=150 base_goodscount=150 chl_shl=50 → (A) 7500≠150 DRIFT
--   KW-B-01/1250/RL001    goods_qua=60  base_goodscount=60  chl_shl=50 → (A) 3000≠60  DRIFT
--   KW-C-01/710500/RL001  goods_qua=40  base_goodscount=40  chl_shl=50 → (A) 2000≠40  DRIFT
--   KW-D-01/X00001/RL001  goods_qua=90  base_goodscount=90  chl_shl=50 → (A) 4500≠90  DRIFT
--   KW-A-01/1250/123456789 与 KW-A-02/1250/123456789：chl_shl=1，(A) MATCH
-- 注：两处 chl_shl（wv_stock 与 md_goods）值一致，且 goods_unit 与 base_unit 同为
--   '支'/'瓶'，说明 chl_shl 更像「包装规格换算」而非「基础单位换算」——与附录 F
--   的假设不一致。**评审会须确认 chl_shl 的业务语义与 base_goodscount 的定义**，
--   在此之前 RECON_2 不得作为漂移熔断的触发项。
-- 建议（待裁定）：先按 (C) 做「同单位一致性」检查并把 (A) 降级为告警项。
-- =============================================================================
-- (A) 附录 F 原口径
SELECT s.ku_wei_bian_ma, s.cus_code, s.goods_id, s.goods_qua, s.base_goodscount,
       COALESCE(g.chl_shl, 1) AS chl_shl,
       CAST(s.goods_qua AS DECIMAL(14,3)) * COALESCE(g.chl_shl,1) AS converted,
       CASE WHEN CAST(s.goods_qua AS DECIMAL(14,3)) * COALESCE(g.chl_shl,1)
                 = CAST(s.base_goodscount AS DECIMAL(14,3)) THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM wv_stock s
LEFT JOIN md_goods g ON g.shp_bian_ma = s.goods_id
WHERE s.goods_qua IS NOT NULL AND s.base_goodscount IS NOT NULL;

-- (C) 同单位一致性
SELECT s.ku_wei_bian_ma, s.cus_code, s.goods_id, s.goods_qua, s.base_goodscount,
       CASE WHEN CAST(s.goods_qua AS DECIMAL(14,3)) = CAST(s.base_goodscount AS DECIMAL(14,3))
            THEN 'MATCH' ELSE 'DRIFT' END AS verdict
FROM wv_stock s
WHERE s.goods_qua IS NOT NULL AND s.base_goodscount IS NOT NULL;


-- =============================================================================
-- RECON_3：在途一致性（已下架未回单）
-- 口径：wm_to_down_goods 中没有 wm_notice_conf 回单的行 = 在途
-- 状态：**SQL 可跑通，但 dev 不可取证**（见下）
-- dev 实测：46 行里 42 行 id='TEST-DOWN-0-*'（合成行，cus_code/ku_wei_bian_ma 全 NULL），
--           其余 4 行是真实单；**且 order_id 全为 NULL** → NOT EXISTS 回单判定
--           在 dev 上恒为「全部在途」，没有区分度。
-- 污染识别列：**`id`**（TEST-DOWN-0-* 在这一列，不是 order_id —— order_id 全 NULL）
-- =============================================================================
SELECT d.cus_code, d.ku_wei_bian_ma,
       COUNT(*) AS down_rows,
       SUM(CASE WHEN c.wm_notice_id IS NULL THEN 1 ELSE 0 END) AS in_transit_rows,
       SUM(CASE WHEN c.wm_notice_id IS NOT NULL THEN 1 ELSE 0 END) AS confirmed_rows
FROM wm_to_down_goods d
LEFT JOIN wm_notice_conf c ON c.wm_notice_id = d.order_id
WHERE d.id NOT LIKE 'TEST-%' AND d.id NOT LIKE 'PROBE-%'
  AND d.cus_code IS NOT NULL
GROUP BY d.cus_code, d.ku_wei_bian_ma
ORDER BY d.cus_code, d.ku_wei_bian_ma;

-- 账本侧对拍（IN_TRANSIT 桶）
SELECT b.cus_code, b.ku_wei_bian_ma, SUM(b.qty_in_transit) AS ledger_in_transit
FROM wms_agent.agent_s1_stock_lot_balance b
WHERE b.warehouse = %s
GROUP BY b.cus_code, b.ku_wei_bian_ma;


-- =============================================================================
-- RECON_4：预留池 vs 账本 RESERVED 桶
-- 口径：agent_s1_stock_reservation 中 reserve_state='HELD' 的 qty 之和
--       = 账本 qty_reserved 之和
-- 状态：**口径可写，但载体未建**（agent_s1_stock_reservation 与
--       agent_s1_stock_lot_balance 都还是草案表）
-- 高门槛池隔离附加校验：is_high_gate=true 的预留不得来自 UNKNOWN 渠道
--   （DDL 层已有 chk_reservation_high_gate_channel 兜底，这里做运营侧核对）
-- =============================================================================
SELECT r.cus_code, r.goods_id, r.goods_batch, r.bin_id,
       SUM(r.qty) AS reserved_qty
FROM wms_agent.agent_s1_stock_reservation r
WHERE r.warehouse = %s AND r.reserve_state = 'HELD'
GROUP BY r.cus_code, r.goods_id, r.goods_batch, r.bin_id;

SELECT r.cus_code, r.channel_code, r.is_high_gate, COUNT(*) AS cnt
FROM wms_agent.agent_s1_stock_reservation r
WHERE r.warehouse = %s AND r.reserve_state = 'HELD' AND r.is_high_gate = TRUE
GROUP BY r.cus_code, r.channel_code, r.is_high_gate;

SELECT b.cus_code, b.goods_id, b.goods_batch, b.bin_id,
       SUM(b.qty_reserved) AS ledger_reserved
FROM wms_agent.agent_s1_stock_lot_balance b
WHERE b.warehouse = %s
GROUP BY b.cus_code, b.goods_id, b.goods_batch, b.bin_id;


-- =============================================================================
-- 漂移熔断与容忍度（评审会需裁定数值）
-- 建议（草案，待裁）：
--   RECON_1 绝对差 ≤ 0 且相对差 ≤ 0.5%  → OK
--   RECON_2 一致性口径下绝对差 ≤ 0       → OK（换算口径裁定前只告警不熔断）
--   RECON_3 行级差异 = 0                  → OK
--   RECON_4 绝对差 ≤ 0                    → OK
--   任一项 DRIFT → 写 agent_s1_stock_reconcile_run(reconcile_status='DRIFT')
--                  并把该仓全部余额行 reconcile_status 置 'DRIFT_FROZEN'
--                  → 账本写入被拒（PolicyProvider fail-closed），只允许对账与人工处置
--   解除：人工确认后按窗口重跑三项对账，连续 2 次 OK 才解冻（滞回，与 §4.1 总闸同构）
-- =============================================================================

-- =============================================================================
-- 实测记录（2026-11-30，只读账号 wms_s1_ro，zo_wms@192.168.89.128:3306）
--   1) RECON_1 库存侧聚合 → 6 行（KW-A-01/1250/120、KW-A-01/710500/150、
--      KW-A-02/1250/80、KW-B-01/1250/60、KW-C-01/710500/40、KW-D-01/X00001/90）
--   2) RECON_2 join 键 wv_stock.goods_id = md_goods.shp_bian_ma → 6 行 joined、
--      2 MATCH / 4 DRIFT；join 键 wv_stock.shp_bian_ma 不存在（该列没有）
--   3) RECON_3 → 5 组，其中 42 行为 TEST-DOWN-*（cus_code/ku_wei_bian_ma 全 NULL），
--      4 行为真实单；order_id 46/46 为 NULL
--   4) 批次左连接覆盖：wv_stock ← wm_in_qm_i（按 cus_code+goods_id+bin_id）
--      6 行全 unmatched；← wm_om_qm_i 同为 6 行全 unmatched
--      → dev 环境没有任何真实的「库存 ↔ 批次」关联，批次维度须等生产只读数据
--   5) 数量列非空率：wv_stock.base_goodscount 6/6 非空；
--      wm_to_up_goods.base_goodscount 13/13 为 NULL；wm_to_down_goods 46/46 为 NULL
--   6) 污染标记列：wm_to_up_goods.id='TEST-UP-0-*'、wm_to_down_goods.id='TEST-DOWN-0-*'
--      （两表的 order_id / wm_to_up_id 全为 NULL）
-- =============================================================================
