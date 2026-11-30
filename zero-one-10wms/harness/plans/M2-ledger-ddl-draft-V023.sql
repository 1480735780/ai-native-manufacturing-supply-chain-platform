-- =============================================================================
-- M2 库存账本 DDL 草案（V023+）—— 2026-11-30
-- 状态：**草案。未纳入迁移目录，不会被执行。**
--   评审通过后，落位到 zero-one-10wms/wms-agent/app/scan/migrations/
--   V023__s1_stock_ledger.up.sql / .down.sql，并把 tests/test_s1_migrations.py
--   的断言范围从 V013-V022 扩到 V013-V023。
-- 依据：harness/evidence/M2-freeze-pre-review.md（31 项预审）、
--       harness/plans/M2-appendix-F-revision-draft.md（附录 F 修订草案）
-- 关联：harness/plans/M2-reconciliation-sql-draft.sql（对账口径）、harness/plans/M2-freeze-checklist.md
--
-- 设计约束（来自设计文档 §6.6 附录 F / §4.3）：
--   * 账本只追加不修改（审计不可删）→ 流水表无 UPDATE/DELETE 路径，只靠权限与不写代码保证。
--   * 幂等：业务幂等键 uk_ledger_biz_idem + 调用方重放键 uk_ledger_idem（双保险）。
--   * 双边原子性：流水 INSERT 与余额 UPDATE 必须同一事务（同连接、同一事务边界）。
--   * 守恒：chk_lot_qty_conserve 约束「已占用 + 已锁定 ≤ 在库 + 在途」，余额非负。
--   * 影子与真实隔离：M1a 影子卡不写账本；账本写入只允许 execution_mode='live' 的策略通道。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 批次余额表（桶化余额，单行即一个批次在一个储位上的余额）
--    键：warehouse + cus_code + goods_id + goods_batch + bin_id（双键定义待评审裁定，见草案 §四 1.1）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_stock_lot_balance (
    balance_id        BIGSERIAL PRIMARY KEY,
    warehouse         TEXT        NOT NULL,
    cus_code          TEXT        NOT NULL,          -- 货主（md_cus.ke_hu_bian_ma）
    goods_id          TEXT        NOT NULL,          -- 商品编码；md_goods 无 goods_id，join 走 shp_bian_ma
    goods_batch       TEXT        NOT NULL,          -- 批次；事实源 wm_to_up_goods.goods_batch
    bin_id            TEXT        NOT NULL,          -- 物理储位主键（待评审：是否改用 ku_wei_bian_ma）
    ku_wei_bian_ma    TEXT        NOT NULL DEFAULT '',  -- 储位业务编码，冗余展示用
    pallet_id         TEXT        NOT NULL DEFAULT '',  -- 托盘号；双键定义待评审裁定
    unit_code         TEXT        NOT NULL DEFAULT '',  -- 计量单位（wv_stock.base_unit）
    qty_on_hand       NUMERIC(18,3) NOT NULL DEFAULT 0,   -- 在库
    qty_reserved      NUMERIC(18,3) NOT NULL DEFAULT 0,   -- 已占用（ALLOCATE 未上架）
    qty_locked        NUMERIC(18,3) NOT NULL DEFAULT 0,   -- 已锁定（M2 硬锁，M3 才实际启用）
    qty_in_transit    NUMERIC(18,3) NOT NULL DEFAULT 0,   -- 在途
    reconcile_status  TEXT        NOT NULL DEFAULT 'OK',   -- OK / DRIFT / DRIFT_FROZEN
    policy_version    TEXT        NOT NULL DEFAULT '',
    policy_hash       TEXT        NOT NULL DEFAULT '',
    version           BIGINT      NOT NULL DEFAULT 0,      -- CAS 版本号，乐观并发
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_lot_balance_key
        UNIQUE (warehouse, cus_code, goods_id, goods_batch, bin_id),
    CONSTRAINT chk_lot_qty_nonnegative
        CHECK (qty_on_hand >= 0 AND qty_reserved >= 0 AND qty_locked >= 0 AND qty_in_transit >= 0),
    -- 守恒：已占用 + 已锁定 不得超过 在库 + 在途；违反即说明账本被写坏，必须拒绝入库而不是事后修
    CONSTRAINT chk_lot_qty_conserve
        CHECK (qty_reserved + qty_locked <= qty_on_hand + qty_in_transit),
    CONSTRAINT chk_lot_reconcile_status
        CHECK (reconcile_status IN ('OK', 'DRIFT', 'DRIFT_FROZEN'))
);
CREATE INDEX IF NOT EXISTS idx_lot_balance_warehouse
    ON wms_agent.agent_s1_stock_lot_balance (warehouse, cus_code, reconcile_status);
CREATE INDEX IF NOT EXISTS idx_lot_balance_goods
    ON wms_agent.agent_s1_stock_lot_balance (warehouse, goods_id, goods_batch);

-- ---------------------------------------------------------------------------
-- 2. 账本流水表（只追加；不可变；审计不可删）
--    桶：ON_HAND / RESERVED / LOCKED / IN_TRANSIT
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_stock_lot_ledger (
    ledger_id         BIGSERIAL PRIMARY KEY,
    warehouse         TEXT        NOT NULL,
    biz_type          TEXT        NOT NULL,   -- PUTAWAY/ALLOCATE/RELEASE/TRANSFER_OUT/TRANSFER_IN/TRANSFER_REVERT/DEDUCT/REVERSE/ADJUST
    biz_id            TEXT        NOT NULL,   -- 业务单号：om_notice_id / im_notice_id / order_id / wm_notice_id / wm_to_up_id
    biz_line_id       TEXT        NOT NULL DEFAULT '',
    action_seq        INTEGER     NOT NULL DEFAULT 1,   -- 同一业务单同一桶内的合法多次动作序号
    idempotency_key   TEXT        NOT NULL,   -- 调用方重放键（幂等兜底）
    bucket            TEXT        NOT NULL,
    cus_code          TEXT        NOT NULL,
    goods_id          TEXT        NOT NULL,
    goods_batch       TEXT        NOT NULL,
    bin_id            TEXT        NOT NULL,
    ku_wei_bian_ma    TEXT        NOT NULL DEFAULT '',
    pallet_id         TEXT        NOT NULL DEFAULT '',
    unit_code         TEXT        NOT NULL DEFAULT '',
    qty_delta         NUMERIC(18,3) NOT NULL,
    cause_reason      TEXT        NOT NULL DEFAULT '',   -- 驳回归因（DATA_ERROR/RULE_ERROR/SITE_SPECIAL/MODEL_ERROR）
    action_code       TEXT        NOT NULL DEFAULT '',   -- S1 动作码
    decision_mode     TEXT        NOT NULL DEFAULT '',   -- MANUAL_CONSERVATIVE / AUTO / ...
    policy_version    TEXT        NOT NULL DEFAULT '',
    policy_hash       TEXT        NOT NULL DEFAULT '',
    trace_id          TEXT        NOT NULL DEFAULT '',   -- 审计字段，评审会需定义（预审 8.4）
    occurred_at       TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- 业务幂等：同一业务单同一行同一桶的同一动作序号只能入账一次
    CONSTRAINT uk_ledger_biz_idem
        UNIQUE (warehouse, biz_type, biz_id, biz_line_id, bucket, action_seq),
    -- 重放幂等：调用方用同一 idempotency_key 重试不会二次入账
    CONSTRAINT uk_ledger_idem
        UNIQUE (warehouse, idempotency_key),
    CONSTRAINT chk_ledger_bucket
        CHECK (bucket IN ('ON_HAND', 'RESERVED', 'LOCKED', 'IN_TRANSIT')),
    CONSTRAINT chk_ledger_qty_nonzero
        CHECK (qty_delta <> 0)
);
CREATE INDEX IF NOT EXISTS idx_ledger_lot
    ON wms_agent.agent_s1_stock_lot_ledger (warehouse, cus_code, goods_id, goods_batch, bin_id);
CREATE INDEX IF NOT EXISTS idx_ledger_occurred
    ON wms_agent.agent_s1_stock_lot_ledger (warehouse, occurred_at);
CREATE INDEX IF NOT EXISTS idx_ledger_trace
    ON wms_agent.agent_s1_stock_lot_ledger (warehouse, trace_id);

-- ---------------------------------------------------------------------------
-- 3. 预留池表（硬预留；M2 只建结构，实际锁定动作属 M3）
--    高门槛池隔离：is_high_gate=true 的预留只能来自 JD/TMALL 渠道；
--    UNKNOWN 渠道不得跨池消耗高门槛预留（由 PolicyProvider 侧拒绝 + 本约束兜底）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_stock_reservation (
    reservation_id    TEXT        PRIMARY KEY,
    warehouse         TEXT        NOT NULL,
    cus_code          TEXT        NOT NULL,
    goods_id          TEXT        NOT NULL,
    goods_batch       TEXT        NOT NULL,
    bin_id            TEXT        NOT NULL,
    qty               NUMERIC(18,3) NOT NULL,
    unit_code         TEXT        NOT NULL DEFAULT '',
    reserve_state     TEXT        NOT NULL DEFAULT 'HELD',  -- HELD/RELEASED/CONSUMED/EXPIRED
    channel_code      TEXT        NOT NULL DEFAULT 'UNKNOWN',  -- JD/TMALL/OTHER/UNKNOWN
    is_high_gate      BOOLEAN     NOT NULL DEFAULT FALSE,
    expires_at        TIMESTAMPTZ,
    source_ledger_id  BIGINT,
    policy_version    TEXT        NOT NULL DEFAULT '',
    policy_hash       TEXT        NOT NULL DEFAULT '',
    decision_mode     TEXT        NOT NULL DEFAULT '',
    trace_id          TEXT        NOT NULL DEFAULT '',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    released_at       TIMESTAMPTZ,
    CONSTRAINT chk_reservation_qty
        CHECK (qty >= 0),
    CONSTRAINT chk_reservation_state
        CHECK (reserve_state IN ('HELD', 'RELEASED', 'CONSUMED', 'EXPIRED')),
    CONSTRAINT chk_reservation_channel
        CHECK (channel_code IN ('JD', 'TMALL', 'OTHER', 'UNKNOWN')),
    -- 高门槛预留必须来自明确的高门槛渠道，不允许 UNKNOWN 占用高门槛池
    CONSTRAINT chk_reservation_high_gate_channel
        CHECK (is_high_gate = FALSE OR channel_code IN ('JD', 'TMALL')),
    -- 释放后必须留释放时间，便于审计追溯
    CONSTRAINT chk_reservation_released_at
        CHECK (reserve_state <> 'RELEASED' OR released_at IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS idx_reservation_hold
    ON wms_agent.agent_s1_stock_reservation (warehouse, cus_code, goods_id, goods_batch, reserve_state);
CREATE INDEX IF NOT EXISTS idx_reservation_expiry
    ON wms_agent.agent_s1_stock_reservation (warehouse, expires_at);

-- ---------------------------------------------------------------------------
-- 4. 对账运行表（漂移熔断载体：任一对账项 DRIFT → 该仓 reconcile_status=DRIFT_FROZEN，停止账本写入）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_stock_reconcile_run (
    run_id            BIGSERIAL PRIMARY KEY,
    warehouse         TEXT        NOT NULL,
    check_type        TEXT        NOT NULL,   -- RECON_1 账本vs库存 / RECON_2 旁路换算 / RECON_3 在途 / RECON_4 预留池
    window_start      TIMESTAMPTZ NOT NULL,
    window_end        TIMESTAMPTZ NOT NULL,
    diff_qty          NUMERIC(18,3) NOT NULL DEFAULT 0,
    diff_rows         JSONB       NOT NULL DEFAULT '[]'::jsonb,
    reconcile_status  TEXT        NOT NULL DEFAULT 'OK',  -- OK / DRIFT / DRIFT_FROZEN
    tolerance         TEXT        NOT NULL DEFAULT '',      -- 容忍度口径说明（评审会定）
    triggered_by      TEXT        NOT NULL DEFAULT '',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_reconcile_run
        UNIQUE (warehouse, check_type, window_start, window_end),
    CONSTRAINT chk_reconcile_status
        CHECK (reconcile_status IN ('OK', 'DRIFT', 'DRIFT_FROZEN')),
    CONSTRAINT chk_reconcile_check_type
        CHECK (check_type IN ('RECON_1', 'RECON_2', 'RECON_3', 'RECON_4'))
);
CREATE INDEX IF NOT EXISTS idx_reconcile_run_created
    ON wms_agent.agent_s1_stock_reconcile_run (warehouse, created_at);

-- =============================================================================
-- 期初回填脚本模板（草案，未实现；执行前必须先跑对账确认口径）
-- -----------------------------------------------------------------------------
-- 回填三桶：
--   ON_HAND   ← wv_stock 按 (cus_code, goods_id, goods_batch, bin_id) 聚合 base_goodscount
--              批次从 wm_to_up_goods.goods_batch 左连接取；左连接为空的行记「无批次」并进差异表，不得静默归批
--   RESERVED  ← wm_om_qm_i 中 bin_sta='N' 的行（已分配未上架）
--   IN_TRANSIT← wm_to_down_goods 中没有 wm_notice_conf 回单的行（NOT EXISTS 判定）
-- 回填必须：① 停写窗口内执行；② 先写 ledger 再更新 balance，或直接写 balance 并留 ledger 期初条目；
--          ③ 每桶回填后立即跑 RECON_1/2/3，DRIFT 即回滚，不得「先上后调」。
-- =============================================================================
--
-- 灰度顺序（草案，供评审会裁）：
--   1) 建表（只写不读）
--   2) 停窗 + 期初回填 + 三项对账通过
--   3) 切「读」：余额查询改读 agent_s1_stock_lot_balance，与 wv_stock 双跑比对
--   4) 切「写」：仅 execution_mode='live' 的策略通道写账本，影子通道继续只读
--   5) 观察期结束后再评审是否放开其它仓
-- =============================================================================
-- down 脚本（草案）约定：先 CREATE TABLE *_v023_backup AS SELECT *，再 DROP INDEX / DROP TABLE；
-- 与 V013-V022 的既有约定一致（tests/test_s1_migrations.py 已按此断言）。
-- =============================================================================
