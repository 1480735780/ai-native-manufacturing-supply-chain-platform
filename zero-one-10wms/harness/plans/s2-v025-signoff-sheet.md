# S2 V025 会签单（一页）

> 用途：把 `harness/plans/s2-v025-proposals-design-draft.md` 的 10 条待签问题压成可签字的一页。
> 纪律：**签署前不写迁移件、不建表、不写代码**（`s2-open-signoffs.md` 原则：进会签表的事项不得由代码单方面「解决」）。
> 范围：PG 槽位 V025 `agent_s2_proposals / revisions / signatures`。上游 PRD v1.1 §10 已冻结，本单只签 **PRD 与 v2.2 都没写清的空白**。
> 建议签署：业务（货主侧商业 owner / 质量 / 仓运）+ 技术（Java 领域服务 + wms-agent）双签；Q7 需 RBAC 负责人确认。

| # | 问题 | 备选口径（推荐，供签署） | 卡住什么 | 签署人 | 结论 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Q1** | 审批绑定的 `precondition_hash` 是 base / target / 组合？ | 组合：`sha256(canonical({base, target}))` | `agent_exec_grant_used.precondition_hash` 与 `signatures.precondition_hash` 列语义 | 技术 | |
| **Q2** | `applied_approval_seq` 的作用域与分配时机 | 每提案单调、**签章写入时**分配 | MySQL 写入语义、`uq_s2_sig_seq`、`approval_seq_next` | 技术 | |
| Q3 | `proposals.state` 由 V025 与 V026 两侧写？ | 接受两侧写；跃迁表只放 `app/s2/proposals.py` 一处，两侧都走 `version` 守卫 | 跨槽位写同一列 | 技术 | |
| Q4 | `snapshot_token` 与 V024 `manifest_id` 的关系 | 提案记 `manifest_id`（可空），证据项由 manifest 的 `source_refs` 派生 | 证据可回链率（PRD §13.3）口径 | 技术 | |
| Q5 | `UNVERIFIED` 粒度与门禁位置 | 逐证据项标记；任一 `UNVERIFIED` 即整提案禁 live | 是否需额外列或门禁 | 技术 + 业务 | |
| Q6 | `dedup_key` 口径（时间桶 + subject 哈希） | 5 分钟时间桶 + `sha256(subject 排序)` | `uq_s2_proposal_dedup` 落地、PRD §8.5 合并范围 | 技术 + 业务 | |
| **Q7** | 审批角色是否已在 RBAC、需新增哪些 | 先盘点：店铺运营 / 质量 / 仓管班组长 / 调度主管 / 仓经理；与 S1 的 `s1_sup` / `s1_ldr` / `s1_ops` / `s1_cs` 的关系 | PRD §10.4 明确要求列清单；**阻塞实施** | RBAC 负责人 | |
| Q8 | 升级仲裁与「金额 × 不可逆性」阈值归属 | 进 `s2_policy.yaml`，与 B1 同批签署 | 未签则升级只能人工 | 业务 + 研发 | |
| Q9 | `EXPIRED` 调度器归属 | 与 F-128 `TIMEOUT_CONSERVATIVE` 一并设计（同一个调度缺口） | 无调度器则 TTL 形同虚设 | 技术 | |
| Q10 | 保留期与归档口径 | 沿用 ADR-020 在线 / 归档分层 | 提案与签章会无限增长 | 技术 | |

**阻塞实施的三条：Q1、Q2、Q7。** 其余七条可先按推荐口径标注「暂定」推进；但 Q8 涉业务阈值、Q9 涉调度缺口，建议同批签。

签署：业务 ____________ 日期 ________ ／ 技术 ____________ 日期 ________

## 签署后动作（按草案 §10 顺序）

1. `V025__s2_proposals.up.sql` / `.down.sql`（幂等；down 先备份再删，与 V013 / V024 同口径）；
2. `app/s2/proposals.py`（纯函数：canonical 排序、precondition 哈希、跃迁表、生效审批判定）+ `app/s2/proposal_store.py`（PG、参数化、版本守卫、失败关闭）；
3. 离线用例 + 真 PG 用例（并发签章、部分唯一索引、版本守卫、缺表失败关闭）；
4. 与 Java `agent_exec_grant_used` v2 字段**只读核对**（不改 Java）；
5. F-131 的五条 verification 全部执行完才可转 `passing`；端点与鉴权不在本片范围。
