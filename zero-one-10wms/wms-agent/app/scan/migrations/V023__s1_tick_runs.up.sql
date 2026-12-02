-- S1 单拍运行记账（A7 耗时口径）。
-- 一拍无论结果如何都落一行：ok / degraded / skipped / failed(budget_exceeded)。
-- 快照表只保存成功的拍，失败与跳过此前只留在控制台日志里，无法算 P50/P95，
-- 也无法回答「这一拍为什么没出卡」；本表补上这段证据。
-- 只写审计面 wms_agent，不触碰业务库、不参与任何放行判断。
CREATE TABLE IF NOT EXISTS wms_agent.agent_s1_tick_runs (
    tick_run_id    TEXT        PRIMARY KEY,
    warehouse      TEXT        NOT NULL,
    tick_at        TIMESTAMPTZ,
    started_at     TIMESTAMPTZ NOT NULL,
    finished_at    TIMESTAMPTZ NOT NULL,
    duration_ms    INTEGER     NOT NULL,
    fetch_ms       INTEGER,
    eval_ms        INTEGER,
    persist_ms     INTEGER,
    status         TEXT        NOT NULL,
    reason         TEXT,
    snapshot_saved BOOLEAN     NOT NULL DEFAULT false,
    cards_created  INTEGER     NOT NULL DEFAULT 0,
    cards_replayed INTEGER     NOT NULL DEFAULT 0,
    blocked        INTEGER     NOT NULL DEFAULT 0,
    owner          TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_s1_tick_runs_status
        CHECK (status IN ('ok', 'degraded', 'skipped', 'failed'))
);

CREATE INDEX IF NOT EXISTS idx_s1_tick_runs_recent
    ON wms_agent.agent_s1_tick_runs (warehouse, started_at DESC);
