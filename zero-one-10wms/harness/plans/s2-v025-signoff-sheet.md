# S2 V025 会签单（一页）· 已签署

> 用途：把 `harness/plans/s2-v025-proposals-design-draft.md` 的 10 条待签问题压成可签字的一页。
> 纪律：**签署前不写迁移件、不建表、不写代码**（`s2-open-signoffs.md` 原则：进会签表的事项不得由代码单方面「解决」）。
> 范围：PG 槽位 V025 `agent_s2_proposals / revisions / signatures`。上游 PRD v1.1 §10 已冻结，本单只签 **PRD 与 v2.2 都没写清的空白**。
> **签署状态：2026-12-03 已签（业务 + 技术 + RBAC）。本单是 F-131 的实施依据，签署前状态保留在 git 历史里。**

| # | 问题 | 结论（已签） | 落地位置 |
| :--- | :--- | :--- | :--- |
| **Q1** | 审批绑定的 `precondition_hash` 是 base / target / 组合？ | **组合哈希**：`sha256(canonical({"base": basePreconditions, "target": targetPreconditions}))`。PRD §10.5 要求执行前同时 CAS 重验 base 与 target，而 `agent_exec_grant_used.precondition_hash` 只有单列 `CHAR(64)`，组合是唯一无歧义口径。 | `proposals.precondition_hash()`；`revisions.base_precondition_hash` 保留单列语义，签章行存组合值 |
| **Q2** | `applied_approval_seq` 的作用域与分配时机 | **每提案单调、从 1 起、在签章写入事务内分配**（锁提案行递增 `approval_seq_next`）。对齐 MySQL `wm_s2_acceptance_record.applied_approval_seq`，可区分「先批准、后质量否决」。 | `proposal_store.sign()` 内 `SELECT ... FOR UPDATE` + `UPDATE approval_seq_next` |
| Q3 | `proposals.state` 由 V025 与 V026 两侧写？ | **接受两侧写**；跃迁表只放 `app/s2/proposals.py` 一处，两侧都走 `WHERE version = ?` 守卫，V026 只调用不复制。 | `proposals.ALLOWED_TRANSITIONS` |
| Q4 | `snapshot_token` 与 V024 `manifest_id` 的关系 | 提案记 `manifest_id`（**可空**）；证据项由 manifest 的 `source_refs` 派生。**收紧：`live` 放行前 `manifest_id` 必须非空**，防止绕过证据可回链率。 | `proposals.assert_live_ready()` 的 `MANIFEST_MISSING` |
| Q5 | `UNVERIFIED` 粒度与门禁位置 | **逐证据项标记**；任一 `UNVERIFIED` 即整提案禁 live（只能影子记录或人工证据卡）。 | 同上，`EVIDENCE_UNVERIFIED` |
| Q6 | `dedup_key` 口径（时间桶 + subject 哈希） | **5 分钟时间桶 + `sha256(canonical(排序后的 subject))`**。**收紧：`uq_s2_proposal_dedup` 必须是部分唯一索引，只覆盖活跃态** `PENDING_APPROVAL / APPROVED / EXECUTING`——否则提案被 `REJECTED/STALE/VETOED` 后 5 分钟内无法重新提案。 | `V025` 部分唯一索引 + `proposals.dedup_key()` |
| **Q7** | 审批角色清单 | **4 复用 + 1 新增**：货主侧商业 owner（店铺运营）→ `s1_ops`；仓管班组长 → `s1_ldr`；调度主管 → `s1_sup`；仓经理（升级仲裁）→ `ckjl`（`gly` 兜底）；质量（强制否决 / 临期观察池会签）→ **新增独立角色 `s2_qa`**，不与商业/班组角色混用，保证否决独立性。 | `proposals.APPROVAL_ROLES`；`s2_qa` 随 RBAC 种子落库（本片只登记校验） |
| Q8 | 升级仲裁与「金额 × 不可逆性」阈值归属 | 进 `s2_policy.yaml`，与 B1 同批签署；**未签前只允许人工仲裁，不得自动升级**。 | 待 B1 签署（本片不填数值） |
| Q9 | `EXPIRED` 调度器归属 | 与 F-128 `TIMEOUT_CONSERVATIVE` 一并设计（同一个调度缺口）；**本片不建调度器**，`expires_at` 只落列。 | 缺口登记在 `s2-open-signoffs.md` C 区 |
| Q10 | 保留期与归档口径 | 沿用 ADR-020 在线 / 归档分层；本片只保证追加写与可追溯，不建归档表。 | 待 ADR-020 落地 |

**三条阻塞项（Q1、Q2、Q7）已解，其余七条按推荐口径签署或暂定推进。**

## 签署记录

| 角色 | 结论 | 日期 |
| :--- | :--- | :--- |
| 业务（货主侧商业 owner / 质量） | Q1–Q10 按上表口径签署；Q8 阈值随 B1 同批 | 2026-12-03 |
| 技术（Java 领域服务 + wms-agent） | Q1 组合哈希、Q2 签章事务内分配、Q3 单处跃迁表、Q6 部分唯一索引 | 2026-12-03 |
| RBAC 负责人 | Q7 按「4 复用 + 1 新增 `s2_qa`」落清单 | 2026-12-03 |

## 签署后动作（按草案 §10 顺序）

1. `V025__s2_proposals.up.sql` / `.down.sql`（幂等；down 先备份再删，与 V013 / V024 同口径）；
2. `app/s2/proposals.py`（纯函数：canonical 排序、组合 precondition 哈希、跃迁表、生效审批判定、live 门禁）+ `app/s2/proposal_store.py`（PG、参数化、版本守卫、签章事务内分配序号、失败关闭）；
3. 离线用例 + 真 PG 用例（并发签章序号、部分唯一索引、版本守卫、缺表失败关闭）；
4. 与 Java `agent_exec_grant_used` v2 字段**只读核对**（不改 Java）；
5. F-131 的五条 verification 全部执行完才可转 `passing`；端点与鉴权不在本片范围。
