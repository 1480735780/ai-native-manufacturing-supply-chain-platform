# S2 V025 提案 / 修订 / 会签 —— 列级设计草案（待评审）

> **状态：草案，未评审。** 本文件只给列级设计与待签清单；**没有写任何迁移件、没有建表、没有写代码、没有改 Java/C++**。
> 槽位：`V025 agent_s2_proposals / revisions / signatures`（v2.2 §2.0）。
> 上游冻结源：`wms-agent/docs/业务分析/S2_入库预约与智能上架Agent_PRD_v1.1.md` §10（2026-12-01 正式冻结）、§8.5、§13.3。
> 已落地关联：F-130（V024 证据 Manifest）、F-128（MySQL `s2_conflict_outbox` + `DecisionStatus` 八态）、F-115（`wm_up_task`）、F-127（`wm_s2_acceptance_record`）、F-129（`wm_s2_relocation_draft`）。
> 登记：F-131（`in_progress`）。**评审通过前不得据此写迁移件。**

## 1. 为什么需要这份草案

v2.2 §2.0 只声明了 V025 的三张表名，没有列级 DDL；而 MySQL 侧**已经**在五处引用提案键（见 §2 对齐表）。也就是说 V025 不是「以后再说的编排表」，而是**已经在被业务侧引用、但 PG 侧还没有定义**的缺口。同时 PRD §10 已经把内容、生命周期、审批模型、审批与执行契约、证据包契约都冻结了，所以本草案的活儿是：**把冻结的 PRD 条款翻译成列级 DDL 与约束，并把 PRD 与 v2.2 都没写清的地方列成待会签问题**，而不是自行发明语义。

## 2. 与既有列 / 契约的对齐表（硬约束）

| 引用方（已落地） | 列 | 类型 | 本草案必须提供 |
| :--- | :--- | :--- | :--- |
| `agent_exec_grant_used`（v2.2 §2.2） | `proposal_id` | `VARCHAR(64)` | `agent_s2_proposals.proposal_id`，**生成端必须 ≤64 字符** |
| 同上 | `revision` | `INT` | `agent_s2_proposal_revisions.revision` |
| 同上 | `option_id` | `VARCHAR(64)` | `revisions.options[].option_id`（≤64） |
| 同上 | `decision_unit_ids_json` | `TEXT`（Canonical 排序数组） | `proposals.decision_unit_ids`（JSONB，写入前必须 canonical 排序） |
| 同上 | `approver_id` | `VARCHAR(64)` | `signatures.actor_id`（仅 owner 的 APPROVE 记录落此语义） |
| 同上 | `precondition_hash` | `CHAR(64)` | **口径待签（Q1）**：base / target / 两者组合，v2.2 只有一个列 |
| `wm_up_task`（§2.4） | `proposal_id` | `VARCHAR(64) NULL` | 提案键 |
| `wm_s2_acceptance_record`（§2.5） | `proposal_id` / `applied_approval_seq` | `VARCHAR(64)` / `BIGINT` | 提案键 + **审批序号（语义未定义，Q2）** |
| `wm_s2_relocation_draft`（§2.6） | `proposal_id` | `VARCHAR(64) NOT NULL` | 移库草稿**必须**挂提案 |
| `s2_conflict_outbox`（§2.6） | `idempotency_key` | `{sceneType}:{decisionUnitId}:{entityVersion}:{ruleHash}` | 与提案 `dedup_key` 是**两条轴**，不得混用（§6） |

> 跨库长度不变量：PG 侧用 `TEXT` 不会有长度约束，因此对所有要写回 MySQL 的键（`proposal_id` / `option_id` / `actor_id` 等）**必须加 `char_length(... ) <= 64` 的 CHECK**，否则会在 Java 侧写入时截断或报错。

## 3. 三张表的列级 DDL 草案

```sql
-- 表 1 · 提案（编排对象，一提案一行；业务真相不在此表）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposals (
    proposal_id        TEXT        PRIMARY KEY,
    warehouse          TEXT        NOT NULL,
    scenario           TEXT        NOT NULL,   -- 一期只有 B / C；A0 是确定性直通，不产生提案
    action_code        TEXT        NOT NULL,   -- SPECIAL_ACCEPT | REJECT_RETURN | SUBOPTIMAL_ZONE_PUTAWAY
                                              -- | SPLIT_PUTAWAY | MIXED_ZONE_PUTAWAY | RELOCATE_THEN_PUTAWAY
    state              TEXT        NOT NULL,   -- PRD §10.3 生命周期（归属见 §4）
    current_revision   INTEGER     NOT NULL DEFAULT 1,
    selected_option_id TEXT,
    selected_revision  INTEGER,
    owner_role         TEXT        NOT NULL,   -- 单一决策 owner 角色（PRD §10.4）
    owner_actor_id     TEXT,
    required_signoffs  JSONB       NOT NULL DEFAULT '[]'::jsonb,  -- 强制会签角色清单
    veto_roles         JSONB       NOT NULL DEFAULT '[]'::jsonb,  -- 否决权角色清单（质量）
    decision_unit_ids  JSONB       NOT NULL,   -- Canonical 排序数组，对齐 decision_unit_ids_json
    dedup_key          TEXT        NOT NULL,   -- 防风暴合并键（PRD §8.5，口径待签 Q6）
    snapshot_token     TEXT        NOT NULL,   -- 证据包 ID（PRD §10.6）
    manifest_id        TEXT,                   -- 可空：指向 V024 agent_s2_snapshot_manifests（关系待签 Q4）
    config_hash        CHAR(64)    NOT NULL,   -- 策略版本哈希
    approval_seq_next  BIGINT      NOT NULL DEFAULT 1,  -- 每提案单调审批序号分配器（Q2）
    expires_at         TIMESTAMPTZ,            -- TTL；到期转 EXPIRED（调度器未建，Q9）
    version            INTEGER     NOT NULL DEFAULT 1,  -- 乐观锁：状态变更一律 WHERE version = ?
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_s2_proposal_dedup UNIQUE (warehouse, scenario, action_code, dedup_key),
    CONSTRAINT chk_s2_proposal_scenario CHECK (scenario IN ('B', 'C')),
    CONSTRAINT chk_s2_proposal_state CHECK (state IN (
        'PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'VETOED', 'EXPIRED',
        'EXECUTING', 'EXECUTED', 'PARTIALLY_EXECUTED', 'FAILED', 'STALE')),
    CONSTRAINT chk_s2_proposal_units_array CHECK (jsonb_typeof(decision_unit_ids) = 'array'),
    CONSTRAINT chk_s2_proposal_signoffs_array CHECK (
        jsonb_typeof(required_signoffs) = 'array' AND jsonb_typeof(veto_roles) = 'array'),
    CONSTRAINT chk_s2_proposal_config_hash CHECK (config_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_s2_proposal_key_len CHECK (
        char_length(proposal_id) <= 64
        AND (selected_option_id IS NULL OR char_length(selected_option_id) <= 64)),
    -- 选定 Option 只可能出现在审批通过之后（**待评审**：是否允许 VETOED/REJECTED 保留曾选中的 option）
    CONSTRAINT chk_s2_proposal_selected CHECK (
        (selected_option_id IS NULL) = (state IN ('PENDING_APPROVAL', 'REJECTED', 'VETOED', 'EXPIRED')))
);

CREATE INDEX IF NOT EXISTS idx_s2_proposal_state
    ON wms_agent.agent_s2_proposals (warehouse, scenario, state, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_s2_proposal_expires
    ON wms_agent.agent_s2_proposals (expires_at) WHERE state = 'PENDING_APPROVAL';

-- 表 2 · 修订（追加写，一修订一行；修改采纳 = 新修订 + 重算 preconditionHash）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_revisions (
    proposal_id            TEXT        NOT NULL
        REFERENCES wms_agent.agent_s2_proposals (proposal_id) ON DELETE CASCADE,
    revision               INTEGER     NOT NULL,
    options                JSONB       NOT NULL,   -- 1~3 个 Option：option_id / target_preconditions
                                                  -- / target_precondition_hash / impact / risk / rollback / confidence
    option_count           INTEGER     NOT NULL,
    fallback_plan          JSONB       NOT NULL,   -- 规则兜底方案（PRD §10.2）
    base_preconditions     JSONB       NOT NULL,
    base_precondition_hash CHAR(64)    NOT NULL,
    evidence_items         JSONB       NOT NULL DEFAULT '[]'::jsonb,  -- PRD §10.6 证据项（不新增第 4 张表，见 §7）
    rule_hits              JSONB       NOT NULL DEFAULT '[]'::jsonb,
    rationale              TEXT,                   -- 模型解释，与证据分离（PRD §10.2）
    candidate_set_hash     CHAR(64)    NOT NULL,   -- 证明 Option 来自确定性候选集（硬边界 2）
    config_hash            CHAR(64)    NOT NULL,
    created_by             TEXT        NOT NULL,   -- deterministic | agent:<model> | human:<id>（修改采纳）
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (proposal_id, revision),
    CONSTRAINT chk_s2_rev_option_count CHECK (option_count BETWEEN 1 AND 3),
    CONSTRAINT chk_s2_rev_options_array CHECK (jsonb_typeof(options) = 'array'),
    CONSTRAINT chk_s2_rev_arrays CHECK (
        jsonb_typeof(evidence_items) = 'array' AND jsonb_typeof(rule_hits) = 'array'),
    CONSTRAINT chk_s2_rev_hashes CHECK (
        base_precondition_hash ~ '^[0-9a-f]{64}$'
        AND candidate_set_hash ~ '^[0-9a-f]{64}$'
        AND config_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX IF NOT EXISTS idx_s2_rev_proposal
    ON wms_agent.agent_s2_proposal_revisions (proposal_id, revision DESC);
-- 追加写：应用层禁止 UPDATE / DELETE 既有修订；是否加 DB 级触发器**待评审**。

-- 表 3 · 签章（审批 / 会签 / 否决 / 仲裁；追加写）
CREATE TABLE IF NOT EXISTS wms_agent.agent_s2_proposal_signatures (
    signature_id      TEXT        PRIMARY KEY,
    proposal_id       TEXT        NOT NULL,
    revision          INTEGER     NOT NULL,
    option_id         TEXT,                    -- APPROVE_* 必填；REJECT / VETO / SIGN_OFF / ARBITRATE 可空
    precondition_hash CHAR(64),                -- 审批绑定的三元组之一（口径待签 Q1）
    kind              TEXT        NOT NULL,
    role              TEXT        NOT NULL,
    actor_id          TEXT        NOT NULL,
    reason_code       TEXT,                    -- REJECT / VETO 必填：结构化原因
    reason_detail     TEXT,
    approval_seq      BIGINT      NOT NULL,    -- 每提案单调；MySQL applied_approval_seq 记录执行采用的那一次
    superseded_at     TIMESTAMPTZ,             -- 被更新修订的审批取代时置值；保证只有一个「生效审批」
    grant_jti         TEXT,                    -- 可空：执行票据 jti 回填（对齐 agent_exec_grant_used.jti）
    signed_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_s2_sig_revision FOREIGN KEY (proposal_id, revision)
        REFERENCES wms_agent.agent_s2_proposal_revisions (proposal_id, revision) ON DELETE CASCADE,
    CONSTRAINT uq_s2_sig_seq UNIQUE (proposal_id, approval_seq),
    CONSTRAINT uq_s2_sig_idempotency UNIQUE (proposal_id, revision, kind, role, actor_id),
    CONSTRAINT chk_s2_sig_kind CHECK (kind IN (
        'APPROVE_AS_IS', 'APPROVE_MODIFIED', 'REJECT', 'VETO', 'SIGN_OFF', 'ARBITRATE')),
    CONSTRAINT chk_s2_sig_option CHECK (
        (kind IN ('APPROVE_AS_IS', 'APPROVE_MODIFIED')) = (option_id IS NOT NULL)),
    CONSTRAINT chk_s2_sig_reason CHECK (
        (kind IN ('REJECT', 'VETO')) = (reason_code IS NOT NULL)),
    CONSTRAINT chk_s2_sig_hash CHECK (
        precondition_hash IS NULL OR precondition_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_s2_sig_key_len CHECK (
        char_length(proposal_id) <= 64 AND char_length(actor_id) <= 64
        AND (option_id IS NULL OR char_length(option_id) <= 64))
);

CREATE INDEX IF NOT EXISTS idx_s2_sig_proposal
    ON wms_agent.agent_s2_proposal_signatures (proposal_id, signed_at DESC);

-- 同一提案任一时刻只允许一个「生效审批」；历史审批保留但被 superseded（**待评审**）
CREATE UNIQUE INDEX IF NOT EXISTS uq_s2_sig_effective_approval
    ON wms_agent.agent_s2_proposal_signatures (proposal_id)
    WHERE kind IN ('APPROVE_AS_IS', 'APPROVE_MODIFIED') AND superseded_at IS NULL;
```

## 4. 状态机与写入归属（跨槽位，需评审）

PRD §10.3 的十个状态全部落在 `proposals.state`，但**写它们的不是同一片**：

| 状态 | 谁写 | 触发 | 备注 |
| :--- | :--- | :--- | :--- |
| `PENDING_APPROVAL` | V025 | 候选生成 + 证据包校验通过 | 提案落库即此态 |
| `APPROVED` | V025 | owner 选定 `optionId` | 生效审批唯一（部分唯一索引） |
| `REJECTED` / `VETOED` | V025 | 驳回（结构化原因）/ 质量否决 | 终态；业务出口见 PRD §10.3 |
| `EXPIRED` | **无（调度器未建）** | TTL 到期 | 与 F-128 的 `TIMEOUT_CONSERVATIVE` 同类缺口，Q9 |
| `EXECUTING` / `EXECUTED` / `PARTIALLY_EXECUTED` / `FAILED` / `STALE` | V026（执行侧） | CAS 重验 / 执行结果 | V026 尚未开工 |

> **待签（Q3）**：`proposals.state` 会被 V025 与 V026 两侧写。建议两侧都走 `UPDATE ... WHERE proposal_id = ? AND version = ?` 乐观锁，并把「合法跃迁表」放在**一处**（建议 `app/s2/proposals.py` 纯函数），V026 只调用不复制。若评审不接受跨槽位写同一列，则改为 V026 只写自己的 `executions / units`、由 V025 侧统一推进 `proposals.state`。

## 5. 审批 / 会签 / 否决语义（PRD §10.4 + §10.5）

- **单一决策 owner**：一个 Proposal 只有一个 owner 角色；`APPROVE_AS_IS` / `APPROVE_MODIFIED` 只能由 owner 角色落章。**选哪个 Option 不改变审批人**（PRD §10.4）。
- **强制会签**：`required_signoffs` 列出必须会签的角色（场景 C 跨区时调度主管；`RELOCATE_THEN_PUTAWAY` 涉及临期观察池时质量）。会签未齐不得进 `APPROVED`。
- **否决权**：`veto_roles`（质量对食品安全）可在待批期间随时 `VETO`；否决是终态且幂等（`uq_s2_sig_idempotency` 保证同一人重复提交不产生第二行）。
- **升级仲裁**：仓经理 `ARBITRATE`；金额 / 风险超阈值时按「金额 × 不可逆性」自动升级审批层级——**阈值归属待签（Q8）**。
- **审批绑定三元组**（PRD §10.5）：`proposal_id + option_id + precondition_hash`。因此签名行必须带 `revision`（复合外键指向真实存在的修订），**对旧修订的审批在新修订产生后自动失效**（置 `superseded_at`）。
- **修改采纳**：只能由人工在界面调参；改完必须完整重跑确定性硬约束与容量校验并**重算 `preconditionHash`**，落成新修订后再签章——即 `APPROVE_MODIFIED` 一定绑定新修订。
- **审批序号**：`approval_seq` 每提案单调（`approval_seq_next` 分配器 + `uq_s2_sig_seq`）。执行侧把生效审批的序号写进 MySQL `wm_s2_acceptance_record.applied_approval_seq`，作为「这次执行用的是哪一次审批」的唯一凭据，也用于防止同一审批被两个执行单元重复消费。

## 6. 幂等、防风暴与并发

- **提案生成幂等**：`uq_s2_proposal_dedup (warehouse, scenario, action_code, dedup_key)`。PRD §8.5 只说「同 SKU 同波次 5 分钟内的冲突只合并提案生成、不合并执行」，**时间桶与 subject 哈希口径待签（Q6）**。
- **执行幂等键** `proposalId + optionId + decisionUnitId` 属 V026；V025 只需保证 `option_id` 在修订内稳定。
- **冲突信号键**（MySQL `s2_conflict_outbox` 的 `{sceneType}:{decisionUnitId}:{entityVersion}:{ruleHash}`）与提案 `dedup_key` 是两条轴：前者是「冲突事件」，后者是「提案合并」，**不得互相替代**。
- **并发**：状态变更一律版本守卫；签章靠 `uq_s2_sig_seq` 与 `uq_s2_sig_idempotency` 兜底；「同一提案只有一个生效审批」由部分唯一索引兜底。

## 7. 证据包与 V024 Manifest 的关系

- `snapshot_token` 是**证据包 ID**（PRD §10.6：不是全局 MVCC 快照）。证据项（`sourceId` / `queryHash` / `resultHash` / `asOf` / 一致性级别 / 所属领域）本草案放在 `revisions.evidence_items`（JSONB），**不新增第 4 张表**。
- 与 F-130 的 V024 关系：V024 manifest 是**拍级**（这一拍用了哪些输入），snapshotToken 是**提案级**（这个提案的证据包）。建议 `proposals.manifest_id` 指向产生它的拍，证据项由 manifest 的 `source_refs` 派生或引用——**派生规则待签（Q4）**。
- `STRONG` / `BOUNDED_STALE` / `UNVERIFIED` 必须逐项落库；任一 `UNVERIFIED` 即禁止 live（只能影子记录或人工证据卡）——**粒度与门禁位置待签（Q5）**。
- 写回不依赖证据包一致性，统一以 `basePreconditions + targetPreconditions` 的 CAS 判定（PRD §10.6 末行）。

## 8. 与 MySQL 侧的权威边界（不可越界）

- 业务真相在领域服务（MySQL / Java）；PG 只存编排状态，**不得据此改写业务状态**。
- MySQL `wm_s2_acceptance_record.decision_status`（F-128 八态）与 PG `proposals.state`（PRD §10.3 十态）是**两套状态机**，需要一张显式映射表并签署；本草案不假设它们一一对应。
- `applied_approval_seq` 是「审批已落到业务侧」的唯一凭据。

## 9. 待会签清单（评审要逐条拍板）

| # | 问题 | 卡住什么 |
| :--- | :--- | :--- |
| Q1 | 审批绑定的 `precondition_hash` 是 base、target 还是两者组合哈希？ | `agent_exec_grant_used.precondition_hash` 与 `signatures.precondition_hash` 的列语义 |
| Q2 | `applied_approval_seq` 的作用域（每提案 / 每提案×修订 / 全局）与分配时机（签章时 / 执行落库时） | MySQL 写入语义、`uq_s2_sig_seq` 与 `approval_seq_next` |
| Q3 | `proposals.state` 由 V025 与 V026 两侧写是否接受？合法跃迁表放哪一处？ | 跨槽位写同一列的守卫方式 |
| Q4 | `snapshot_token` 与 V024 `manifest_id` 的关系、证据项派生规则 | 证据可回链率（PRD §13.3）怎么算 |
| Q5 | `UNVERIFIED` 的粒度（提案级 / 证据项级）与门禁位置 | 是否需要额外列或独立门禁表 |
| Q6 | `dedup_key` 口径（时间桶 + subject 哈希）与合并范围 | `uq_s2_proposal_dedup` 与 PRD §8.5 的落地 |
| Q7 | 审批角色是否已在 RBAC（店铺运营 / 质量 / 仓管班组长 / 调度主管 / 仓经理）、需新增哪些；与 S1 既有角色（`s1_sup` / `s1_ldr` / `s1_ops` / `s1_cs`）的关系 | PRD §10.4 明确要求「在设计文档中列清单」 |
| Q8 | 升级仲裁与「金额 × 不可逆性」自动升级的阈值配置归属（是否进 `s2_policy.yaml`，与 B1 同批签署） | 阈值未签则升级只能人工 |
| Q9 | `EXPIRED` 的调度器归属（谁在什么时点把 `PENDING_APPROVAL` 转 `EXPIRED`） | 与 F-128 `TIMEOUT_CONSERVATIVE` 同类缺口 |
| Q10 | 保留期与归档口径（是否沿用 ADR-020 的在线 / 归档分层） | 提案与签章会无限增长 |

## 10. 若评审通过，实施顺序（本轮不做）

1. `V025__s2_proposals.up.sql` / `.down.sql`（幂等；down 先备份再删，与 V013 / V024 同口径）。
2. `app/s2/proposals.py`（纯函数：canonical 排序、precondition 哈希、合法跃迁表、生效审批判定）+ `app/s2/proposal_store.py`（PG，参数化 SQL、版本守卫、失败关闭）。
3. 离线用例（跃迁、绑定三元组、修改采纳产生新修订、唯一生效审批、幂等）+ 真 PG 用例（并发签章、部分唯一索引、版本守卫、缺表失败关闭）。
4. 与 Java `agent_exec_grant_used` v2 的字段对齐**只读核对**（不改 Java）。
5. 端点与鉴权不在本片范围（记为后续）。

## 11. 本轮明确不做

- 不写迁移件、不建表、不改 dev `ragent`、不写 `app/s2/proposals*` 代码、不改 Java / C++、不接端点。
- 不动 B1~B7 的任何数值或口径；Q8 只提出归属问题，不填阈值。
- 不宣称 F-131 通过：F-131 仍为 `in_progress`，其验证步骤（迁移幂等、离线用例、真 PG 用例、会签口径一致）尚未执行。
