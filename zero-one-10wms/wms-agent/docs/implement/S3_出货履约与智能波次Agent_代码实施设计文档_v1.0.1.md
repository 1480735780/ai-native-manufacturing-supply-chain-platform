# 零壹 AI-Native WMS · S3 出货履约与智能波次 Agent 代码实施设计文档（v1.0.1）

## 0. 修订记录、输入基线与架构细化声明

### 0.1 修订记录

| 版本 | 日期 | 状态 | 变更摘要 |
| :--- | :--- | :---: | :--- |
| v1.0 | 2026-12-02 | 已归档 | 首版代码实施设计：双路跨服务账本架构、MySQL/PG DDL、RocketMQ 3 Topic、防腐层与形态 B 契约 |
| **v1.0.1** | 2026-12-02 | **Slice 0 开工基线** | 按全仓代码级评审逐项闭环 **5 项 P0 + 6 项 P1 + 4 项 P2**：<br>① **P0-1**：补齐拣货确认建 `wm_to_down_goods` 唯一写点 + `TRANSFER_OUT(ON_HAND) + TRANSFER_IN(IN_TRANSIT)` 双边记账（含部分实拣+部分短拣混合流转），锁定路 A/B 共用 `<lineId> = wm_to_down_goods.id`；<br>② **P0-2**：`wm_to_up_goods.order_id` 改为 24 字符短键（`S3ST/S3IR` + 20 位流水号）防 `varchar(36)` 截断；补 `EXC-STAGE-01` 的 `md_bin` 预置；修订 M2 `RECON_1` 改为基表聚合并去整数截断防分配即熔断；<br>③ **P0-3**：PG 迁移顺延至 **`V028`**（避让 S2 `V023~V027`），显式 `wms_agent.` 前缀 + `_v028_backup` 逆序回滚；直接复用 S2 的 S0 `v2` 底座（`agent_idempotency_record` / `agent_exec_grant_used`、`com.zeroone.star.project.s1.authorize`）；`S1LotKey` 与 `S1ServiceTokenGuard` 下沉 `wms-common`；<br>④ **P0-4**：接口对齐 `/outbound/s3/**` 与 `/stock/s1/ledger/**`，补齐 `wms-gateway` / `nacos-config/system.yaml` 白名单与三槽令牌配置、j7 Redis 依赖、j8 RocketMQ 依赖与 Java `S1ServiceTokenClient`；<br>⑤ **P0-5**：`S3LoadCheckHook` 同时挂载 `oneClickReview` 与 `updateBatchCheck`；修正 `O-7` Step 1 存量 DTO 反查与 `CASE WHEN ... ELSE` SQL；补拦 `removeNoticeH` 与 `downGoods` 并协同收敛 C++ `DownGoodsDAO`；<br>⑥ **P1 & P2**：MySQL 迁移幂等检查 + `utf8_general_ci` 对齐防跨表 JOIN 全表锁 + `ROLLBACK` 段；放波补写 `CREATED` 事件打通撤波判据；路 B 反查下架明细跳过历史单；RBAC 角色映射不改 OAuth2；解耦 `ensure_single_scan_warehouse`、识别 `code=9995` 落 `DEAD`、`T-1m` 重试重签新 `jti`；复合账本单次行锁防半重放；补 `decision_unit_ids_json` 与 `agent_s3_execution_units`；WBS 合规重编为 **`F-050 ~ F-055`** 并纳入前端页面与抽屉壳改造 |

### 0.2 输入基线与工程细化声明

| 项目 | 内容 |
| :--- | :--- |
| **上游冻结 PRD** | [S3_出货履约与智能波次Agent_PRD_v1.1.md](../业务分析/S3_出货履约与智能波次Agent_PRD_v1.1.md)（含 M2 终签 `M2-SIGN-1 / 2 / 4` + `M2-CONV-3`） |
| **代码核验基线** | 父仓库 HEAD `4ef9a95`：`wms-common`、`wms-gateway`、`wms-j6-stockln`、`wms-j7-outgoodsmanage`、`wms-j8-exportmana`、`wms-cpp`、`wms-agent`、`wms-frontend`、`zowms.sql`、`zowms_views.sql`、`M2-reconciliation-sql-draft.sql` |
| **关联实施基线** | [S1 代码实施设计文档 v2.3-rc1](./S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md)；[S2 代码实施设计文档 v2.1](./S2_入库预约与智能上架Agent_代码实施设计文档_v2.1.md)（共享 S0 `v2` 幂等与 `ExecGrant` 底座、PG 槽位 `V023~V027`、`F-042~F-049`） |

> [!IMPORTANT]
> **相对 PRD v1.1 的两项工程细化声明**：
> 1. **坚持 `wms-j6-stockln` 为唯一权威账本服务**：`S1LedgerService` / `S1LedgerPosting` / `S1LedgerMapper` 留在 `wms-j6-stockln`；仅将无状态值对象与协议件（`S1LotKey`、`S1LotKeyComparator`、`S1LedgerIdemKeyBuilder`、`S1ServiceTokenGuard`、`S1ServiceTokenClient`）下沉至 `wms-common`；j7 ↔ j6 通过“前置锁库同步短 RPC + 补偿 + 双向对账”与“后置记账 Outbox + RocketMQ `s3.ledger.post`”实现跨服务强一致。
> 2. **表变更诚实拆账**：MySQL 侧新增 **6 张表（4 张业务表 + 2 张工程治理表）+ `wm_om_qm_i` 增 3 列**，复用 S2 的 S0 表（`agent_idempotency_record` / `agent_exec_grant_used`）；M2 流水表 `s1_stock_reservation_ledger` 保持**零改表**；PG 侧从 **`V028`** 起新增 **5 张 `agent_s3_*` 表**（含合并单执行明细子表 `agent_s3_execution_units`）。

---

## 1. 总体系统架构与跨服务边界

### 1.1 系统交互总图

```mermaid
flowchart TB
    FE["wms-frontend (Vue3)<br/>形态B统一抽屉壳 /agent/drawer/feed<br/>+ 波次调度台 / 短拣异常台 / 复核台"]
    GW["wms-gateway<br/>/outbound/s3/** · /stock/s1/** · /agent/s3/** · /agent/drawer/feed<br/>三槽服务令牌隔离 (agent_service / agent_auto_exec / agent_fallback_exec)"]

    subgraph PyAgent["wms-agent (Python / FastAPI + PG ragent)"]
        AG_API["app/s3/router.py<br/>/agent/s3/events (202幂等) · 统一 /agent/drawer/feed · 审批/撤回"]
        AG_ORCH["app/s3/orchestrator.py<br/>灰区提案 / snapshotToken / 预算熔断 / Baseline对照"]
        AG_SCHED["app/s3/alarm_runner.py<br/>10s SKIP LOCKED 闹钟 / T-15/8/4/1m 梯度升级"]
        AG_PG[("PG wms_agent (V028)<br/>agent_s3_proposals / events / execution_units<br/>deadline_alarms / pre_auth_policies")]
    end

    subgraph MQ["RocketMQ (${ROCKETMQ_NAMESRV})"]
        T_ALLOC["Topic: s3.outbound.alloc<br/>(shardingKey=wh, orderly=true)"]
        T_LEDGER["Topic: s3.ledger.post<br/>(后置记账: TRANSFER / DEDUCT / LOCK / STAGING)"]
        T_GRAY["Topic: outbound.gray-area<br/>(灰区事件通知)"]
    end

    subgraph J7["wms-j7-outgoodsmanage (出货履约核心域)"]
        J7_ADAPT["s3.adapter<br/>LegacyFieldNormalizer / 值对象 / O-7修复"]
        J7_M1["s3.alloc<br/>顺序分配引擎 / 外部行退避收编"]
        J7_M2["s3.wave<br/>波次5态机 / Redis锁 / 门禁放波 / 安全撤波"]
        J7_M3["s3.shortpick & S3DownPickConfirm & S3LoadCheckHook<br/>建wm_to_down_goods / 短拣冻结 / 双入口齐套 / 取消拦截"]
        J7_RELAY["s3.bridge<br/>Outbox补发 / 灰区中继 / 只读脱敏API / S0 v2 ExecGrant执行端点"]
    end

    subgraph J6["wms-j6-stockln (唯一权威账本服务)"]
        J6_RPC["S3LedgerInternalController (/stock/s1/ledger/**)<br/>同步短RPC: allocateFromPools / releaseToPools"]
        J6_CONS["S3LedgerPostConsumer<br/>同事务: TRANSFER_OUT+IN / DEDUCT / LOCK / wm_to_up_goods+STAGING"]
        J6_SVC["S1LedgerService + S1LedgerPosting<br/>单次行锁复合原语 / postBatchInLockOrder / 前缀白名单断言"]
    end

    J8["wms-j8-exportmana<br/>路B回单反查下架明细发 s3.ledger.post 同键 DEDUCT"]
    MYSQL[("MySQL zo_wms<br/>s1_stock_lot_balance / reservation_ledger / S0 v2 幂等与Grant表<br/>wm_om_fulfill_ext / wm_wave_h / gate / short_pick / outbox / intake")]

    FE --> GW
    GW --> AG_API
    GW --> J7_M2
    J7_M1 -->|"1.前置锁库短RPC(agent_service)"| J6_RPC
    J7_M1 -.->|"按仓顺序生产/消费"| T_ALLOC
    J7_M3 -->|"2.待记账+Outbox"| T_LEDGER
    J8 -->|"路B补录"| T_LEDGER
    T_LEDGER --> J6_CONS
    J6_CONS -->|"ledger-ack 推进终态"| J7_RELAY

    J7_RELAY --> T_GRAY
    T_GRAY -->|"极薄Java中继(S1ServiceTokenClient)"| AG_API
    AG_ORCH -->|"只读源头脱敏API (agent_service)"| GW --> J7_RELAY
    AG_ORCH -->|"审批/T-1m执行 (agent_auto_exec + S0 v2 ExecGrant)"| GW --> J7_RELAY
    AG_SCHED --> AG_PG
    AG_API --> AG_PG

    J6_RPC --> J6_SVC --> MYSQL
    J6_CONS --> J6_SVC
    J7_M1 --> MYSQL
    J7_M2 --> MYSQL
    J7_M3 --> MYSQL
```

### 1.2 出库全生命周期账本闭环与双路事务模型（闭环 P0-1）

出库单从分配到扣库/退库必须形成**完整不断链的 M2 账本流转**：
`ON_HAND(physical / reserved)` $\xrightarrow{\text{分配 ALLOCATE}}$ `ON_HAND(allocated)` $\xrightarrow{\text{拣货确认 TRANSFER\_OUT+IN}}$ `IN_TRANSIT(physical)` $\xrightarrow{\text{复核路A/回单路B DEDUCT}}$ `已出库(0)`；异常分支支持 `ON_HAND(allocated)` $\xrightarrow{\text{短拣 RELEASE+LOCK}}$ `ON_HAND(locked_temp)`，以及 `IN_TRANSIT(physical)` $\xrightarrow{\text{踢单暂存 TRANSFER\_REVERT+PUTAWAY}}$ `ON_HAND@EXC-STAGE-01`。

| 通道 | 适用账本操作 | 交互与事务编排 | 故障兜底与对账闭环 |
| :--- | :--- | :--- | :--- |
| **路 1 · 前置锁库（同步短 RPC）** | `ALLOCATE`（`allocateFromPools`）、`RELEASE`（`releaseToPools`）、`S3-A` 挪用释放 | ① j7 在**无外层 DB 事务**下调 j6 `/stock/s1/ledger/allocate-batch`（单次行锁超短事务）拿 `ledgerReceiptId`；<br>② j7 本地短事务写 `wm_om_qm_i(bin_sta='I', source_*_qty)` 并推进 `alloc_status='ALLOCATED'`；<br>③ ②失败立即同步调 j6 `/stock/s1/ledger/release-batch` 补偿；再失败落 Outbox `COMPENSATE_RELEASE` | `S3BidirectionalReconcileJob` 每 5m 双向扫“有 `ALLOC` 流水超 5m 无 `wm_om_qm_i`（自动补偿释放）”与“有 `wm_om_qm_i` 无流水（标红告警）” |
| **路 2 · 后置记账（Outbox + MQ `s3.ledger.post`）** | **`DOWN_PICK_TRANSFER`**（`TRANSFER_OUT + TRANSFER_IN`）、`DEDUCT`（路 A / 路 B）、`SHORT_PICK_LOCK`（`RELEASE + LOCK`）、`SHORT_PICK_UNLOCK`（`UNLOCK`）、`STAGING_REVERT`（`TRANSFER_REVERT + PUTAWAY`）、`INTERCEPT_RETURN`（`PUTAWAY`） | ① j7（或 j8）本地事务写业务行（含拣货建 `wm_to_down_goods`）并置 `ledger_sync_status='LEDGER_PENDING'` + 同事务写 `wm_s3_outbox_event`；<br>② 投递 RocketMQ `s3.ledger.post`（同 `om_notice_id` 分区有序，确保 `DOWN_PICK_TRANSFER` 先于 `DEDUCT`/`STAGING_REVERT` 落库）；<br>③ j6 消费并在**单一本地事务**完成幂等记账（踢单/拦截同时写 `wm_to_up_goods`）；<br>④ j6 调 `/outbound/s3/ledger-ack` 幂等推进 `LEDGER_SYNCED` | 失败退避重试 3 次转 `DLQ_s3_ledger_post` + P0 告警 + 人工补偿台；双向对账查“超 10m 仍 `LEDGER_PENDING`”与“有流水未推进终态” |

> **关键顺序保障**：`s3.ledger.post` 严格以 `om_notice_id` 作为 `shardingKey` 并开启同单有序消费（或 j6 消费端校验前置余额不足时短延迟重投），从通道层确保同一订单的 `DOWN_PICK_TRANSFER`（增加 `IN_TRANSIT`）一定先于 `DEDUCT` / `STAGING_REVERT`（扣减 `IN_TRANSIT`）执行。

### 1.3 各模块增量包结构规划（对齐真实包路径，闭环 P0-3 / P0-4）

```text
zero-one-10wms/
├── wms-java/
│   ├── wms-common/src/main/java/com/zeroone/star/project/s1/
│   │   ├── ledger/
│   │   │   ├── S1LotKey.java                    # 从 wms-j6 下沉的纯值对象（解除反向依赖）
│   │   │   ├── S1LotKeyComparator.java          # 8列组合主键字典序强制比较器
│   │   │   └── S1LedgerIdemKeyBuilder.java      # 跨 j6/j7/j8 统一幂等键生成器
│   │   └── authorize/                           # 真实既有包路径（非 s1.security）
│   │       ├── S1ServiceTokenGuard.java         # 从 wms-j7 上移共用（供 j6 & j7 验签）
│   │       ├── S1ServiceTokenClient.java        # 新增：RS256 agent_service 令牌缓存与签发客户端
│   │       └── S0ExecGrantV2Verifier.java       # 复用 S2 S0 v2 契约（读写 agent_exec_grant_used）
│   ├── wms-gateway/src/main/resources/application.yaml  # 同步 inner-paths 与三槽令牌白名单（+ nacos-config/system.yaml）
│   ├── wms-j6-stockln/                          # pom.xml 补 spring-cloud-starter-stream-rocketmq
│   │   └── .../stockln/s1/ledger/
│   │       ├── S1LedgerPosting.java             # 补 op_type ↔ biz_idem_key 前缀白名单断言
│   │       ├── S1LedgerService.java             # 单次行锁复合原语 + transferOutAndIn + postBatchInLockOrder
│   │       ├── S3LedgerInternalController.java  # /stock/s1/ledger/** 短RPC（S1ServiceTokenGuard）
│   │       ├── S3LedgerPostConsumer.java        # 消费 s3.ledger.post（含同事务写 wm_to_up_goods）
│   │       └── S3BidirectionalReconcileJob.java # 双向对账与补偿
│   ├── wms-j7-outgoodsmanage/                   # pom.xml 显式补 spring-boot-starter-data-redis
│   │   └── .../outgoodsmanage/s3/
│   │       ├── config/          # S3FulfillProperties (@RefreshScope + 账本开关强联动校验)
│   │       ├── adapter/         # LegacyFieldNormalizer / 强类型值对象 / ArchUnit守卫 / O-7两步走修复
│   │       ├── domain/          # 纯内存 Evaluate/Plan/RuleDecider/PreconditionHasher（禁import旧Entity）
│   │       ├── alloc/           # RocketMQ顺序分配引擎、外部行退避收编、removeNoticeH拦截
│   │       ├── wave/            # 波次5态机、Redis锁、放波门禁、方案B PICKING推进、安全侧撤波
│   │       ├── shortpick/       # S3DownPickConfirmService（唯一建 wm_to_down_goods 点）、短拣冻结、双入口 S3LoadCheckHook、取消拦截
│   │       └── bridge/          # Outbox补发、灰区中继(识别code=9995)、/outbound/s3/readonly/**、/outbound/s3/execute/**
│   └── wms-j8-exportmana/                       # pom.xml 补 spring-cloud-starter-stream-rocketmq；路B反查下架明细补录 DEDUCT
├── wms-agent/app/
│   ├── main.py                                  # ensure_single_scan_warehouse 仅限旧 app/scan，解耦多仓 S3
│   ├── scan/migrations/                         # V028__s3_proposals_and_alarms.{up,down}.sql（避让 S2 V023~V027）
│   └── s3/
│       ├── router.py            # /agent/s3/events(202)、统一 /agent/drawer/feed、角色↔权限点映射
│       ├── repository.py        # PG agent_s3_*（含 execution_units）DAO
│       ├── orchestrator.py      # S3-A/B/C 编排、snapshotToken、预算三级熔断、Baseline对照
│       ├── tools.py             # 白名单只读工具（调 /outbound/s3/readonly/**）
│       ├── alarm_runner.py      # 10s SKIP LOCKED 闹钟、梯度升级、T-1m 重签新 jti 重试
│       └── exec_client.py       # 签发 S0 v2 ExecGrant 调 /outbound/s3/execute/**
├── wms-frontend/src/
│   ├── components/agent-drawer-shell/           # 对齐 S2 F-048 统一抽屉壳（serverNow放响应顶层）
│   └── views/outbound/                          # 新增波次调度台、短拣异常台页面（与抽屉 navTarget 联动）
└── harness/
    ├── fixtures/s3_decision_truth_table.json    # Java/Python 双端共享附录A真值表
    └── scripts/s3_synthetic_seed.py             # 固定种子合成数据生成与一键清理脚本
```

---

## 2. 数据模型、视图对齐与迁移规范

### 2.1 MySQL 侧（`zo_wms`）迁移脚本规范（闭环 P0-2 / P1-1）

> **硬工程纪律**：
> 1. 所有 S3 新表中与旧表（`zowms.sql`，统一 `utf8 COLLATE utf8_general_ci`）做 JOIN 或外键关联的业务键列（`om_notice_id`、`qm_id`、`wave_id`、`cus_code`、`goods_id`、`location_code`），**显式声明 `CHARACTER SET utf8 COLLATE utf8_general_ci`**，彻底消除跨表 JOIN 隐式字符集转换导致的索引失效、RR `FOR UPDATE` 锁全表或 `1267 Illegal mix of collations`；非关联文案列使用 `utf8mb4`；
> 2. 所有 `ALTER TABLE` / `CREATE INDEX` 必须通过 `information_schema` 幂等判断（临时存储过程执行完即 `DROP`），保证 MySQL 8.0.20+ 多次重跑零报错；
> 3. 每份迁移脚本文末必须附带**注释化 `ROLLBACK` 段**；**严禁直接修改 `zowms.sql`**。

#### (1) `migrate_s3_01_fulfill_ext_and_qm_cols.sql`

```sql
USE `zo_wms`;
SET NAMES utf8mb4;

-- 1. 订单履约扩展表（1:1 关联 wm_om_notice_h.om_notice_id；注意旧表 om_notice_id 为 varchar(32) 且非唯一，
--    应用层写入前强制校验源表同 om_notice_id 唯一性，发现重号直接隔离进 DATA_MISSING）
CREATE TABLE IF NOT EXISTS `wm_om_fulfill_ext` (
    `om_notice_id`         VARCHAR(36)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL COMMENT '出库通知单号（唯一主键）',
    `warehouse_code`       VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT 'W01',
    `cus_code`             VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL COMMENT '货主编码（唯一隔离维度）',
    `shop_code`            VARCHAR(64)   CHARACTER SET utf8 COLLATE utf8_general_ci NULL     COMMENT '同货主下店铺编码',
    `channel_code`         VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT 'UNKNOWN',
    `channel_tier`         VARCHAR(16)   NOT NULL DEFAULT 'NORMAL' COMMENT 'HIGH | MID | NORMAL | UNKNOWN',
    `cutoff_time`          DATETIME(3)   NULL     COMMENT '刚性截单时刻',
    `carrier_code`         VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NULL,
    `allow_split`          TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '0=禁止拆单(Fail-Safe)',
    `allow_line_qty_split` TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '0=禁止行内拆量',
    `order_priority`       VARCHAR(16)   NOT NULL DEFAULT 'NORMAL' COMMENT 'URGENT | NORMAL',
    `order_profile`        VARCHAR(16)   NOT NULL DEFAULT 'MULTI_ITEM' COMMENT 'B2B_BULK | SINGLE_ITEM | MULTI_ITEM',
    `alloc_status`         VARCHAR(32)   NOT NULL DEFAULT 'PENDING'
        COMMENT 'PENDING|DATA_MISSING|RED_BLOCKED|ALLOCATED|ALLOC_CONFLICT_PENDING|WAIT_REPLENISH|CANCELLED',
    `ledger_sync_status`   VARCHAR(24)   NOT NULL DEFAULT 'NONE'
        COMMENT 'NONE|LEDGER_PENDING|LEDGER_SYNCED|LEDGER_FAILED',
    `gray_proposal_id`     VARCHAR(64)   NULL,
    `version`              INT           NOT NULL DEFAULT 1,
    `created_at`           DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`           DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`om_notice_id`),
    KEY `idx_fulfill_wh_alloc` (`warehouse_code`, `alloc_status`, `cutoff_time`),
    KEY `idx_fulfill_cus_tier` (`warehouse_code`, `cus_code`, `channel_tier`, `alloc_status`),
    KEY `idx_fulfill_ledger_sync` (`ledger_sync_status`, `updated_at`),
    KEY `idx_fulfill_gray_pending` (`alloc_status`, `gray_proposal_id`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 出库订单履约扩展表';

-- 2. 幂等为 wm_om_qm_i 增补 3 列来源池数量与 2 个索引（存量行保持 NULL 走候波收编）
DROP PROCEDURE IF EXISTS `sp_s3_migrate_om_qm_cols`;
DELIMITER $$
CREATE PROCEDURE `sp_s3_migrate_om_qm_cols`()
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_om_qm_i' AND COLUMN_NAME = 'source_high_qty') THEN
        ALTER TABLE `wm_om_qm_i` ADD COLUMN `source_high_qty` DECIMAL(14,3) NULL DEFAULT NULL COMMENT '高门槛预留池来源量(NULL=外部未收编)';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_om_qm_i' AND COLUMN_NAME = 'source_mid_qty') THEN
        ALTER TABLE `wm_om_qm_i` ADD COLUMN `source_mid_qty` DECIMAL(14,3) NULL DEFAULT NULL COMMENT '中门槛预留池来源量';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_om_qm_i' AND COLUMN_NAME = 'source_free_qty') THEN
        ALTER TABLE `wm_om_qm_i` ADD COLUMN `source_free_qty` DECIMAL(14,3) NULL DEFAULT NULL COMMENT '普通可售池来源量';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_om_qm_i' AND INDEX_NAME = 'idx_om_qm_wave_sta') THEN
        CREATE INDEX `idx_om_qm_wave_sta` ON `wm_om_qm_i` (`wave_id`, `bin_sta`, `id`);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wm_om_qm_i' AND INDEX_NAME = 'idx_om_qm_unwaved_intake') THEN
        CREATE INDEX `idx_om_qm_unwaved_intake` ON `wm_om_qm_i` (`bin_sta`, `wave_id`, `source_high_qty`, `id`);
    END IF;
END$$
DELIMITER ;
CALL `sp_s3_migrate_om_qm_cols`();
DROP PROCEDURE IF EXISTS `sp_s3_migrate_om_qm_cols`;

-- 3. 外部预写行级收编与指数退避治理表（保老表极薄）
CREATE TABLE IF NOT EXISTS `wm_om_qm_intake_state` (
    `qm_id`           VARCHAR(36)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL COMMENT '关联 wm_om_qm_i.id',
    `om_notice_id`    VARCHAR(36)  CHARACTER SET utf8 COLLATE utf8_general_ci NULL,
    `warehouse_code`  VARCHAR(32)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT 'W01',
    `intake_status`   VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | INGESTED | FAILED | MANUAL',
    `fail_reason`     VARCHAR(255) NULL,
    `attempt_count`   INT          NOT NULL DEFAULT 0,
    `next_retry_at`   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`qm_id`),
    KEY `idx_intake_scan` (`warehouse_code`, `intake_status`, `next_retry_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 外部预写下架任务行级收编退避状态表';

-- ROLLBACK（人工确认后执行，先备份）：
-- DROP TABLE IF EXISTS `wm_om_qm_intake_state`;
-- DROP INDEX `idx_om_qm_unwaved_intake` ON `wm_om_qm_i`;
-- DROP INDEX `idx_om_qm_wave_sta` ON `wm_om_qm_i`;
-- ALTER TABLE `wm_om_qm_i` DROP COLUMN `source_free_qty`, DROP COLUMN `source_mid_qty`, DROP COLUMN `source_high_qty`;
-- DROP TABLE IF EXISTS `wm_om_fulfill_ext`;
```

#### (2) `migrate_s3_02_wave_and_shortpick.sql`（含 `md_bin` 预置 `EXC-STAGE-01` 与 `wm_to_down_goods` 关联键）

```sql
USE `zo_wms`;
SET NAMES utf8mb4;

-- 4. 波次主表
CREATE TABLE IF NOT EXISTS `wm_wave_h` (
    `wave_id`            VARCHAR(40)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL COMMENT 'BC+yyyyMMddHHmmss+6位序列/雪花码',
    `warehouse_code`     VARCHAR(32)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT 'W01',
    `wave_type`          VARCHAR(16)  NOT NULL COMMENT 'B2B_BULK | SINGLE_ITEM | MULTI_ITEM | URGENT_SMALL',
    `temp_zone`          VARCHAR(32)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `carrier_code`       VARCHAR(32)  CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `cutoff_bucket`      VARCHAR(32)  NOT NULL,
    `cutoff_time`        DATETIME(3)  NOT NULL,
    `status`             VARCHAR(20)  NOT NULL DEFAULT 'DRAFT'
        COMMENT 'DRAFT | RELEASED | PICKING | COMPLETED | CANCELLED | CANCELLED_EMPTY',
    `order_count`        INT          NOT NULL DEFAULT 0,
    `line_count`         INT          NOT NULL DEFAULT 0,
    `kicked_order_count` INT          NOT NULL DEFAULT 0,
    `attempt_seq`        INT          NOT NULL DEFAULT 1 COMMENT '放波轮次，撤波递增并对齐 wm_ops_state_event',
    `config_hash`        VARCHAR(64)  NOT NULL,
    `gray_proposal_id`   VARCHAR(64)  NULL,
    `version`            INT          NOT NULL DEFAULT 1,
    `created_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `released_at`        DATETIME(3)  NULL,
    `updated_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`wave_id`),
    KEY `idx_wave_bucket_sta` (`warehouse_code`, `temp_zone`, `cutoff_bucket`, `carrier_code`, `status`),
    KEY `idx_wave_wh_sta_cut` (`warehouse_code`, `status`, `cutoff_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 波次主表';

-- 5. 集群放波门禁锁表
CREATE TABLE IF NOT EXISTS `wm_wave_release_gate` (
    `warehouse_code` VARCHAR(32) CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `last_wave_id`   VARCHAR(40) CHARACTER SET utf8 COLLATE utf8_general_ci NULL,
    `updated_at`     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`warehouse_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 集群放波串行门禁行锁表';

INSERT IGNORE INTO `wm_wave_release_gate` (`warehouse_code`) VALUES ('W01');

-- 预置 EXC-STAGE-01 真实 ON_HAND 异常暂存库位（满足 wv_stock INNER JOIN md_bin 硬约束，闭环 P0-2）
INSERT IGNORE INTO `md_bin` (`id`, `create_name`, `create_by`, `create_date`, `ku_wei_bian_ma`, `ku_wei_tiao_ma`, `ku_wei_lei_xing`, `ku_wei_shu_xing`, `ting_yong`, `bin_store`)
VALUES ('s3-exc-stage-01', 'system', 'system', NOW(), 'EXC-STAGE-01', 'EXC-STAGE-01', '异常暂存', '良品', 'N', 'W01');

-- 6. 短拣异常表
CREATE TABLE IF NOT EXISTS `wm_short_pick_exception` (
    `id`                   BIGINT        NOT NULL AUTO_INCREMENT,
    `exception_no`         VARCHAR(40)   NOT NULL,
    `warehouse_code`       VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT 'W01',
    `om_notice_id`         VARCHAR(36)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `wave_id`              VARCHAR(40)   CHARACTER SET utf8 COLLATE utf8_general_ci NULL,
    `qm_id`                VARCHAR(36)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `cus_code`             VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `goods_id`             VARCHAR(64)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `location_code`        VARCHAR(64)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `pallet_id`            VARCHAR(64)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT '',
    `goods_batch`          VARCHAR(64)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT '',
    `pro_data`             VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL DEFAULT '',
    `base_unit`            VARCHAR(32)   CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL,
    `expected_qty`         DECIMAL(14,3) NOT NULL,
    `actual_qty`           DECIMAL(14,3) NOT NULL,
    `short_qty`            DECIMAL(14,3) NOT NULL,
    `remaining_locked_qty` DECIMAL(14,3) NOT NULL COMMENT 'S3 UNLOCK 上限校验依据',
    `reason_code`          VARCHAR(16)   NOT NULL COMMENT 'NOT_FOUND | DAMAGED | EXPIRED | WRONG_LOT',
    `status`               VARCHAR(20)   NOT NULL DEFAULT 'OPEN'
        COMMENT 'OPEN | RESOLVING | GRAY_PENDING | RESOLVED | ESCALATED',
    `ledger_sync_status`   VARCHAR(24)   NOT NULL DEFAULT 'LEDGER_PENDING'
        COMMENT 'LEDGER_PENDING | LEDGER_SYNCED | LEDGER_FAILED',
    `repick_depth`         TINYINT       NOT NULL DEFAULT 0,
    `auto_unlock_count`    TINYINT       NOT NULL DEFAULT 0,
    `lock_ttl_at`          DATETIME(3)   NULL,
    `gray_proposal_id`     VARCHAR(64)   NULL,
    `version`              INT           NOT NULL DEFAULT 1,
    `created_at`           DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`           DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_short_pick_no` (`exception_no`),
    KEY `idx_sp_order_sta` (`om_notice_id`, `status`),
    KEY `idx_sp_ttl_scan` (`status`, `reason_code`, `auto_unlock_count`, `lock_ttl_at`),
    KEY `idx_sp_ledger_sync` (`ledger_sync_status`, `updated_at`),
    CONSTRAINT `chk_sp_qty_valid` CHECK (`expected_qty` > 0 AND `actual_qty` >= 0 AND `short_qty` > 0 AND `remaining_locked_qty` >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 短拣异常与原位冻结闭环表';

-- 7. S3 本地 Outbox 表（含 DOWN_PICK_TRANSFER 闭环 P0-1）
CREATE TABLE IF NOT EXISTS `wm_s3_outbox_event` (
    `id`             BIGINT       NOT NULL AUTO_INCREMENT,
    `event_id`       VARCHAR(64)  NOT NULL,
    `topic`          VARCHAR(64)  NOT NULL COMMENT 's3.ledger.post | outbound.gray-area | s3.outbound.alloc',
    `sharding_key`   VARCHAR(64)  NOT NULL,
    `biz_type`       VARCHAR(32)  NOT NULL
        COMMENT 'DOWN_PICK_TRANSFER|DEDUCT|SHORT_PICK_LOCK|SHORT_PICK_UNLOCK|STAGING_REVERT|INTERCEPT_RETURN|COMPENSATE_RELEASE|GRAY_A|GRAY_B|GRAY_C',
    `biz_id`         VARCHAR(64)  NOT NULL,
    `payload_json`   TEXT         NOT NULL,
    `status`         VARCHAR(16)  NOT NULL DEFAULT 'NEW' COMMENT 'NEW | SENT | CONFIRMED | DEAD',
    `retry_count`    INT          NOT NULL DEFAULT 0,
    `next_retry_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `last_error`     VARCHAR(500) NULL,
    `created_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_s3_outbox_event_id` (`event_id`),
    KEY `idx_outbox_poll` (`status`, `next_retry_at`, `id`),
    KEY `idx_outbox_biz` (`biz_type`, `biz_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='S3 跨服务可靠消息 Outbox 表';

-- 复用 S2 S0 v2 防重放表：确保 agent_exec_grant_used.scenario_code 注释与枚举支持 S3
-- （表结构本身由 S2 Slice 0 建表，S3 不重复建第二套）

-- ROLLBACK（人工确认后执行，先备份）：
-- DROP TABLE IF EXISTS `wm_s3_outbox_event`;
-- DROP TABLE IF EXISTS `wm_short_pick_exception`;
-- DELETE FROM `md_bin` WHERE `id` = 's3-exc-stage-01';
-- DROP TABLE IF EXISTS `wm_wave_release_gate`;
-- DROP TABLE IF EXISTS `wm_wave_h`;
```

#### (3) `wm_to_up_goods` 暂存行规范与 M2 `RECON_1 / RECON_2` 同步修订（闭环 P0-2）

1. **`wm_to_up_goods.order_id`（`varchar(36)`）防超长规范**：
   - 严禁拼接 `'S3-INTERCEPT-' + om_notice_id`（会突破 36 字符报 MySQL 1406）；
   - 改用固定 **24 字符短键**：踢单暂存写 **`S3ST` + 20 位短流水号**，已复核未发车拦截写 **`S3IR` + 20 位短流水号**；
   - `order_type_code` 固定写 **`'99_S3_STAGE'`**，原 `om_notice_id` 存入 `wm_to_up_goods.im_cus_code`（或 `wm_s3_outbox_event.biz_id`）实现双保险追溯与 S2 入库统计隔离；
   - `ku_wei_bian_ma = 'EXC-STAGE-01'`（已通过 `INSERT IGNORE INTO md_bin` 预置）。
2. **修复 M2 `RECON_1` 分配即熔断缺陷（Slice 0 必改 `M2-reconciliation-sql-draft.sql`）**：
   - 原 `RECON_1` 用 `wv_stock`（其底层 `wv_today_stock_move` 含 `wm_om_qm_i` 负项且 `CAST(SUM(...) AS SIGNED)` 截断小数）直接对拍 `s1_stock_lot_balance(ON_HAND).physical_qty`，只要模块 1 落单即必报差额触发 `DRIFT_FROZEN`；
   - **修正口径**：`RECON_1` 改为**直接按基表聚合在库物理量**（`wm_his_stock_data` 最新结存 + 当日 `wm_to_up_goods` 正向 − 当日 `wm_to_down_goods` 负向，保留 `DECIMAL(14,3)` 不截断）与 `s1_stock_lot_balance(ON_HAND).physical_qty` 做 0 容忍对拍；同时将 `wm_om_qm_i(bin_sta IN ('I','N'))` 汇总单独与 `allocated_outbound_qty` 对拍。
3. **修订 M2 `RECON_2` 与两处历史迁移脚本（Slice 0）**：
   - `M2-reconciliation-sql-draft.sql` `RECON_2`：对 `order_type_code = '99_S3_STAGE'` 且 `goods_unit = base_unit` 的拆零暂存行执行同单位校验 `goods_qua == base_goodscount`；
   - `migrate_s1_stock_reservation_ledger.sql:33` 枚举注释同步为 `RESERVE_HIGH|RESERVE_MID|RESERVE_RELEASE|TTL_LOCK|TTL_RESTORE`；
   - `migrate_s1_stock_lot_balance.sql:63` 期初回填 `IN_TRANSIT` 口径同步为“已下架且未达 `md_om_sta_whitelist` 扣减终态且无回单”。

---

### 2.2 PostgreSQL 侧（`wms_agent`）迁移规范（顺延至 **`V028`**，闭环 P0-3 / P2-3）

迁移文件位于 `zero-one-10wms/wms-agent/app/scan/migrations/`：**`V028__s3_proposals_and_alarms.up.sql`** 与 **`V028__s3_proposals_and_alarms.down.sql`**（避让 S2 已占用的 `V023 ~ V027`）。严格遵守 `test_s1_migrations.py` 契约：**全部对象显式使用 `wms_agent.` 前缀、禁用 `SET search_path`、`down.sql` 按外键逆序以 `{table}_v028_backup` 备份后再删表**。

```sql
-- V028__s3_proposals_and_alarms.up.sql
-- 1. S3 统一灰区提案表（支持 S3-FR-A-02 5分钟多单合并：补 decision_unit_ids_json）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_proposals (
    proposal_id              VARCHAR(64)  PRIMARY KEY,
    event_id                 VARCHAR(64)  NOT NULL UNIQUE,
    scenario                 VARCHAR(8)   NOT NULL CHECK (scenario IN ('S3_A', 'S3_B', 'S3_C')),
    warehouse_code           VARCHAR(32)  NOT NULL,
    cus_code                 VARCHAR(32)  NULL,
    shop_code                VARCHAR(64)  NULL,
    decision_unit_id         VARCHAR(64)  NOT NULL,          -- 主决策单元 ID（兼容索引与单单场景）
    decision_unit_ids_json   JSONB        NOT NULL DEFAULT '[]'::jsonb, -- Canonical 排序的合并决策单元列表（对齐 S0 v2）
    revision                 INT          NOT NULL DEFAULT 1, -- 修改采纳重算递增版本号（对齐 S0 v2）
    status                   VARCHAR(24)  NOT NULL DEFAULT 'PENDING_APPROVAL'
        CHECK (status IN (
            'PENDING_APPROVAL', 'AWAITING_COUNTERSIGN', 'ESCALATING',
            'APPROVED', 'PRE_AUTH_EXEC', 'REJECTED', 'VETOED', 'EXPIRED',
            'STALE', 'EXECUTING', 'EXECUTED', 'PARTIALLY_EXECUTED', 'FAILED', 'FROZEN_READONLY'
        )),
    approval_tier            VARCHAR(16)  NOT NULL CHECK (approval_tier IN ('SMALL_B2C', 'LARGE_OR_B2B')),
    required_signers_json    JSONB        NOT NULL,
    selected_option_id       VARCHAR(32)  NULL,
    precondition_hash        VARCHAR(64)  NOT NULL,          -- j7 单端确定性计算透传
    snapshot_token           VARCHAR(64)  NOT NULL,
    config_hash              VARCHAR(64)  NOT NULL,
    evidence_verified        BOOLEAN      NOT NULL DEFAULT FALSE,
    evidence_json            JSONB        NOT NULL,          -- 应用层强控 < 64KB
    payload_json             JSONB        NOT NULL,
    wait_exhausted_keys      JSONB        NOT NULL DEFAULT '[]'::jsonb,
    pre_auth_policy_id       VARCHAR(64)  NULL,
    pre_auth_policy_version  INT          NULL,
    deadline_at              TIMESTAMPTZ  NOT NULL,
    escalation_level         SMALLINT     NOT NULL DEFAULT 0,
    degraded_mode            BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_s3_prop_drawer ON wms_agent.agent_s3_proposals (warehouse_code, status, deadline_at);
CREATE INDEX IF NOT EXISTS idx_s3_prop_unit ON wms_agent.agent_s3_proposals (scenario, decision_unit_id, status);
CREATE INDEX IF NOT EXISTS idx_s3_prop_cus_shop ON wms_agent.agent_s3_proposals (cus_code, shop_code, status);

-- 2. 合并提案单据级执行结果子表（支撑 PARTIALLY_EXECUTED 精准追踪，闭环 P2-3）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_execution_units (
    id                 BIGSERIAL    PRIMARY KEY,
    proposal_id        VARCHAR(64)  NOT NULL REFERENCES wms_agent.agent_s3_proposals(proposal_id),
    option_id          VARCHAR(32)  NOT NULL,
    decision_unit_id   VARCHAR(64)  NOT NULL,
    idempotency_key    VARCHAR(128) NOT NULL UNIQUE,
    status             VARCHAR(20)  NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'EXECUTED', 'STALE', 'FAILED')),
    error_code         VARCHAR(64)  NULL,
    detail_json        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_s3_exec_unit_pid ON wms_agent.agent_s3_execution_units (proposal_id, status);

-- 3. 提案不可变审计事件表
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_proposal_events (
    id                 BIGSERIAL    PRIMARY KEY,
    proposal_id        VARCHAR(64)  NOT NULL REFERENCES wms_agent.agent_s3_proposals(proposal_id),
    event_type         VARCHAR(32)  NOT NULL
        CHECK (event_type IN (
            'CREATED', 'SIGN_APPROVED', 'SIGN_WITHDRAWN', 'PARAMS_MODIFIED',
            'REJECTED', 'VETOED', 'ESCALATED', 'PRE_AUTH_TRIGGERED',
            'EXEC_DISPATCHED', 'EXEC_SUCCEEDED', 'EXEC_PARTIAL', 'EXEC_STALE', 'EXEC_FAILED'
        )),
    actor_id           VARCHAR(64)  NOT NULL,
    actor_role_perm    VARCHAR(64)  NULL,
    request_hash       VARCHAR(64)  NULL,
    detail_json        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_s3_prop_evt_pid ON wms_agent.agent_s3_proposal_events (proposal_id, id);

-- 4. 生死线闹钟与梯度催办调度表
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_deadline_alarms (
    alarm_id           VARCHAR(64)  PRIMARY KEY,
    alarm_type         VARCHAR(24)  NOT NULL
        CHECK (alarm_type IN ('WAIT_REPLENISH', 'WAIT_CONSOLIDATE', 'EXPEDITE_PUTAWAY', 'APPROVAL_ESCALATION')),
    scenario           VARCHAR(8)   NOT NULL,
    warehouse_code     VARCHAR(32)  NOT NULL,
    target_key         VARCHAR(128) NOT NULL,
    proposal_id        VARCHAR(64)  NULL REFERENCES wms_agent.agent_s3_proposals(proposal_id),
    source_ref_id      VARCHAR(64)  NULL,
    fire_at            TIMESTAMPTZ  NOT NULL,
    status             VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'FIRED', 'CANCELLED', 'EXHAUSTED')),
    retry_count        SMALLINT     NOT NULL DEFAULT 0,
    locked_until       TIMESTAMPTZ  NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_s3_alarm_active
    ON wms_agent.agent_s3_deadline_alarms (alarm_type, target_key)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_s3_alarm_due
    ON wms_agent.agent_s3_deadline_alarms (status, fire_at)
    WHERE status = 'ACTIVE';

-- 5. 仓经理事前授权预案表（一期白名单仅限 S3_B · RELEASE_SMALL_WAVE_NOW）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_pre_auth_policies (
    policy_id          VARCHAR(64)  PRIMARY KEY,
    warehouse_code     VARCHAR(32)  NOT NULL,
    scenario           VARCHAR(8)   NOT NULL CHECK (scenario = 'S3_B'),
    allowed_action     VARCHAR(32)  NOT NULL CHECK (allowed_action = 'RELEASE_SMALL_WAVE_NOW'),
    policy_version     INT          NOT NULL DEFAULT 1,
    constraints_json   JSONB        NOT NULL,
    signed_by          VARCHAR(64)  NOT NULL,
    effective_from     TIMESTAMPTZ  NOT NULL,
    effective_to       TIMESTAMPTZ  NOT NULL,
    status             VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED', 'EXPIRED')),
    revoked_by         VARCHAR(64)  NULL,
    revoked_at         TIMESTAMPTZ  NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_s3_preauth_wh_active
    ON wms_agent.agent_s3_pre_auth_policies (warehouse_code, scenario, status, effective_to);
```

```sql
-- V028__s3_proposals_and_alarms.down.sql（严格外键逆序 + _v028_backup 命名规范）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_deadline_alarms_v028_backup AS SELECT * FROM wms_agent.agent_s3_deadline_alarms;
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_proposal_events_v028_backup AS SELECT * FROM wms_agent.agent_s3_proposal_events;
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_execution_units_v028_backup AS SELECT * FROM wms_agent.agent_s3_execution_units;
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_proposals_v028_backup AS SELECT * FROM wms_agent.agent_s3_proposals;
CREATE TABLE IF NOT EXISTS wms_agent.agent_s3_pre_auth_policies_v028_backup AS SELECT * FROM wms_agent.agent_s3_pre_auth_policies;

DROP TABLE IF EXISTS wms_agent.agent_s3_deadline_alarms;
DROP TABLE IF EXISTS wms_agent.agent_s3_proposal_events;
DROP TABLE IF EXISTS wms_agent.agent_s3_execution_units;
DROP TABLE IF EXISTS wms_agent.agent_s3_proposals;
DROP TABLE IF EXISTS wms_agent.agent_s3_pre_auth_policies;
```

---

## 3. M2 账本服务扩展与双向对账设计（`wms-j6` + `wms-common`）

### 3.1 `wms-common` 无状态协议件（解除反向依赖，闭环 P0-3 / P0-4）

1. **`S1LotKey`**（由 `wms-j6-stockln` 下沉至 `wms-common` `com.zeroone.star.project.s1.ledger`）+ **`S1LotKeyComparator`**（8 列字典序升序，null 归一为空串）。
2. **`S1LedgerIdemKeyBuilder`**（跨 j6 / j7 / j8 唯一幂等键生成）：
   - 分配基键：`ALLOC:<qmId>`（派生 `:RREL_H` / `:RREL_M` / `:ALLOC`）；
   - 释放基键：`REL:<reason>:<qmId>:<seq>`（派生 `:REL` / `:RES_H` / `:RES_M`）；
   - **下架确认双边移位（闭环 P0-1）**：`XFER:<downGoodsId>`（派生 `:OUT` / `:IN`）；
   - **路 A / 路 B 扣库（闭环 P1-3）**：`DEDUCT:<omNoticeId>:<downGoodsId>`（**`<lineId>` 唯一锁定为 `wm_to_down_goods.id`**，与 8 列 `S1LotKey` 1:1 对应，避免多批次下架碰撞）；
   - 短拣冻结/解锁：`S3:<REASON>:<exceptionId>` / `S3:UNLOCK:<exceptionId>:<attempt>`；
   - 踢单暂存：`S3:STAGE:<downGoodsId>`（派生 `:REVERT` / `:PUTAWAY`）；
   - 已复核未发车拦截退库：`S3:INTERCEPT_RETURN:<downGoodsId>`。
3. **`S1ServiceTokenGuard`**（由 `wms-j7` 上移至 `wms-common` `com.zeroone.star.project.s1.authorize`，j6 与 j7 共用）+ **`S1ServiceTokenClient`**（供 `wms-j7` 获取/缓存 RS256 `agent_service` 令牌，用于调 `wms-j6` 短 RPC 与调 Python `POST /agent/s3/events`）。

### 3.2 `wms-j6-stockln` 单次行锁复合原语与防半重放（闭环 P0-1 / P2-2）

1. **`S1LedgerPosting.apply` 前缀白名单断言（`M2-CONV-3`）**：`TTL_LOCK / TTL_RESTORE` 强制 `biz_idem_key` 以 `S1:` 开头；`LOCK / UNLOCK` 强制以 `S3:` 开头，违例抛 `S1LedgerViolationException`。
2. **单次行锁与防半边重放纪律（P2-2）**：所有新增复合原语严禁循环调 `post()` 多次加锁自增 `version`，必须在**单次 `selectForUpdate`（双键按 `S1LotKeyComparator` 先小后大锁 2 行）**内整组查询所有派生子幂等键：
   - 全部已存在 → 返回 `replayed=true`；
   - **部分存在、部分缺失 → 立即抛 `S1LedgerViolationException("半边重放异常")`**，严禁静默补写；
   - 全部不存在 → 在内存中连续应用 `S1LedgerPosting.apply` 推导最终行，执行**单次 `updateByVersion`** + **批量插入全部子流水**。
3. **5 个核心原语方法**：
   - `allocateFromPools(key, qHigh, qMid, qFree, baseBizKey, channelCode, operatorId)`；
   - `releaseToPools(key, qHigh, qMid, qFree, baseBizKey, channelCode, operatorId)`（锁内验 `ttl_expires_at`，未过期且 `qHigh > 0` 必验合规 `channelCode` 满足 I-5，过期回 `free` 返 `ttlExpiredToFree=true` 写应用日志）；
   - **`transferOutAndIn(onHandKey, inTransitKey, qty, baseBizKey, operatorId)`**（新增，闭环 P0-1：按 `S1LotKeyComparator` 双键加锁，同事务 `TRANSFER_OUT(ON_HAND)` + `TRANSFER_IN(IN_TRANSIT)`）；
   - `revertInTransitToStaging(inTransitKey, stagingOnHandKey, qty, baseBizKey, operatorId)`（按 `S1LotKeyComparator` 双键加锁，同事务 `TRANSFER_REVERT + PUTAWAY`）；
   - `postBatchInLockOrder(List<S1LedgerCommand> commands)`（强制按 `S1LotKeyComparator` 排序加锁）。
4. **`S3LedgerInternalController`（`/stock/s1/ledger/**`）**：暴露同步短 RPC `POST /stock/s1/ledger/allocate-batch` 与 `POST /stock/s1/ledger/release-batch`（`S1ServiceTokenGuard` 鉴权）。
5. **`S3LedgerPostConsumer`（消费 `s3.ledger.post`）**：单一本地事务按 `biz_type` 分发执行 `transferOutAndIn`（`DOWN_PICK_TRANSFER`）、`DEDUCT`、`RELEASE+LOCK`、`UNLOCK`、`wm_to_up_goods(order_id='S3ST...', order_type_code='99_S3_STAGE') + revertInTransitToStaging`（`STAGING_REVERT`）、`wm_to_up_goods(order_id='S3IR...', order_type_code='99_S3_STAGE') + PUTAWAY`（`INTERCEPT_RETURN`）、`COMPENSATE_RELEASE`；事务提交后经 `S1ServiceTokenClient` 回调 `/outbound/s3/ledger-ack` 推进 j7 终态。

---

## 4. 防腐层设计与 `O-7` 串货漏洞修复（`wms-j7` `s3.adapter`）

### 4.1 `LegacyFieldNormalizer` 与 ArchUnit 守卫

- 输出 `NormalizedField<T>(value, rawValue, normalizedText, ruleId, status)`：
  - **可清洗（`CLEANED`）**：`trim`、整数补零至 3 位小数、标准日期分隔符归一（`yyyy-MM-dd` / `yyyy/MM/dd` / `yyyyMMdd`）、空串转 `MISSING`；全角/千分位/日期带时间按字段级配置显式开启；所有清洗落结构化留痕日志；
  - **直接拒收（`PARSE_FAILED → DATA_MISSING`）**：非数字/汉字字符、非负字段负数、科学计数法、超 3 位小数、非法日期；
  - **`base_goodscount` 取数**：优先 `base_goodscount`；空且 `goods_qua` 与 `chl_shl` 合法时按 M2 D4 回算 `goods_qua * chl_shl` 并打质量告警，否则 `DATA_MISSING`；
  - **`delv_data` 推导截单**：无时分秒时查承运商截单日历拼接；**日历未配置直接 `DATA_MISSING`**（绝不兜底 `23:59:59`）。
- **ArchUnit 编译期守卫（`S3ArchitectureGuardTest`）**：禁止 `..outgoodsmanage.s3.domain..` 直接 import `WmOmQmI`、`WmToDownGoods`、`WmInQmI`、`WmOmNoticeI`，强制经 `s3.adapter` 映射为强类型枚举与值对象。

### 4.2 外部预写行收编退避与监控

- 定时扫 `wm_om_qm_i(bin_sta='I', wave_id IS NULL, source_high_qty IS NULL)` 关联 `wm_om_qm_intake_state`（`intake_status IN ('PENDING','FAILED') AND next_retry_at <= NOW()`）；
- 校验通过调 j6 短 RPC 补登并回填 3 列置 `INGESTED`；失败指数退避（`1m → 5m → 15m → 60m`），`attempt_count >= 5` 或硬合规拒绝置 **`MANUAL`** 转人工队列（修复后经 `POST /outbound/s3/intake/{qmId}/reset` 重置）；监控 `FAILED / MANUAL` 行数与重试成功率。

### 4.3 `O-7` 串货漏洞两步走修复（无条件生效，闭环 P0-5）

1. **Step 1（Slice 0 立即生效，兼容存量无 `id` 批量 DTO）**：
   - `WmToDownGoodsMapper.xml` 永久移除 `SET cus_code = #{cusCode}`；
   - `updateByGoodsAndOrder` 改为 `WHERE id = #{id} AND cus_code = #{cusCode}`；
   - `updateBatchByGoodsAndOrder` 全部 **6 处 `CASE WHEN`** 改按 `WHEN id = #{dto.id}` 匹配并**全部补齐 `ELSE <原列名>`**（彻底修复未传列被批量抹 `NULL` 缺陷）；同步将 `selectByGoodsAndOrderForUpdate` 与 `WmToDownGoodsServiceImpl.java:466-485` 的 `pairKey` 改按 `id` 定位；
   - **存量批量 DTO（`AdPickModifyBaseDTO` 仅传 `goodsName`、`imCusCode`）过渡兼容**：Service 层当入参未传 `id` 时，按 **`(goods_name, im_cus_code)` 结合当前登录用户允许的货主范围 `cus_code IN (...)`** 精确反查唯一主键 `id`——查出 `0` 行报 404，查出 **`> 1` 行直接抛 `AmbiguousDownGoodsRowException`（HTTP 409）拒绝防串货**；
2. **Step 2（前端排期）**：前端下架修改页补传主键 `id`，线上零旧调用后下线反查过渡代码。

---

## 5. 前置三块轻量确定性闭环详细设计

### 5.1 模块 1 · 轻量出库分配引擎（RocketMQ 顺序消费版）

- Topic `s3.outbound.alloc`（`shardingKey = warehouse_code`，`orderly: true`，`${ROCKETMQ_NAMESRV}`，单测走 Mock Binder）；微批最多 200 行，**按整单每 10~20 单切一个短事务**；
- 毒丸隔离：消费端外层捕获业务异常当场写 `DATA_MISSING / RED_BLOCKED` 确认消费，绝不卡死同仓队列；
- 排队序 `cutoff_time ASC → channel_weight DESC → create_date ASC`，同 `cus_code` + 三层漏斗 + FEFO/Best-Fit + 分层原子性（禁拆整单原子、可拆行级原子）→ 调 j6 `/stock/s1/ledger/allocate-batch` → 本地落 `wm_om_qm_i(bin_sta='I', source_*_qty)`；凑不满且有活路写 `ALLOC_CONFLICT_PENDING` + Outbox 推 `outbound.gray-area`。

### 5.2 模块 2 · 轻量波次管理（防死锁 + 补齐事件粒度，闭环 P1-2）

- **定时组波**：使用 `StringRedisTemplate`（j7 `pom.xml` 显式引入 `spring-boot-starter-data-redis`）执行 `SET lock:s3:wave:{wh} <token> NX PX 30000` + Lua 校验 token 释放；硬分桶 + 三形态切片 + `B-02c` 急单小波直通出 `DRAFT`；`wave_id = BC + yyyyMMddHHmmss + 6位序列/雪花码`。
- **集群放波（补写 `CREATED` 事件，闭环 P1-2）**：
  1. `wm_wave_release_gate(warehouse_code) FOR UPDATE`（Level 0）复查 WIP；
  2. `wm_wave_h(wave_id) FOR UPDATE`（Level 1）验 `DRAFT`；
  3. 有序主键点锁 `UPDATE wm_om_qm_i SET bin_sta='N', wave_id=#{waveId} WHERE id IN (有序id) AND bin_sta='I' AND wave_id IS NULL`，受影响行数不符整事务回滚；
  4. **同事务补写 `wm_ops_state_event`**（每条 `qm_id` 记 `entity_type='WM_OM_QM_I', entity_id=qm_id, wave_id=wave_id, stage='DOWN_PICK', action='CREATED', attempt_seq=wave.attempt_seq`），确保安全侧撤波判据有真实基准事件。
- **方案 B 防 AB-BA 死锁**：拣货主事务不碰 `wm_wave_h`，仅在 `afterCommit` 独立短事务执行 `UPDATE wm_wave_h SET status='PICKING', version=version+1 WHERE wave_id=? AND status='RELEASED'`。
- **安全侧三级开拣判据与全波点锁撤波**：
  1. 一级事件判据：核验 `wm_ops_state_event` 中存在该波次当前 `attempt_seq` 的 `CREATED` 事件（若 0 条说明埋点缺失/停写 → 保守按已开拣拒撤），且该波次所有 `qm_id` 及其关联 `wm_to_down_goods.id`（`entity_type IN ('WM_OM_QM_I','WM_TO_DOWN')`）均无 `STARTED(EXPLICIT_SCAN)` 或 `COMPLETED`；
  2. 二级实拣判据：关联 `wm_to_down_goods.goods_quaok` 全为 `0`；
  3. 三级全波点锁兜底：锁 `wm_wave_h` 后执行 `UPDATE wm_om_qm_i SET bin_sta='I', wave_id=NULL WHERE id IN (全波active行有序id) AND bin_sta='N' AND wave_id=#{waveId}`，受影响行数 `<` 预期 active 行数即整事务回滚；成功则置 `CANCELLED`、`attempt_seq + 1` 并写 `REVERTED` 事件。

### 5.3 模块 3 · 拣货建行、短拣冻结、双入口 `S3LoadCheckHook` 与取消拦截（闭环 P0-1 / P0-5 / P1-3）

- **唯一拣货建行入口 `S3DownPickConfirmService`（接管/增强 `TaskConfirmServiceImpl.batchConfirmTask`）**：
  - 现场提交实拣量 `actualQty`（支持全拣与部分实拣+短拣）：
    - 校验 `0 <= actualQty <= expectedQty`；将 `wm_om_qm_i.bin_sta` 置 `'Y'`；
    - 若 `actualQty > 0`：同事务 **`INSERT INTO wm_to_down_goods`**（产出主键 `downGoodsId`，记 `qm_id` 关联）+ 写 Outbox **`s3.ledger.post(biz_type='DOWN_PICK_TRANSFER', shardingKey=omNoticeId)`**（触发 j6 `transferOutAndIn`）；
    - 若 `shortQty = expectedQty - actualQty > 0`：同事务落 `wm_short_pick_exception(remaining_locked_qty=shortQty)` + 写 Outbox **`s3.ledger.post(biz_type='SHORT_PICK_LOCK')`**，随后判 `repick_depth=0` 自动补拣或入 `GRAY_PENDING`；
  - TTL 自动解锁作业仅扫 `NOT_FOUND / WRONG_LOT` 且 `auto_unlock_count=0 AND lock_ttl_at <= NOW()`，事务内扣减 `remaining_locked_qty` 至 `0` 并写 Outbox `SHORT_PICK_UNLOCK`（1:1 绑定 `exception.id`）。
- **双入口 `S3LoadCheckHook`（闭环 P0-5）**：
  - **同时挂载 `LoadCheckServiceImpl.oneClickReview` 与 `LoadCheckServiceImpl.updateBatchCheck`**（为 `updateBatchCheck` 补齐 `@Transactional` + `selectNoticeForUpdate` 行锁，堵死无锁旁路）；
  - 锁内执行：① `allow_split=false` 未齐套抛 409 硬拦截；② 复核扫出温层/效期不符阻止放行并同事务自动生成 `EXPIRED/WRONG_LOT` 短拣异常单回流模块 3；③ 放行通过则查该单实发 `wm_to_down_goods` 明细，逐行以 **`DEDUCT:<omNoticeId>:<downGoodsId>`** 写 Outbox `s3.ledger.post(biz_type='DEDUCT')` 并置 `ledger_sync_status='LEDGER_PENDING'`。
- **路 B 补录闭环（`wms-j8` `ReceiptServiceImpl`，闭环 P1-3）**：
  - 写 `wm_notice_conf` 同事务：先查 `wm_om_fulfill_ext`——**不存在则为 S3 上线前历史旧单，直接跳过**；存在则查该 `wm_notice_id` 全部 `wm_to_down_goods` 明细，逐行按同一幂等键 `DEDUCT:<omNoticeId>:<downGoodsId>` 发 `s3.ledger.post`（若路 A 已扣则 j6 幂等重放秒返）。
- **5 阶段取消/拦截入口（`POST /outbound/s3/orders/{omNoticeId}/cancel-intercept`）**：覆盖未分配、`bin_sta='I'`、`RELEASED`、`PICKING`（Outbox `STAGING_REVERT` → j6 同事务 `wm_to_up_goods(S3ST...) + revertInTransitToStaging`）、已复核未发车（Outbox `INTERCEPT_RETURN` → j6 同事务 `wm_to_up_goods(S3IR...) + PUTAWAY`）与已发车（转 S2 退货）。

---

## 6. 并发、锁序与网关 / RocketMQ / 调度基础设施规范

### 6.1 网关路由与三槽服务令牌白名单（闭环 P0-4）

必须同步修改 `wms-gateway/src/main/resources/application.yaml` 与 `nacos-config/system.yaml`（变更后执行 `./init.sh --agent` 校验）：

| 配置节 | 新增精确条目 | 安全说明 |
| :--- | :--- | :--- |
| **`inner-paths`** | `"/agent/drawer/feed"`、`"/agent/s3/**"` | 网关仅验用户 JWT，RBAC 与货主范围由 Agent 侧校验 |
| **`service-token-paths`**（`agent_service` 只读/内部槽） | `"/agent/s3/events"`、`"/outbound/s3/readonly/**"`、`"/outbound/s3/executions/**"`、`"/outbound/s3/ledger-ack"`、`"/stock/s1/ledger/allocate-batch"`、`"/stock/s1/ledger/release-batch"` | 精确白名单，**严禁配置 `/outbound/s3/**` 通配符**防暴露写端点 |
| **`auto-exec-token-paths`**（`agent_auto_exec` 执行槽） | `"/outbound/s3/execute/s3_a"`、`"/outbound/s3/execute/s3_b"`、`"/outbound/s3/execute/s3_c"` | 仅允许携带有效 `S0 v2 ExecGrant` 的执行请求通过 |

### 6.2 RocketMQ 3 Topic 契约与环境抽离

- 硬编码 `192.168.89.128:9876` 统一改为 `${ROCKETMQ_NAMESRV:127.0.0.1:9876}`；**`wms-j6-stockln` 与 `wms-j8-exportmana` 均补齐 `spring-cloud-starter-stream-rocketmq`**；单测统一走 Mock Binder。

| Topic | Producer → Consumer | 分区/顺序策略 | 幂等键 | 失败与死信策略 |
| :--- | :--- | :--- | :--- | :--- |
| **`s3.outbound.alloc`** | `wms-j7` → `wms-j7` | `shardingKey=warehouse_code`，`orderly: true` | `ALLOC:<qmId>` | 业务错当场转态防毒丸；瞬态重试 3 次入 `DLQ_s3_outbound_alloc` |
| **`s3.ledger.post`** | `wms-j7` / `wms-j8` → `wms-j6` | **`shardingKey=om_notice_id`（同单有序）** | `Outbox.event_id` + 账本 `biz_idem_key` | 退避重试 3 次入 `DLQ_s3_ledger_post` + P0 告警 + 补偿台 |
| **`outbound.gray-area`** | `wms-j7` → `S3GrayRelayConsumer` → `wms-agent` | `shardingKey=decision_unit_id` | `Outbox.event_id` | 识别 `4xx` / `HTTP 200 code=9995` 直接落 `DEAD`；5xx/超时重试 3 次 + j7 扫表补发 |

### 6.3 PG 闹钟调度器与 `T-1m` 重签 `jti` 三步补偿（闭环 P1-5）

- `wms-agent` 需解除 `app/main.py:80` `ensure_single_scan_warehouse` 对 S3 多仓的启动拦截（保留仅约束旧 `app/scan`）；
- `alarm_runner.py` 每 **`10s`** 以 `FOR UPDATE SKIP LOCKED` 抢占到期闹钟与梯度升级（`T-15m` 催主签 → `T-8m` 升主管 → `T-4m` 升仓经理 → `T-1m` 双校验事前授权预案触发 `PRE_AUTH_EXEC` 执行 `Baseline`）；
- **`T-1m` HTTP 超时三步补偿（修正 `jti` 消费悖论）**：
  1. 调 `GET /outbound/s3/executions/{idempotencyKey}` 确认是否已落库；
  2. 确认未落库后，**保持同一业务 `idempotency_key` 不变，重新签发带新 `jti` 的 `S0 v2 ExecGrant` 重试 1 次**（避免原 `jti` 已被 `S1ExecGrantReplayGuard` 消费导致必返 `403`）；
  3. 仍失败立即置 `FAILED / EXPIRED`，P0 标红升级仓经理接管。

---

## 7. Java ↔ Python 跨语言契约（对齐 S2 S0 `v2` 底座）

### 7.1 灰区可靠投递与 `code=9995` 防循环（闭环 P1-5）

1. j7 事务内写业务挂起态 + `wm_s3_outbox_event(topic='outbound.gray-area', event_id)`；
2. `S3GrayRelayConsumer` 使用 `S1ServiceTokenClient` 携带 `agent_service` 令牌 POST `/agent/s3/events`；
3. Python 按 `event_id` 幂等落库秒返 **`HTTP 202 Accepted`** 后后台推理；若中继收到 **`HTTP 4xx` 或 `HTTP 200` 且业务 `code == 9995`（`RequestValidationError`）**，立即将 Outbox 标记为 **`DEAD`** 并告警，杜绝格式错消息无限重推；
4. 仅 `status='NEW'` 或可重试 5xx 失败由 j7 每 60s 自扫补发，`wms-agent` 保持纯被动接收。

### 7.2 只读取证 API（源头脱敏 + j7 单端 `preconditionHash`）

全部端点挂在 `/outbound/s3/readonly/**`（`S1ServiceTokenGuard` 鉴权，禁自由 SQL）：
- `GET /outbound/s3/readonly/alloc-context/{omNoticeId}`：j7 确定性生成合法 Option、金额、**`Baseline`** 与单端 **`preconditionHash`**；跨店挪用实行**源头脱敏主防线**（绝不返回他店订单号/明细/私密成本，只发汇总 + 不透明 `preemptPlanToken`）；Python 展示层做二次裁剪兜底；
- `GET /outbound/s3/readonly/wave-context/{bucketKey}` / `GET /outbound/s3/readonly/shortpick-context/{exceptionNo}`；
- `POST /outbound/s3/readonly/recompute-option`（白名单“修改采纳”重跑硬约束并返回新 `revision` + 新 `preconditionHash`）；
- `GET /outbound/s3/executions/{idempotencyKey}`（查 `agent_idempotency_record(scenario_code='S3')` 状态）。
- **证据包约束**：整包 JSONB 存 PG 且强控 **`< 64KB`**；`BOUNDED_STALE` 默认陈旧上限 `S1 产能 5min / S2 ETA 5min / 罚则单价 24h`（入 `PolicyProvider` 可配）。

### 7.3 执行回写：直接复用 S2 的 S0 `v2` 契约（闭环 P0-3）

- 写幂等直接复用 MySQL `agent_idempotency_record(scenario_code='S3', idempotency_key)`；
- 防重放直接复用 MySQL `agent_exec_grant_used(grant_version='v2', scenario_code='S3')` 与 `S0ExecGrantV2Verifier`（校验 `jti`、`execution_id`、`action_code`、`warehouse`、`cus_codes`、`entity_ids`、`target_scope_hash`、`proposal_id`、`revision`、`option_id`、`decision_unit_ids_json`、`precondition_hash`、`request_hash`、`approver_id`，并在扩展属性中带 `approval_mode` 与 `pre_auth_version`）；
- j7 执行端点 `/outbound/s3/execute/{s3_a|s3_b|s3_c}` 按单据级返回 `EXECUTED / PARTIALLY_EXECUTED / STALE`，Python 同步落 `agent_s3_execution_units`。

---

## 8. 与旧接口共存、灰度开关与回滚手册（闭环 P0-5 / P2-1）

### 8.1 Nacos `@RefreshScope` 动态配置与账本开关强联动

```yaml
s3:
  fulfill:
    enabled: false          # 总开关（Nacos @RefreshScope 热切）
    alloc:
      enabled: false
      batch-size: 200
      tx-group-orders: 15
    wave:
      enabled: false
      redis-lock-ttl-ms: 30000
    shortpick:
      enabled: false
    agent:
      enabled: false
```

- **强依赖阻断校验（P2-1）**：配置刷新监听器与入口切面校验——当 `s3.fulfill.*` 任一开关为 `true` 而 `s1.ledger.enabled=false` 时，立即记录 `ERROR` 告警并 **fail-closed 拒绝写流转**，防止热切漏开 M2 账本导致大面积 `S1LedgerDisabledException`；
- **`O-7` 修复无条件生效**，不受上述开关控制。

### 8.2 旧接口共存与全部旁路写口拦截矩阵（闭环 P0-5）

| 旧接口 / 旁路入口 | 开关关闭（`false`） | 开关开启（`true`） |
| :--- | :--- | :--- |
| `WmOmQmIServiceImpl.genWave` | 原逻辑 | **内部路由转发**至模块 2（建 `wm_wave_h` + 放波门禁） |
| `WmOmQmIServiceImpl.delMission` | 原逻辑 | **内部路由转发**至模块 1 `cancelAllocation`（`releaseToPools`） |
| **`WmOmNoticeHServiceImpl.removeNoticeH`**（补拦） | 原逻辑 + `WARN` 审计日志 | **禁止级联硬删**，路由至 §5.3 取消/拦截闭环（防泄漏 `allocated_outbound_qty`） |
| `WmToDownGoodsServiceImpl.removeDownGoods` & **`downGoods`**（补拦） | 原逻辑 + `WARN` 审计日志 | 抛 **`HTTP 409`**（`S3_HARD_DELETE_FORBIDDEN`），引导走短拣单 |
| `LoadCheckServiceImpl.oneClickReview` & **`updateBatchCheck`**（双挂载） | `S3LoadCheckHook` 空过 | 锁内齐套门禁 + 效期不符自动转短拣 + 路 A `DEDUCT` Outbox |
| **C++ `DownGoodsDAO.cpp:49`** 旁路改 `goods_quaok` | 维持存量 | 与 S2 `F-046` 协同收敛封堵或纳入对账（本机具备 `MSVC 14.44 + CMake + Ninja`，未连库前记 `static_pass` 且注 `runtime_unverified`） |

### 8.3 紧急关开关处置（冻结只读 + 人工收口）

热切开关为 `false` 瞬间，对已有 `DRAFT` 波次和 `PENDING_APPROVAL / AWAITING_COUNTERSIGN` Proposal 统一置 **`FROZEN_READONLY`**（禁用常规执行与 `T-1m` 预案，不自动回滚、不自动完结），交人工收口台逐单处置。

---

## 9. 前端形态 B 抽屉与 RBAC 增量契约（闭环 P1-4 / P1-6）

### 9.1 统一抽屉壳与 `/agent/drawer/feed` 契约

- 复用并升级 S2 `F-048` 规划的统一抽屉壳 `wms-frontend/src/components/agent-drawer-shell/`，统一调用 `GET /agent/drawer/feed`（向后兼容 `GET /agent/s1/drawer/feed`）；
- **`serverNow` 保持在响应顶层**（与既有 `s1-drawer.ts` 兼容），卡片数组按 `deadlineAt ASC` 跨 `domain: "S1" | "S2" | "S3"` 混排，顶部提供轻筛选；
- 出库三项增强：① 小额 B2C 同类卡片批量勾选审批（`POST /agent/s3/proposals/batch-approve`）；② 会签进度条 **`AWAITING_COUNTERSIGN`** + 最后一方落签前先签方撤回（`POST /agent/s3/proposals/{id}/withdraw-sign`）；③ `navTarget` 联动高亮中间新增的原生**波次调度台**与**短拣异常台**（`wms-frontend/src/views/outbound/`）；
- 刷新机制：基于顶层 `serverNow` 本地秒级倒计时 + 15~30s 轮询（展开/审批后立即刷新），一期不上 SSE/WebSocket；
- 一期修改采纳严格限定白名单参数（`HOLD_WAIT_CONSOLIDATE.waitMinutes`、`KICK.pickedGoodsDisposition`），修改后调 `/outbound/s3/readonly/recompute-option` 重算 `revision` 与 `preconditionHash`。

### 9.2 RBAC 角色码映射（不改 `wms-oauth2` 发证结构，闭环 P1-4）

保留现网 JWT `authorities` 仅带 `t_s_role.rolecode`（`gly / ckjl / s1_sup / s1_ldr / s1_ops / s1_cs / cg`）的现状，不改 `wms-oauth2`；在服务端维护 **`rolecode ↔ s3:* 细粒度权限点` 映射表**，并复用 PG **`agent_user_customer_scope`** 校验货主/店铺零泄露数据范围：

| 权限点 | 默认映射现网 `rolecode`（可配置调整） | 授权动作 |
| :--- | :--- | :--- |
| `s3:approve:ops` | `s1_ops`、`gly` | `S3-A` 主签与跨店会签、`S3-B` 跨截单档会签、`S3-C` 大额拆单/踢单双签 |
| `s3:approve:dispatch` | `s1_sup`、`gly` | `S3-B` 主签、`S3-A` 挪单会签、`S3-C` 催上架/加急补拣/踢单主签、小额批量审批 |
| `s3:veto:qa` | 质量主管角色（后台配置绑定） | `S3-A / S3-C` 一票否决（`VETOED`） |
| `s3:takeover:manager` | `ckjl`、`gly` | 仓经理 P0 超时接管、跨店超时 8m 代裁、`FROZEN_READONLY` 人工收口 |
| `s3:preauth:manage` | `ckjl`、`gly` | 签署与撤销白名单 `Pre-Authorized Policy` |

---

## 10. 分层测试策略、压测口径与合规 WBS 验收（闭环 P1-6）

### 10.1 三层测试与 16 并发压测红线

- **L1 纯单测（无容器）**：跨语言共享 **`zero-one-10wms/harness/fixtures/s3_decision_truth_table.json`**（Java JUnit 5 + Python pytest 同读断言单命中）；`LegacyFieldNormalizer`；`S1LedgerPosting` 前缀断言与单次行锁防半重放单测；`S3ArchitectureGuardTest`（ArchUnit）；`tests/test_s1_migrations.py`（覆盖至 `V028`）；Stream Mock Binder 毒丸与重投单测。
- **L2 真实 MySQL 并发 IT（统一 `AbstractS3MySqlIT` 基类，默认独立临时 schema、CI 可选切 Testcontainers）**：迁移与回滚冒烟；**16 并发线程压测**（`IN_TRANSIT` 三方并发、放波防超 WIP、撤波防半波孤儿与 AB-BA 死锁、微批 `≥ 300 行/秒/仓` 且如实记本机硬件规格），红线为 **0 业务失败 + 0 账本漂移（D3 零容忍）+ 死锁/乐观锁重试率 `≤ 1%` 全部成功**。
- **L3 合成数据端到端**：**`zero-one-10wms/harness/scripts/s3_synthetic_seed.py`**（`--seed 20261201 --cleanup`，1 仓/3 温层/2 货主/200 库位含 `EXC-STAGE-01`/300 SKU/1,000 单；当日测试数据落当日时间或写 `wm_his_stock_data` 对齐视图，严禁碰 `zowms.sql`）。

### 10.2 `feature_list.json` 合规分片登记（顺排 **`F-050 ~ F-055`**，闭环 P1-6）

> **合规格律**：ID 紧接 S2 的 `F-042 ~ F-049` 顺排为 **`F-050 ~ F-055`**（连续整数 `priority`）；`verification_level` 严格采用合法枚举 **`unit_pass` / `e2e_pass`**；所有基于合成数据的验收证据文件（`zero-one-10wms/harness/evidence/F-05X.md`）首行必须显式标注 **`[DATA_ORIGIN=SYNTHETIC, NON_LIVE_VALUE_EVIDENCE]`**，绝不宣称真实业务价值。

| Feature ID | 对应 Slice | 交付核心范围（含前端增量显式落位） | 目标 `verification_level` |
| :--- | :---: | :--- | :---: |
| **`F-050`** | **Slice 0** | MySQL 6 新表（`utf8_general_ci` 关联键对齐）+ `wm_om_qm_i` 幂等 3 列 + `md_bin` `EXC-STAGE-01` + PG `V028`；`S1LotKey / S1ServiceTokenGuard / S1ServiceTokenClient` 落 `wms-common`；j6/j8 补 RocketMQ、j7 补 Redis、网关与 Nacos 三槽白名单；j6 单次行锁 5 原语（含 `transferOutAndIn`）+ 前缀断言 + `RECON_1/2` 与历史迁移修订；`O-7` 两步走修复（含 `CASE WHEN ... ELSE`）；`LegacyFieldNormalizer` + ArchUnit 守卫 | `unit_pass` + MySQL 迁移 IT |
| **`F-051`** | **Slice 1** | 模块 1 分配引擎（`s3.outbound.alloc` 顺序消费、10~20 单短事务、毒丸隔离、同步短 RPC 预占与补偿、外部行退避收编 `wm_om_qm_intake_state`、拦截 `removeNoticeH`） | `e2e_pass`（合成数据 + 300 行/秒基准） |
| **`F-052`** | **Slice 2** | 模块 2 波次管理（`wm_wave_h` 5 态机、Redis 锁 + 放波门禁点锁 + 放波补写 `CREATED` 事件、方案 B `PICKING` 推进、安全侧三级开拣判据与全波点锁撤波、旧 `genWave/delMission` 转发）+ **前端波次调度台原生页** | `e2e_pass`（合成数据 + 16 线程并发 IT） |
| **`F-053`** | **Slice 3** | 模块 3 下架与齐套闭环（`S3DownPickConfirmService` 唯一建 `wm_to_down_goods` + `DOWN_PICK_TRANSFER`、废除 `removeDownGoods/downGoods` 409、双入口 `S3LoadCheckHook`、取消拦截矩阵、j8 路 B 反查下架明细补录、Outbox → `s3.ledger.post` → j6 同事务 `wm_to_up_goods(S3ST/S3IR) + M2 账本`、双向对账台）+ **前端短拣异常台原生页** | `e2e_pass`（合成数据 + `IN_TRANSIT` 三方并发 IT + D3 零漂移） |
| **`F-054`** | **Slice 4** | 双端共享真值表 `s3_decision_truth_table.json` 全格验证 + `s3_synthetic_seed.py` 1,000 单全量回放 + 纯确定性业务基线建档 | `e2e_pass`（证据首行标 `[DATA_ORIGIN=SYNTHETIC]`） |
| **`F-055`** | **Slice 5** | `wms-agent/app/s3/` 灰区接入（解耦单仓启动门禁、中继 `202` 收件与 `code=9995` 落 `DEAD`、源头脱敏只读 API、复用 S0 `v2` `ExecGrant` 与幂等表、10s `SKIP LOCKED` 闹钟与 `T-1m` 重签 `jti` 三步补偿、角色↔`s3:*` 映射）+ **前端统一抽屉壳改造（对齐 S2 `F-048`）与小额批量审批/会签撤回/白名单修改采纳**（前置：业务方书面确认小额 B2C 授权转移） | `e2e_pass`（影子期 → 人工确认期就绪；真实业务价值挂起至 `S3-TBD-5`） |
