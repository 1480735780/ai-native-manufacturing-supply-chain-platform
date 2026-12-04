# 零壹 AI-Native WMS · S2 入库预约与智能上架 Agent 代码实施设计文档（v2.2 · 终稿）

> **定位与纪律声明**：本文档为**全量 12 张 MySQL 主表（另含 2 张归档表）DDL 完整自包含**的终稿设计文档（未修改任何业务代码，归档于 `zero-one-10wms/wms-agent/docs/implement/`）。`S2-M0a` 在完成基于 `8cbcf758` 的 `S2-Pre` 只读核查后即可开工（无需等待 M2）；`S2-M0b`、`S2-M3a` 继续挂起等待 M2 Q1~Q4 终签冻结。主干构建机已实测具备完整 MSVC 工具链（`cl.exe 14.44.35230`、`cmake 3.31.6`、`ninja`、`WinSDK 10.0.26100`），C++ 侧 `static_pass + runtime_unverified` 的依据是“编译链接已过、运行时 MySQL/Redis 未验”，而非“缺少编译器”。

## 0. 修订记录

| 版本 | 日期 | 变更摘要 |
| :--- | :--- | :--- |
| v1.0 ~ v1.9 | 2026-11-30 ~ 12-01 | 对齐 PRD v1.1；统一库存真相归 S1 M2、`M0` 拆 `M0a/M0b`、三分支 OR 隔离占容、同事务幂等与 1800s Stale 恢复、`consumed_at` 迁移、纠正具备 MSVC 事实、PG 库名 `ragent`、`F-041=41` 起连续 `priority`、全量 12 张 MySQL 主表 DDL 自包含 |
| v2.0 | 2026-12-01 | 加固 §3.2 幻影占位行与解冻流程、`wm_lot_channel_policy` 补 `goods_batch`、`wm_bin_reservation` 唯一键纳 `pallet_id`、§3.3 锁锚预排序去重硬契约与 4 项细节收口 |
| **v2.2** | 2026-12-03 | **编号与口径刷新（S2-M0a 已完成）**：`V023~V027` → **`V024~V028`**（`V023` 已被 S1 `F-110` 占用）；WBS 规划号 `F-042~F-049` → 实际落号 **`F-111`**（S2-Pre）、**`F-113`**（S0）、**`F-114~F-118`**（A0/任务表/读口/净余量）、`F-119~F-121`（取证与 M0b 预研）；「7 读口」按代码核实为 **8 读口 / 9 键**；C++ 写口按真实代码核为 **4 处**（改数量/库位 2 处 + 仅描述列 2 处，见 §3.4），原「5 处」为把只改名称的 `RemovalAdjustDAO.cpp:66` 误计为实占写口 |
| **v2.1** | 2026-12-01 | **终稿 3 项微调 + 乐观锁守卫**：<br>① `uk_lot_channel_6tuple` 更名为 **`uk_lot_channel_7tuple`**（明确 `warehouse_code + 6 元业务键` 共 7 列）；<br>② §3.3 第 1 条补齐**跨类型锁锚全局序**（同事务如需混锁统一先 `wm_dock_lock_anchor` 后 `wm_bin_lock_anchor`，且严禁跨微服务持锁 RPC）；<br>③ §3.2 分支 2 无论是否命中 no-op，**一律写 `agent_idempotency_failure_log` 并推对账告警**；§3.2 第 3 条解冻与零量占位行清理均补 **`AND version = :expectedVersion`** 乐观锁守卫 |

---

## 1. 文档元信息、主干基线与分阶段准入评级

| 项目 | 说明 |
| :--- | :--- |
| **上游事实源** | `../业务分析/S2_入库预约与智能上架Agent_PRD_v1.1.md`（已正式冻结，SHA-256：`D89CD11C7A3220E5880F0125CEA3653211452E084668BD1B478C534310672634`） |
| **主干与协同基线** | 主干 HEAD **`8cbcf758`**（含 `6e3304b` `bin_sta` 分表与 `8cbcf758` M2 ledger hook）、`zero-one-10wms/PROGRESS.md`、`harness/plans/M2-freeze-review-agenda.md`（Q1~Q4 终签中）、`harness/plans/M2-interface-contract-draft.md`、`harness/plans/M2-ledger-ddl-mysql-draft.sql` |
| **现网实证与工具链基线** | **Python 940 passed**、**Java 263+ tests（263 为 `5dea786` 实测值，`8cbcf758` 起 `F-041` 已增量补测 5 条）**、**前端 106 passed + 10 既有失败**、**harness 30 例**、**ADR-022 静态门禁**；**PostgreSQL `ragent`**（`WMS_AGENT_DB_URL` 指向）迁移目录最新为 **`V022__s1_audit_samples`**（S2 占用 **`V024 ~ V028`**，`V023` 已被 S1 `F-110` 的 `V023__s1_tick_runs` 占用）；**主干开发机已实测具备 MSVC 工具链（`cl.exe 14.44.35230`、`cmake 3.31.6`、`ninja`、`WinSDK 10.0.26100`；C++ 写口已编译出 `.obj`，`wms-cpp/out/build/windows-x64-debug` 已有 9 个模块 `.exe`）** |
| **唯一库存真相边界** | 库存余额与不可变库存流水唯一归属 S1 M2（`s1_stock_lot_balance` + `s1_stock_reservation_ledger`）；S2 不建第二套库存账本，仅维护物理储位预占（`wm_bin_reservation`）、作业任务（`wm_up_task`）及 M2 `ON_HAND` 派生容量投影 |

### 1.1 分阶段准入评级（基于 `8cbcf758`）

| 阶段 | 当前评级 | 准入与门禁条件 |
| :--- | :---: | :--- |
| **`S2-Pre` · 只读核查与口径签署** | **🔵 可执行（基于 `8cbcf758`）** | 完成 §1.2 三项只读审计（复核 `6e3304b` / `8cbcf758` 影响、登记 `DownGoodsDAO.cpp:49` 反引号缺陷）与业务签署 |
| **`S2-M0a` · 无库存余额依赖的底座与 A0** | **🟢 已定稿（无需等 M2）** | 交付 S0 同事务两阶段幂等（含 Phase 3 守卫与 30min Stale 恢复）+ 版本化 ExecGrant（含非空/时间断言、`consumed_at` 迁移核对与双向双读）、`CriteriaParserAdapter` / `UnitNormalizer`、场景 A0 全入口锁锚与无上界压台、`wm_s2_legacy_up_anomaly` 异常分流入表、`wm_up_task`、读口登记与缓存失效（8 读口 / 9 键，对齐 `6e3304b`）与待上架净余量口径登记 |
| **`S2-M0b` · M2 `ON_HAND` 容量投影与物理预占** | **⏳ 继续挂起（等 M2 Q1~Q4 终签冻结）** | 落地 §1.3 `M0b-P0-1 ~ M0b-P1-4`：Java/Python 侧（`F-045`）接入 M2 `ON_HAND` 派生三维容量（§3.3 三分支 OR + 锁锚预排序去重）+ `wm_bin_reservation` + C-3 校验 + D-1 越库缓冲位；C++ 侧（`F-046`）4 处写口（2 处改数量/库位 + 2 处仅描述列）经 MSVC 编译链接验证，运行时联调 MySQL/Redis 前记 `static_pass` + `runtime_unverified` |
| **`S2-M1` · 场景 B 六态 + B/C 影子期** | **🟡 待 `S2-M0a/M0b` 实测后定稿** | 交付 `wm_s2_acceptance_record`、`wm_lot_channel_policy`、`AcceptServiceImpl` 六态与行锁、Fenced Outbox、B/C 全生命周期端点与影子提案 |
| **`S2-M2` · 人工确认与 `live` 准入** | **🔴 初始 `blocked`（禁切 `live`）** | 强依赖 `S2-TBD-4`（`wm_om_notice_h.channel_code`、`md_goods.unit_cost_ref` 与真实订单流）+ 跑满预注册 Switchback 块级实验（4 周 / 30 块 / 200 单元）达 MDE、ROI>1.0 与 95% 置信上界后方升级 |
| **`S2-M3a` / `S2-M3b`** | **⏳ 继续挂起** | `M3a` 等 M2 正式冻结；`M3b`（场景 A1）等 `ba_platform` 扩表与卸货时长标定 |

### 1.2 `S2-Pre` 三项前置门禁（刷新至 `8cbcf758`）

1. **`S2-Pre-1`（入库/下架单位联合签署）**：入库锁死严格同单位直通（空/未知/异单位一律 `B-00 DATA_MISSING`）；业务签署 `s2_policy.yaml` 保质期换算与单位同义词表；配合 M2 Q1~Q4 裁定下架实际完成基本量口径。
2. **`S2-Pre-2`（M2 全写口核对、既存 P0 缺陷登记与 `8cbcf758` 衔接核查）**：
   - 核对 `6e3304b`（`bin_sta` 分表改造）与 `8cbcf758`（M2 `PUTAWAY` ledger hook）对 S2 `ToShelvesServiceImpl.batchShelf` 与 8 读口 / 9 键的最新接口契约；
   - **显式登记既存 P0 缺陷**：`wms-cpp/wms-c4-icmanagement/dao/batch-modify-goods/DownGoodsDAO.cpp:49` 原文 `` `bin_id_from=?, `` 缺少闭合反引号（全行 15 个反引号，执行必报 SQL 语法错误），**排在任何下架写口联调之前优先修复**；
   - 确认全部库存实占写口完整清单涵盖 Java 写口与 C++ 4 处写口（见 §3.4）；跑只读 SQL 导出历史 `wm_in_qm_i` 多维异常清单。
3. **`S2-Pre-3`（`wm_plat_io.plat_id` 存量键审计）**：输出 5 项命中分布清单与 `canonical_dock_id` 回填映射表。

### 1.3 `S2-M0b` 收紧约束清单（统一 `M0b-` 前缀，与 v1.6 历史评审 P0/P1 编号互不相同）

| 编号 | 约束名称 | 落地要求 |
| :--- | :--- | :--- |
| **`M0b-P0-1`** | 上架任务模型独立化 | 作业任务归 `wm_up_task`，与不可变验收事实 `wm_in_qm_i` 彻底解耦；遵循 `6e3304b` `bin_sta` 分表口径并保留 `wm_to_up_id = wm_in_qm_i.id` 兼容 `erp_im_item` |
| **`M0b-P0-2`** | **`reservation_kind` 判别与隔离占容** | **隔离类预占（`reservation_kind = 'QUARANTINE_HOLD'`）在物理转出 / 退供完成并显式释放前，必须持续计入已占物理容量（硬截止看 `max_hold_until`，不得用上架短 TTL `expires_at` 提前释放）**；同时普通上架候选硬过滤禁止隔离区成为上架目标（见 §3.3 第 4 条三分支 OR） |
| **`M0b-P0-3`** | 可用储位判定重写 | 废除 `wv_avabin` 粗比逻辑，基于 M2 `ON_HAND` 按 §3.3 精确三维公式重写可用储位判定 |
| **`M0b-P1-1`** | `doAccept` 确定性校验 | 接入 `CriteriaParserAdapter`、`UnitNormalizer` 与场景 B 六态决策表，安全类缺失一律 `DATA_MISSING` |
| **`M0b-P1-2`** | `batchShelf` 写前二次校验 | 包括 legacy `batchShelf` 与 S2 确认上架在内，锁内强制过 `PutawayPrecheckValidator` 并衔接 `8cbcf758` ledger hook |
| **`M0b-P1-3`** | 月台 A0 重叠与并发串行 | `DockKeyResolver` + `wm_dock_lock_anchor` 覆盖 `add/update/cancel/arrive/depart` 全入口，`out_data IS NULL` 按 `[in_data, +∞)` 硬阻断 |
| **`M0b-P1-4`** | 混批规则归属 `PolicyProvider` | 混 SKU / 混批规则按 `cus_code × goods_id × bin_type` 托管于 ADR-018 版本化 `s2_policy.yaml` |

---

## 2. 双库落库归属总表与全量 12 张 MySQL 主表完整 DDL

### 2.0 双库物理归属硬界定

| 数据库 | 承载职责 | 包含表清单 | 事务与访问边界 |
| :--- | :--- | :--- | :--- |
| **MySQL `zo_wms`** | 业务真相、S0 写安全门闩、物理储位预占、Outbox（与 M2 账本 `s1_stock_lot_balance` 同库） | **全部 12 张主表 + 2 张归档表**（均见 §2.1 ~ §2.6）：`agent_idempotency_record`（含 `_archive`）、`agent_idempotency_failure_log`、`agent_exec_grant_used`（含 `_archive`）、`wm_bin_lock_anchor`、`wm_dock_lock_anchor`、`wm_up_task`、`wm_bin_reservation`、`wm_s2_legacy_up_anomaly`、`wm_s2_acceptance_record`、`wm_lot_channel_policy`、`wm_s2_relocation_draft`、`s2_conflict_outbox` | 仅 Java 领域服务访问；保证领域写、幂等终态 `SUCCEEDED`、预占与 Outbox **同库本地事务**（严守 ADR-005，Python 禁直连 MySQL） |
| **PostgreSQL `ragent`**（应用侧 `WMS_AGENT_DB_URL` 指向；迁移目录 `wms-agent/app/scan/migrations/`，槽位 **`V024 ~ V028`**（`V023` 已被 S1 `F-110` 的 `V023__s1_tick_runs` 占用）紧接 `V022__s1_audit_samples`） | Agent 编排状态、证据 Manifest、提案审批与会签、预算熔断、KPI 与 Switchback 实验 | `V024 agent_s2_snapshot_manifests`、`V025 agent_s2_proposals / revisions / signatures`、`V026 agent_s2_executions / units`、`V027 agent_s2_budget_guard`、`V028 agent_s2_metric_daily / switchback_windows` | 仅 Python `wms-agent` 访问；**不持有业务库存真相** |

### 2.1 MySQL `zo_wms` · S0 写命令幂等门闩与审计表（主表 1 ~ 2，另含 1 张归档表）

```sql
USE `zo_wms`;
SET NAMES utf8mb4;

-- 主表 1（另建同结构归档表 agent_idempotency_record_archive）
CREATE TABLE IF NOT EXISTS `agent_idempotency_record` (
    `scenario_code`   VARCHAR(16)  NOT NULL COMMENT 'S1 | S2 | S3',
    `idempotency_key` VARCHAR(128) NOT NULL,
    `command_name`    VARCHAR(64)  NOT NULL,
    `request_hash`    CHAR(64)     NOT NULL COMMENT 'Canonical JSON 请求体 SHA-256',
    `status`          VARCHAR(20)  NOT NULL DEFAULT 'IN_PROGRESS'
        COMMENT 'IN_PROGRESS | SUCCEEDED | FAILED | FAILED_TIMEOUT',
    `http_status`     INT          NULL,
    `error_code`      VARCHAR(64)  NULL,
    `response_json`   MEDIUMTEXT   NULL,
    `data_origin`     VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    `expires_at`      DATETIME(3)  NOT NULL COMMENT '默认 created_at + 30d，到期迁入归档表',
    PRIMARY KEY (`scenario_code`, `idempotency_key`),
    KEY `idx_idem_exp` (`expires_at`),
    KEY `idx_idem_stale_prog` (`status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S0 跨场景写命令幂等门闩表(落 MySQL zo_wms)';

CREATE TABLE IF NOT EXISTS `agent_idempotency_record_archive` LIKE `agent_idempotency_record`;

-- 主表 2
CREATE TABLE IF NOT EXISTS `agent_idempotency_failure_log` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT,
    `scenario_code`   VARCHAR(16)  NOT NULL,
    `idempotency_key` VARCHAR(128) NOT NULL,
    `command_name`    VARCHAR(64)  NOT NULL,
    `request_hash`    CHAR(64)     NOT NULL,
    `error_code`      VARCHAR(64)  NOT NULL,
    `error_message`   VARCHAR(512) NULL,
    `data_origin`     VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_idem_fail_key` (`scenario_code`, `idempotency_key`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S0 写命令幂等失败独立审计日志(落 MySQL zo_wms)';
```

### 2.2 MySQL `zo_wms` · S0 版本化 ExecGrant 防重放表与严格迁移（主表 3，另含 1 张归档表）

```sql
-- 主表 3（另建同结构归档表 agent_exec_grant_used_archive）
CREATE TABLE IF NOT EXISTS `agent_exec_grant_used` (
    `jti`                    VARCHAR(64)  NOT NULL COMMENT '全局唯一 Grant Token ID',
    `grant_version`          VARCHAR(20)  NOT NULL COMMENT 'LEGACY_MIGRATED | v1 | v2',
    `scenario_code`          VARCHAR(16)  NOT NULL COMMENT 'S1 | S2',
    `execution_id`           VARCHAR(64)  NOT NULL COMMENT '对齐 S1 s1_exec_grant_used.execution_id(40->64 加宽)',
    `action_code`            VARCHAR(64)  NOT NULL COMMENT '对齐 S1 s1_exec_grant_used.action_code(48->64 加宽)',
    `proposal_id`            VARCHAR(64)  NULL     COMMENT 'v2(S2) 必填；v1/LEGACY 为 NULL',
    `revision`               INT          NULL     COMMENT 'v2(S2) 必填',
    `option_id`              VARCHAR(64)  NULL     COMMENT 'v2(S2) 必填',
    `decision_unit_ids_json` TEXT         NULL     COMMENT 'v2(S2) 必填：Canonical 排序的授权决策单元 ID JSON 数组',
    `issuer`                 VARCHAR(64)  NULL,
    `audience`               VARCHAR(64)  NULL,
    `approver_id`            VARCHAR(64)  NULL     COMMENT 'v2 必填；S1 v1/LEGACY 不伪造',
    `target_scope_hash`      CHAR(64)     NULL,
    `precondition_hash`      CHAR(64)     NULL     COMMENT 'v2(S2) 必填',
    `request_hash`           CHAR(64)     NULL     COMMENT 'v2(S2) 必填',
    `data_origin`            VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `expires_at`             DATETIME(3)  NOT NULL,
    `consumed_at`            DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '与 s1_exec_grant_used.consumed_at 对齐',
    PRIMARY KEY (`jti`),
    KEY `idx_grant_used_exp` (`expires_at`),
    KEY `idx_grant_scenario_exec` (`scenario_code`, `execution_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S0 版本化一次性 ExecGrant 防重放表(落 MySQL zo_wms)';

CREATE TABLE IF NOT EXISTS `agent_exec_grant_used_archive` LIKE `agent_exec_grant_used`;
```

**`s1_exec_grant_used` 5 步严格迁移与核对**：
```sql
-- 0) 前置有效性断言：校验必填列非空且 expires_at > consumed_at（结果必须全为 0）
SELECT SUM(`jti` IS NULL OR TRIM(`jti`) = '')                   AS blank_jti,
       SUM(`execution_id` IS NULL OR TRIM(`execution_id`) = '') AS blank_exec,
       SUM(`action_code` IS NULL OR TRIM(`action_code`) = '')   AS blank_action,
       SUM(`consumed_at` IS NULL)                               AS null_consumed,
       SUM(`expires_at` <= `consumed_at`)                       AS invalid_time_order
FROM `s1_exec_grant_used`
WHERE `expires_at` > NOW(3);

-- 1) 源表未过期行数
SELECT COUNT(*) AS src_active_cnt FROM `s1_exec_grant_used` WHERE `expires_at` > NOW(3);

-- 2) 严格迁移（MySQL 8.0.20+ 规范写法，无废弃 VALUES()，不吞截断/非空错）
INSERT INTO `agent_exec_grant_used`
    (`jti`, `grant_version`, `scenario_code`, `execution_id`, `action_code`, `expires_at`, `consumed_at`)
SELECT `jti`, 'LEGACY_MIGRATED', 'S1', `execution_id`, `action_code`, `expires_at`, `consumed_at`
FROM `s1_exec_grant_used`
WHERE `expires_at` > NOW(3)
ON DUPLICATE KEY UPDATE `jti` = `agent_exec_grant_used`.`jti`;

-- 3) 重复 jti 明细（排查已有非 LEGACY 同 jti 记录）
SELECT s.`jti`, s.`execution_id` AS src_exec_id, a.`execution_id` AS dst_exec_id, a.`grant_version`, a.`consumed_at`
FROM `s1_exec_grant_used` s JOIN `agent_exec_grant_used` a ON s.`jti` = a.`jti`
WHERE s.`expires_at` > NOW(3) AND a.`grant_version` <> 'LEGACY_MIGRATED';

-- 4) 迁移后零差集核对（结果必须为 0 行）
SELECT s.`jti` FROM `s1_exec_grant_used` s LEFT JOIN `agent_exec_grant_used` a ON s.`jti` = a.`jti`
WHERE s.`expires_at` > NOW(3) AND a.`jti` IS NULL;
```

### 2.3 MySQL `zo_wms` · 物理储位预占表 `wm_bin_reservation`（主表 4，支持一任务多托盘同库位）

```sql
CREATE TABLE IF NOT EXISTS `wm_bin_reservation` (
    `id`               VARCHAR(40)   NOT NULL,
    `holder_id`        VARCHAR(40)   NOT NULL COMMENT '关联 task_id / acceptance_record_id / relocation_draft_id',
    `reservation_kind` VARCHAR(32)   NOT NULL DEFAULT 'PUTAWAY'
        COMMENT 'PUTAWAY | CROSS_DOCK_BUFFER | QUARANTINE_HOLD | RELOCATION_DEST | RELOCATION_WAIT',
    `warehouse_code`   VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `location_code`    VARCHAR(64)   NOT NULL COMMENT '规范库位编码(md_bin.ku_wei_bian_ma)',
    `cus_code`         VARCHAR(32)   NOT NULL COMMENT '货主编码',
    `pallet_id`        VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '纳入唯一键，支持一任务多托盘落同库位',
    `goods_id`         VARCHAR(64)   NOT NULL,
    `goods_batch`      VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`         VARCHAR(32)   NOT NULL DEFAULT '',
    `qty`              DECIMAL(14,3) NOT NULL COMMENT '基本单位数量',
    `pallet_count`     INT           NOT NULL DEFAULT 1,
    `volume_cm3`       DECIMAL(16,3) NOT NULL DEFAULT 0,
    `weight_kg`        DECIMAL(14,3) NOT NULL DEFAULT 0,
    `status`           VARCHAR(24)   NOT NULL
        COMMENT 'PENDING_CAPACITY | ACTIVE | IN_PROGRESS | CONFIRMED | RELEASED | EXPIRED | FAILED',
    `active_flag`      TINYINT GENERATED ALWAYS AS (
        CASE WHEN `status` IN ('PENDING_CAPACITY', 'ACTIVE', 'IN_PROGRESS') THEN 1 ELSE NULL END
    ) STORED COMMENT '生成列：仅活跃态为1，终态为NULL允许重试留痕',
    `reserved_by`      VARCHAR(64)   NOT NULL,
    `reserved_at`      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `expires_at`       DATETIME(3)   NOT NULL COMMENT 'PUTAWAY/CROSS_DOCK_BUFFER/RELOCATION_DEST看此列；写QUARANTINE_HOLD/RELOCATION_WAIT时强制等于max_hold_until',
    `max_hold_until`   DATETIME(3)   NOT NULL COMMENT 'QUARANTINE_HOLD与RELOCATION_WAIT(PENDING_CAPACITY)的硬截止；清理SQL必须按reservation_kind选列，严禁裸扫expires_at',
    `renew_count`      INT           NOT NULL DEFAULT 0,
    `max_renew_count`  INT           NOT NULL DEFAULT 1,
    `release_reason`   VARCHAR(128)  NULL,
    `data_origin`      VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`          INT           NOT NULL DEFAULT 1,
    `updated_at`       DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    -- 含 pallet_id 与 reservation_kind：支持同一任务多托盘落同库位及跨 kind 合法并存
    UNIQUE KEY `uk_res_wh_holder_loc_pallet_kind_active` (`warehouse_code`, `holder_id`, `location_code`, `pallet_id`, `reservation_kind`, `active_flag`),
    KEY `idx_res_wh_loc_kind_sta` (`warehouse_code`, `location_code`, `reservation_kind`, `status`, `expires_at`, `max_hold_until`),
    KEY `idx_res_orphan_scan` (`reservation_kind`, `status`, `max_hold_until`),
    CONSTRAINT `chk_res_qty_pos` CHECK (`qty` > 0 AND `pallet_count` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0b 物理储位预占表(落 MySQL zo_wms；清理任务必须按 reservation_kind 分流)';
```

### 2.4 MySQL `zo_wms` · 锁锚双表、上架任务表与历史异常隔离表（主表 5 ~ 8）

```sql
-- 主表 5：储位并发锁锚表（多库位加锁前必须先内存去重并按 warehouse_code, location_code ASC 预排序，见 §3.3）
CREATE TABLE IF NOT EXISTS `wm_bin_lock_anchor` (
    `warehouse_code` VARCHAR(32) NOT NULL DEFAULT 'W01',
    `location_code`  VARCHAR(64) NOT NULL COMMENT '规范库位编码(md_bin.ku_wei_bian_ma)',
    `version`        BIGINT      NOT NULL DEFAULT 1,
    `updated_at`     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `location_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 储位并发锁锚与版本表(落 MySQL zo_wms)';

-- 主表 6：场景 A0 月台并发锁锚表（统一以 ba_platform.id VARCHAR(36) 作为 canonical_dock_id）
CREATE TABLE IF NOT EXISTS `wm_dock_lock_anchor` (
    `warehouse_code`    VARCHAR(32) NOT NULL DEFAULT 'W01',
    `canonical_dock_id` VARCHAR(36) NOT NULL COMMENT '统一归一为 ba_platform.id(DockKeyResolver)',
    `version`           BIGINT      NOT NULL DEFAULT 1,
    `updated_at`        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`, `canonical_dock_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 场景A0月台并发锁锚表(落 MySQL zo_wms)';

-- 主表 7：独立上架作业任务表（total_qty 创建后不可下调，验收冲销须走取消/重建或独立冲销单）
CREATE TABLE IF NOT EXISTS `wm_up_task` (
    `task_id`               VARCHAR(40)   NOT NULL,
    `idempotency_key`       VARCHAR(128)  NOT NULL,
    `warehouse_code`        VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `im_notice_id`          VARCHAR(36)   NOT NULL,
    `order_type_code`       VARCHAR(16)   NOT NULL DEFAULT '01' COMMENT '01普通入库 | 04越库通知 | 03退货',
    `wm_in_qm_i_id`         VARCHAR(36)   NOT NULL COMMENT '引用 wm_in_qm_i.id(无物理FK)',
    `acceptance_record_id`  VARCHAR(40)   NULL,
    `cus_code`              VARCHAR(32)   NOT NULL,
    `goods_id`              VARCHAR(64)   NOT NULL,
    `goods_batch`           VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`              VARCHAR(32)   NOT NULL DEFAULT '',
    `special_accept_flag`   TINYINT(1)    NOT NULL DEFAULT 0,
    `pallet_id`             VARCHAR(64)   NOT NULL DEFAULT '',
    `base_unit`             VARCHAR(32)   NOT NULL,
    `total_qty`             DECIMAL(14,3) NOT NULL COMMENT '任务总数量(创建后不可下调，防阻塞 chk_up_task_qty)',
    `shelved_qty`           DECIMAL(14,3) NOT NULL DEFAULT 0,
    `pallet_count`          INT           NOT NULL DEFAULT 1,
    `soft_criteria_missing` TINYINT(1)    NOT NULL DEFAULT 0,
    `target_location_code`  VARCHAR(64)   NULL,
    `status`                VARCHAR(28)   NOT NULL DEFAULT 'CREATED'
        COMMENT 'CREATED | DATA_MISSING | DIRECT_DISPATCH_READY | RESERVED | WAIT_CAPACITY | IN_PROGRESS | CONFLICT_PENDING | COMPLETED | CANCELLED | EXPIRED',
    `recommend_plan_json`   MEDIUMTEXT    NULL,
    `proposal_id`           VARCHAR(64)   NULL,
    `data_origin`           VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`               INT           NOT NULL DEFAULT 1,
    `created_at`            DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`            DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`task_id`),
    UNIQUE KEY `uk_up_task_idem` (`idempotency_key`),
    KEY `idx_up_task_qmi` (`wm_in_qm_i_id`),
    KEY `idx_up_task_wh_sta` (`warehouse_code`, `status`, `created_at`),
    CONSTRAINT `chk_up_task_qty` CHECK (`total_qty` > 0 AND `shelved_qty` >= 0 AND `shelved_qty` <= `total_qty`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 独立上架作业任务表(落 MySQL zo_wms)';

-- 主表 8：历史待上架回填多维异常人工裁定清单
CREATE TABLE IF NOT EXISTS `wm_s2_legacy_up_anomaly` (
    `wm_in_qm_i_id`        VARCHAR(36)   NOT NULL,
    `anomaly_type`         VARCHAR(32)   NOT NULL
        COMMENT 'NULL_OR_INVALID_BASE_QTY | OVER_SHELVED | STATUS_Y_QTY_MISMATCH | MISSING_BALANCE_UNIT_UNKNOWN',
    `raw_base_goodscount`  VARCHAR(45)   NULL,
    `up_row_count`         INT           NOT NULL DEFAULT 0,
    `sum_up_base_qty`      DECIMAL(18,3) NOT NULL DEFAULT 0,
    `bin_sta`              VARCHAR(16)   NULL,
    `resolved_flag`        TINYINT(1)    NOT NULL DEFAULT 0,
    `resolved_by`          VARCHAR(64)   NULL,
    `resolved_note`        VARCHAR(255)  NULL,
    `detected_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`wm_in_qm_i_id`, `anomaly_type`),
    KEY `idx_legacy_anom_resolved` (`resolved_flag`, `detected_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M0a 历史验收与异常人工裁定清单(落 MySQL zo_wms)';
```

### 2.5 MySQL `zo_wms` · 场景 B 验收决策单元与渠道隔离标表（主表 9 ~ 10）

```sql
-- 主表 9：到货验收决策单元表（补非负正数 CHECK 约束与安全否决门闩）
CREATE TABLE IF NOT EXISTS `wm_s2_acceptance_record` (
    `record_id`                 VARCHAR(40)   NOT NULL,
    `idempotency_key`           VARCHAR(128)  NOT NULL,
    `warehouse_code`            VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `im_notice_id`              VARCHAR(36)   NOT NULL,
    `im_notice_item_id`         VARCHAR(36)   NOT NULL,
    `plat_io_id`                VARCHAR(36)   NULL,
    `cus_code`                  VARCHAR(32)   NOT NULL,
    `sup_code`                  VARCHAR(45)   NULL,
    `goods_id`                  VARCHAR(64)   NOT NULL,
    `goods_batch`               VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data_raw`              VARCHAR(32)   NULL,
    `pro_data_norm`             DATE          NULL,
    `pro_source`                VARCHAR(24)   NOT NULL DEFAULT 'MANUAL' COMMENT 'SCAN|QC|MANUAL|RETURN|SUPPLIER|LEGACY',
    `pallet_id`                 VARCHAR(64)   NOT NULL DEFAULT '',
    `qc_conclusion`             VARCHAR(24)   NULL,
    `rec_deg_raw`               VARCHAR(32)   NULL,
    `rec_deg_celsius`           DECIMAL(6,2)  NULL,
    `retest_deg_celsius`        DECIMAL(6,2)  NULL,
    `goods_unit`                VARCHAR(36)   NOT NULL,
    `base_unit`                 VARCHAR(36)   NOT NULL,
    `accept_qty`                DECIMAL(14,3) NOT NULL,
    `base_accept_qty`           DECIMAL(14,3) NOT NULL,
    `target_main_channel`       VARCHAR(32)   NULL,
    `net_ratio_main`            DECIMAL(7,4)  NULL,
    `channel_eval_json`         TEXT          NULL,
    `missing_fields_json`       VARCHAR(512)  NULL,
    `rule_cell_code`            VARCHAR(16)   NOT NULL COMMENT 'B-00 ~ B-07',
    `zone_result`               VARCHAR(28)   NOT NULL
        COMMENT 'DATA_MISSING | RED_REJECT | HOLD_RE_TEST | POLICY_MISSING_MANUAL | GREEN | HOLD_GRAY',
    `hold_cargo_mode`           VARCHAR(24)   NOT NULL DEFAULT 'NA' COMMENT 'NA | QUARANTINE_BIN | ON_VEHICLE',
    `quarantine_location_code`  VARCHAR(64)   NULL,
    `quarantine_reservation_id` VARCHAR(40)   NULL,
    `vehicle_wait_deadline_at`  DATETIME(3)   NULL,
    `retest_deadline_at`        DATETIME(3)   NULL,
    `vetoed_flag`               TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '质量否决硬门闩(锁内阻断一切特采)',
    `veto_reason`               VARCHAR(255)  NULL,
    `veto_by`                   VARCHAR(64)   NULL,
    `decision_status`           VARCHAR(28)   NOT NULL DEFAULT 'OPEN'
        COMMENT 'OPEN | RETEST_PASS | RETEST_FAIL | DIRECT_ACCEPTED | SPECIAL_ACCEPTED | REJECTED_RETURNED | VETOED_REJECTED | TIMEOUT_CONSERVATIVE',
    `wm_in_qm_i_id`             VARCHAR(36)   NULL,
    `proposal_id`               VARCHAR(64)   NULL,
    `applied_approval_seq`      BIGINT        NULL,
    `discount_rate`             DECIMAL(6,4)  NULL,
    `config_hash`               CHAR(64)      NOT NULL,
    `operator_id`               VARCHAR(64)   NOT NULL,
    `data_origin`               VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`                   INT           NOT NULL DEFAULT 1,
    `created_at`                DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`                DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`record_id`),
    UNIQUE KEY `uk_acc_idem` (`idempotency_key`),
    KEY `idx_acc_notice_item_open` (`im_notice_item_id`, `decision_status`),
    KEY `idx_acc_timeout_scan` (`decision_status`, `retest_deadline_at`, `vehicle_wait_deadline_at`),
    CONSTRAINT `chk_acc_qty_pos` CHECK (`accept_qty` > 0 AND `base_accept_qty` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M1 到货验收决策单元与安全否决门闩表(落 MySQL zo_wms)';

-- 主表 10：库位×托盘×批次渠道隔离标表（7 列唯一键：warehouse_code + 6 元业务键，防同托盘双批次撞键）
CREATE TABLE IF NOT EXISTS `wm_lot_channel_policy` (
    `policy_id`           VARCHAR(40)  NOT NULL,
    `warehouse_code`      VARCHAR(32)  NOT NULL DEFAULT 'W01',
    `cus_code`            VARCHAR(32)  NOT NULL,
    `goods_id`            VARCHAR(64)  NOT NULL,
    `goods_batch`         VARCHAR(64)  NOT NULL DEFAULT '',
    `pro_data`            VARCHAR(32)  NOT NULL DEFAULT '',
    `location_code`       VARCHAR(64)  NOT NULL DEFAULT '',
    `pallet_id`           VARCHAR(64)  NOT NULL DEFAULT '',
    `pro_source`          VARCHAR(24)  NOT NULL,
    `allowed_channels`    VARCHAR(255) NOT NULL DEFAULT 'ALL',
    `blocked_channels`    VARCHAR(255) NOT NULL DEFAULT '[]',
    `special_accept_flag` TINYINT(1)   NOT NULL DEFAULT 0,
    `source_record_id`    VARCHAR(40)  NOT NULL,
    `data_origin`         VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `version`             INT          NOT NULL DEFAULT 1,
    `created_at`          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`policy_id`),
    UNIQUE KEY `uk_lot_channel_7tuple` (`warehouse_code`, `cus_code`, `goods_id`, `goods_batch`, `pro_data`, `location_code`, `pallet_id`),
    CONSTRAINT `chk_special_isolation_anchor` CHECK (
        `special_accept_flag` = 0 OR (`pallet_id` <> '' OR `location_code` <> '')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2-M1 库位+托盘+批次渠道隔离标(落 MySQL zo_wms)';
```

### 2.6 MySQL `zo_wms` · 移库草稿表与 Fenced Outbox 表（主表 11 ~ 12）

```sql
-- 主表 11：移库腾位草稿表
CREATE TABLE IF NOT EXISTS `wm_s2_relocation_draft` (
    `draft_id`            VARCHAR(40)   NOT NULL,
    `correlation_id`      VARCHAR(64)   NOT NULL,
    `proposal_id`         VARCHAR(64)   NOT NULL,
    `putaway_task_id`     VARCHAR(40)   NOT NULL,
    `warehouse_code`      VARCHAR(32)   NOT NULL DEFAULT 'W01',
    `src_location_code`   VARCHAR(64)   NOT NULL,
    `src_pallet_id`       VARCHAR(64)   NOT NULL,
    `dst_location_code`   VARCHAR(64)   NOT NULL,
    `cus_code`            VARCHAR(32)   NOT NULL,
    `goods_id`            VARCHAR(64)   NOT NULL,
    `goods_batch`         VARCHAR(64)   NOT NULL DEFAULT '',
    `pro_data`            VARCHAR(32)   NOT NULL DEFAULT '',
    `move_qty`            DECIMAL(14,3) NOT NULL,
    `dst_reservation_id`  VARCHAR(40)   NOT NULL,
    `wait_reservation_id` VARCHAR(40)   NOT NULL,
    `wm_move_goods_id`    VARCHAR(36)   NULL,
    `status`              VARCHAR(24)   NOT NULL DEFAULT 'PREPARED'
        COMMENT 'PREPARED | DISPATCHED | DONE | CANCELLED | PARTIAL_FAILED | FAILED_FINAL',
    `reconcile_status`    VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | MANUAL_VERIFIED | OK | DRIFT_FROZEN',
    `data_origin`         VARCHAR(16)   NOT NULL DEFAULT 'REAL',
    `version`             INT           NOT NULL DEFAULT 1,
    `created_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`          DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`draft_id`),
    UNIQUE KEY `uk_reloc_corr` (`correlation_id`),
    KEY `idx_reloc_task_sta` (`putaway_task_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2 移库腾位草稿表(落 MySQL zo_wms)';

-- 主表 12：灰区冲突事务 Outbox 表
CREATE TABLE IF NOT EXISTS `s2_conflict_outbox` (
    `event_id`        VARCHAR(40)  NOT NULL,
    `idempotency_key` VARCHAR(128) NOT NULL COMMENT '{sceneType}:{decisionUnitId}:{entityVersion}:{ruleHash}',
    `scene_type`      VARCHAR(32)  NOT NULL COMMENT 'ACCEPTANCE_GRAY | BIN_CONFLICT',
    `warehouse_code`  VARCHAR(32)  NOT NULL DEFAULT 'W01',
    `subject_type`    VARCHAR(32)  NOT NULL COMMENT 'ACCEPTANCE_UNIT | PUTAWAY_TASK',
    `subject_id`      VARCHAR(64)  NOT NULL,
    `merge_group_key` VARCHAR(128) NULL,
    `payload_json`    MEDIUMTEXT   NOT NULL,
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | CLAIMED | ACKED | DEAD',
    `claim_owner`     VARCHAR(64)  NULL,
    `claim_until`     DATETIME(3)  NULL,
    `fencing_token`   BIGINT       NOT NULL DEFAULT 0,
    `retry_count`     INT          NOT NULL DEFAULT 0,
    `next_retry_at`   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `last_error`      VARCHAR(512) NULL,
    `data_origin`     VARCHAR(16)  NOT NULL DEFAULT 'REAL',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`event_id`),
    UNIQUE KEY `uk_s2_outbox_idem` (`idempotency_key`),
    KEY `idx_s2_outbox_claim` (`status`, `next_retry_at`, `claim_until`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S2 灰区冲突事件 Outbox 表(落 MySQL zo_wms)';
```

---

## 3. 核心工程契约（已合入全部 4 项定稿加固）

### 3.1 契约 1：同事务幂等终态提交、Phase 3 守卫与防误杀 Stale 恢复

1. **Phase 1（独立 `REQUIRES_NEW` 短事务）**：`INSERT INTO agent_idempotency_record(..., status='IN_PROGRESS', expires_at=NOW(3)+30d)` 提交占位；撞主键则校验 `request_hash` 并按 `SUCCEEDED / FAILED / FAILED_TIMEOUT / IN_PROGRESS` 分别重放或返 `409`。
2. **Phase 2（业务写与 `SUCCEEDED` 严格同一 MySQL 本地事务）**：
   ```sql
   UPDATE `agent_idempotency_record`
   SET `status` = 'SUCCEEDED', `http_status` = #{httpStatus}, `response_json` = #{responseJson}
   WHERE `scenario_code` = #{scenario} AND `idempotency_key` = #{key} AND `status` = 'IN_PROGRESS';
   ```
   受影响行数 `!= 1` 或异常 → 抛出异常使整个业务事务一并回滚。
3. **Phase 3（仅当 Phase 2 回滚后，带 `IN_PROGRESS` 守卫）**：外层 `REQUIRES_NEW` 事务带 `AND status = 'IN_PROGRESS'` 更新为 `FAILED`；受影响行数 `!= 1` 时绝不覆写并发 `SUCCEEDED`，仅记 `agent_idempotency_failure_log`。
4. **`IN_PROGRESS` Stale 恢复与防误杀长事务契约**：
   - `S2IdempotencyStaleSweepJob` 每 **1 分钟**扫描（租约锁防并发，走 `idx_idem_stale_prog`）；
   - Stale 阈值设为 **`1800s`（30 分钟，可配置）**；同时硬性约定 `batchShelf` 按 **每批 ≤ 200 行** 分片提交，确保合法长事务远低于 `1800s`；
   - 超时后条件更新置 `FAILED_TIMEOUT`，写 `agent_idempotency_failure_log` 推人工恢复台；原键永久封口，运维经 `COMMAND-STATUS-QUERY` 核查未落库后，必须以**新 `revision` / 新 `idempotency_key`** 重放。

### 3.2 契约 2：全约束条件更新守卫、无副作用漂移占位与 `DRIFT_FROZEN` 解冻流程

1. **完整条件更新守卫（同时满足 `chk_lot_qty_non_neg` 与 `chk_lot_qty_conserve`）**：
   ```sql
   UPDATE `s1_stock_lot_balance`
   SET `physical_qty` = `physical_qty` - :delta,
       `version`      = `version` + 1
   WHERE `warehouse_code` = :wh AND `location_code` = :loc AND `pallet_id` = :pallet
     AND `cus_code` = :cus AND `goods_id` = :goods AND `goods_batch` = :batch
     AND `pro_data` = :proData AND `storage_bucket` = 'ON_HAND'
     AND `reconcile_status` = 'OK'
     AND `physical_qty` >= :delta
     AND (`physical_qty` - :delta) >= (
         `reserved_high_qty` + `reserved_mid_qty` + `locked_temp_qty` + `allocated_outbound_qty`
     );
   ```
2. **受影响行数为 `0` 或捕获 MySQL `3819 (ER_CHECK_CONSTRAINT_VIOLATED)` 后的严格三分流**：
   - **分支 1 · 业务可用量不足**：回读行存在、`reconcile_status == 'OK'`、`physical_qty >= 0` 且可用未占余量 `physical_qty - (四类占用之和) < :delta` → 回滚业务事务，返 **`409 INSUFFICIENT_STOCK`**；
   - **分支 2 · 余额行不存在 或 `physical_qty < 0`（无竞态副作用占位 + 未知单位降级 + 必留告警）**：回滚业务事务后，由外层 `REQUIRES_NEW` 独立事务处置：
     - 若调用方已知有效规范 `base_unit`：向 `s1_stock_lot_balance` 执行 **no-op 防竞态占位写入**（若并发刚插入正常有货行，**绝不覆盖其 `reconcile_status`**）：
       ```sql
       INSERT INTO `s1_stock_lot_balance`
           (`warehouse_code`, `location_code`, `pallet_id`, `cus_code`, `goods_id`,
            `goods_batch`, `pro_data`, `storage_bucket`, `base_unit`,
            `physical_qty`, `reconcile_status`)
       VALUES (:wh, :loc, :pallet, :cus, :goods, :batch, :proData, 'ON_HAND', :unit, 0, 'DRIFT_FROZEN')
       ON DUPLICATE KEY UPDATE `reconcile_status` = `s1_stock_lot_balance`.`reconcile_status`;
       ```
     - 若调用方未知有效 `base_unit`：**不触碰权威账本**，降级写入 `wm_s2_legacy_up_anomaly(anomaly_type='MISSING_BALANCE_UNIT_UNKNOWN')` 留痕；
     - **全分支必留痕与告警**：无论上述走“已知 `base_unit`（含命中 no-op）”还是“未知 `base_unit` 降级”，**一律写入 `agent_idempotency_failure_log` 并推送高优对账告警**，确保即使命中 no-op 并发窗口，对账台也能完整观测异常而不静默丢失；
   - **分支 3 · 其他漂移或 CHECK `3819` 违例异常**：`reconcile_status <> 'OK'`、小时级对账偏移 `!= 0`、CAS 复核状态机非法跃迁、或捕获 MySQL `3819` 异常 → 回滚业务事务，外层 `REQUIRES_NEW` 独立事务置 **`DRIFT_FROZEN`** 并告警人工对账台。
3. **`DRIFT_FROZEN` 受控解冻与零量占位行清理流程（带乐观锁守卫）**：
   - 仓经理 / 运维在人工对账台核查对应储位/批次的实物与流水，确认账实一致后调受控解冻端点（`ckjl / gly` 权限 + 审计留痕）：
     - 对真实有库存行：校正差异后带乐观锁条件更新 `SET reconcile_status = 'OK', version = version + 1 WHERE reconcile_status = 'DRIFT_FROZEN' AND version = :expectedVersion`（受影响行数 `!= 1` 返 `409 CONCURRENT_MODIFIED`，防并发解冻/记账覆盖）；
     - 对分支 2 产生的**零量占位行**（`physical_qty = 0` 且四类占用合计 `= 0`）：同事务强校验 `reconcile_status = 'DRIFT_FROZEN' AND version = :expectedVersion AND physical_qty = 0 AND (reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty) = 0` 后删除该零量占位行并留存审计日志，储位即刻恢复上架候选资格。

### 3.3 契约 3：M2 `ON_HAND` 三维容量投影、三分支 OR 占用与跨类型锁锚全局序

1. **多锁锚预排序去重与跨类型锁锚全局序硬契约（消除一切锁序死锁）**：
   - **同类型多锚**：涉及锁定多个储位（`wm_bin_lock_anchor`）或多个月台（`wm_dock_lock_anchor`）时，必须先在应用内存中对目标锁键集合**去重并严格按 `(warehouse_code, location_code) ASC` 或 `(warehouse_code, canonical_dock_id) ASC` 预排序**，再按同一升序幂等 `INSERT IGNORE` 补锚行并 `SELECT ... FOR UPDATE`；
   - **跨类型锁锚全局序**：优先拆分为独立本地事务（`wms-j7` 月台与 `wms-j6` 储位**严禁跨微服务持锁 RPC**）；若未来同库同事务确需同时锁定两类锚表，**全局强制先锁 `wm_dock_lock_anchor`（升序），再锁 `wm_bin_lock_anchor`（升序）**，严禁反向加锁。
2. **`base_unit` 与物理属性前置校验**：任一行 `reconcile_status <> 'OK'` → `DRIFT_FROZEN` 排除；任一行单位不匹配或为空 → `PROJECTION_UNIT_MISMATCH` 排除；任一 SKU 缺单品体积/毛重 → `PROJECTION_ATTR_MISSING` 排除。
3. **已占托盘数公式与空托盘告警缓解**：
   $$\text{occupied\_pallets}(\text{loc}) = \text{COUNT}\big(\text{DISTINCT CASE WHEN TRIM(pallet\_id)} \neq \text{'' THEN CONCAT(cus\_code, ':', TRIM(pallet\_id)) END}\big) + \text{COUNT}\big(\text{CASE WHEN TRIM(pallet\_id)} = \text{'' THEN 1 END}\big)$$
   每日统计各仓/库区空托盘行占比，**超过 `5%` 触发主数据缺失告警**；因空托盘折算触发满仓时显式输出原因码 `CONSERVATIVE_EMPTY_PALLET_COUNT`。
4. **已占体积与毛重公式**：
   $$\text{occupied\_vol\_cm3}(\text{loc}) = \sum_{i} \big(\text{physical\_qty}_i \times \text{unit\_vol\_cm3}(\text{goods\_id}_i)\big), \quad \text{occupied\_weight\_kg}(\text{loc}) = \sum_{i} \big(\text{physical\_qty}_i \times \text{unit\_gross\_weight\_kg}(\text{goods\_id}_i)\big)$$
5. **活跃预占三分支 OR 判定与清理强分流**：
   ```sql
   SELECT COALESCE(SUM(r.`pallet_count`), 0) AS res_pallets,
          COALESCE(SUM(r.`volume_cm3`),   0) AS res_vol_cm3,
          COALESCE(SUM(r.`weight_kg`),    0) AS res_weight_kg
   FROM `wm_bin_reservation` r
   WHERE r.`warehouse_code` = #{warehouseCode}
     AND r.`location_code`  = #{locationCode}
     AND (
         (r.`reservation_kind` IN ('PUTAWAY', 'CROSS_DOCK_BUFFER', 'RELOCATION_DEST')
          AND r.`status` IN ('ACTIVE', 'IN_PROGRESS')
          AND r.`expires_at` > NOW(3))
         OR
         (r.`reservation_kind` = 'QUARANTINE_HOLD'
          AND r.`status` IN ('ACTIVE', 'IN_PROGRESS')
          AND r.`max_hold_until` > NOW(3))
         OR
         (r.`reservation_kind` = 'RELOCATION_WAIT'
          AND r.`status` = 'PENDING_CAPACITY'
          AND r.`max_hold_until` > NOW(3))
     );
   ```
   短 TTL 清理任务**必须**带 `reservation_kind IN ('PUTAWAY', 'CROSS_DOCK_BUFFER', 'RELOCATION_DEST')`；隔离与计划占容写入时强制 `expires_at = max_hold_until`，仅由独立孤儿守护按 `max_hold_until < NOW(3)` 处置；普通上架硬过滤强制排除隔离专用库位与存在活跃 `QUARANTINE_HOLD` 的库位。

### 3.4 契约 4：全写口完整清单与 MSVC 规则条款修改说明

| 栈 | 业务域 | 写口位置 | 涉及核心表与处置要求 |
| :--- | :--- | :--- | :--- |
| **Java** | 上架域 | `ToShelvesServiceImpl.batchShelf` | `wm_to_up_goods`；衔接 `8cbcf758` ledger hook + C-3 校验 + `BinCapacityLockGuard`（单批 ≤ 200 行，锁锚预排序去重） |
| **Java** | 下架域 | `WmToDownGoodsMapper`（增删改批）、`LoadCheckMapper.xml:5` | `wm_to_down_goods`；统一入 M2 状态机 |
| **C++** | **上架域** | **`AdjustlistDAO.cpp:151`、`AdditionAdjustDAO.cpp:11`** | **直接写 `wm_to_up_goods`**；纳入 M2 旁路封堵 / 联调 |
| **C++** | **待上架域（实占）** | **`AdjustlistDAO.cpp:151`** | **`UPDATE wm_to_up_goods` 改 `goods_qua`/`bin_id`/`ku_wei_bian_ma`** |
| **C++** | **下架域（实占）** | **`DownGoodsDAO.cpp:49`** | **`UPDATE wm_to_down_goods` 改 `goods_qua`/`goods_quaok`/`bin_id`（⚠️ P0 缺陷 `` `bin_id_from=?, `` 已修，F-126）** |
| **C++** | 待上架域（仅描述） | `AdditionAdjustDAO.cpp:11` | `UPDATE wm_to_up_goods` 只改 order/goods 名称，不动数量与库位 |
| **C++** | 下架域（仅描述） | `RemovalAdjustDAO.cpp:66` | `UPDATE wm_to_down_goods` 同上；目录是 `dao/removal-adjustment/`，不在 `batch-modify-goods/` |
| **C++** | **移库域** | `MoveGoodsService.cpp` | 写 `wm_to_move_goods`；`S2-M3a` 封堵旁路 |

> **实测验证口径与规则条款修改说明**：
> - **工具链实况**：构建环境已实测具备完整 MSVC 工具链（`cl.exe 14.44.35230`、`cmake 3.31.6`、`ninja`、`WinSDK 10.0.26100`），C++ 写口均已编出 `.obj` 且 `wms-cpp/out/build/windows-x64-debug` 已产出 9 个模块 `.exe`。
> - **规则条款修改说明**：两份 `AGENTS.md` 中的过时原文为——**`C++ 本机无 MSVC，固定记 static_pass + runtime_unverified，不得简写为“通过”。`**——建议同步修订为：**“C++ 变更须经 MSVC + CMake + Ninja 编译链接验证；在未连接真实 MySQL/Redis 完成运行时端到端联调前，`verification_level` 记 `static_pass` 并在 `evidence` 注明 `runtime_unverified`（依据为编译链接已过、运行时未验，而非缺少编译器）。”**
> - **`F-046` 验证归属**：编译链接通过后记 `static_pass` + `runtime_unverified`，完成真实 MySQL/Redis 联调后再升 `e2e_pass`。

---

## 4. `feature_list.json` 合规 WBS 草案（暂不入表）

> **编号已按实施刷新（2026-12-03）**：原规划的 `F-042 ~ F-049` 在 S1 推进到 `F-110` 后全部撞号。实际落号：**`F-111`**（S2-Pre，原 `F-042`）、**`F-113`**（S0，原 `F-043`；`F-112` 已被并行会话的影子观测修复占用）、**`F-114 ~ F-118`**（原 `F-044` 的四个子项：A0 月台锁锚 / `wm_up_task` / 读口登记与失效 / 净余量口径）、`F-119 ~ F-121`（真实 Redis 取证、待办四口登记、M0b 代码侧预研）。原 `F-045 ~ F-049` 尚未落号，开工时按当时下一个空闲号登记。另 `F-106` 起 `feature_list.json` 已不再写 `priority` / `updated_at` 字段。下表左列为实际落号。

| 拟定 ID | `priority` | 阶段 | 标题 | 初始 `status` | 当前 `verification_level`（单值） | 目标等级与验证要点 |
| :--- | :---: | :---: | :--- | :---: | :---: | :--- |
| **`F-111`** | `111` | `S2-Pre` | S2 前置只读审计、登记 `DownGoodsDAO.cpp:49` 缺陷与口径签署（`8cbcf758`） | `passing` | `unit_pass` | 目标 `static_pass`：完成 `S2-Pre-1/2/3` 只读审计、复核 `6e3304b / 8cbcf758` 与业务签署 |
| **`F-113`** | `113` | `S2-M0a` | S0 写安全底座（同事务幂等含 Phase 3 守卫与 30min Stale 恢复、v1/v2 ExecGrant 与 `consumed_at` 严格迁移） | `not_started` | `not_started` | 目标 `e2e_pass`：验证同事务回滚、Phase 3 不覆写 `SUCCEEDED`、1800s Stale 封口、非空/时间断言 + `ON DUPLICATE KEY` 零差集与双向双读回滚 |
| **`F-114 ~ F-118`** | `114` | `S2-M0a` | 场景 A0 全入口月台锁锚、`wm_up_task`、异常分流入表、8 读口 / 9 键登记与失效、待上架净余量口径（对齐 `6e3304b`） | `passing` | `unit_pass` | 目标 `e2e_pass`：验证 A0 全入口防穿透与无上界压台、多月台锁锚预排序去重、复合主键异常表、8 读口 / 9 键净余量与 Redis 失效 |
| **`F-045`** | `45` | `S2-M0b` | 接入 M2 `ON_HAND` 三维容量投影（三分支 OR）、`wm_bin_reservation` 与 C-3 校验（Java/Python 侧） | `blocked` | `blocked` | 目标 `e2e_pass`（M2 冻结解锁）：验证三分支 OR 隔离占容、清理 SQL 按 `reservation_kind` 分流、多库位锁锚预排序去重、`chk_lot_qty_conserve` 守卫与 `3819` 捕获、no-op 占位与 `DRIFT_FROZEN` 解冻流程、空托盘 >5% 告警 |
| **`F-046`** | `46` | `S2-M0b` | C++ 4 处库存写口收敛（2 处改数量/库位 + 2 处仅描述列）与 `DownGoodsDAO.cpp:49` 反引号修复 | `blocked` | `blocked` | 目标先 `static_pass`（MSVC 编译链接 `.obj/.exe` 通过，运行时 MySQL/Redis `runtime_unverified`），联调通过后升 `e2e_pass` |
| **`F-047`** | `47` | `S2-M1` | 场景 B 六态验收、行锁防超收、VETO 门闩与 Fenced Outbox | `not_started` | `not_started` | 目标 `e2e_pass`：验证空单位禁放行、VETO 行锁互斥、`uk_lot_channel_7tuple` 同托盘双批次不撞键、Outbox `claim/ack/nack/requeue` 与复发版本键 |
| **`F-048`** | `48` | `S2-M1` | B/C 确定性候选围栏、前端 `agent-drawer-shell` 解耦与合成边界验证 | `not_started` | `not_started` | 目标 `e2e_pass`（`evidence` 首行标 `[DATA_ORIGIN=SYNTHETIC, NON_LIVE_VALUE_EVIDENCE]`）：合成边界用例、ADR-022、抽屉零退化 |
| **`F-049`** | `49` | `S2-M2` | `S2-TBD-4`（`channel_code` + `md_goods.unit_cost_ref`）与预注册 Switchback 准入 | `blocked` | `blocked` | 目标 `e2e_pass`（待 `S2-TBD-4` 就绪且真实订单流跑满 4 周 / 30 块 / 200 单元达 MDE、ROI>1.0 与 95% 置信上界后升级） |
