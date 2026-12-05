# S2 实施方案：封箱清单与未决登记（截至 2026-12-03 17:0x）

> 这份文件只登记**已经能跑的东西**、**需要外部决策的事项**、以及**尚未开工的部分**。
> 实现细节与验证记录在 `harness/evidence/F-1xx.md`，状态在 `feature_list.json`。
> 原则：能由实现自行判断的不进本表；进本表的一律**不得由代码单方面「解决」**。
> 本文档对应的设计基线是 `S2_入库预约与智能上架Agent_代码实施设计文档_v2.2.md`（2026-12-03 刷新编号）。
> **放开 live 的四道闸门与逐条验收命令见 `harness/plans/s2-m2-unblock-checklist.md`**（会签 → 数据源落地 → Java 写端点 → 灰度判据）。

## A. 已 code-complete：Java / MySQL `zo_wms` 侧（F-111 ~ F-129）

S2 侧片号：`F-111`、`F-113` ~ `F-122`、`F-124` ~ `F-129`
（`F-112` 是并行会话的影子观测补判据、`F-123` 未启用，二者不属于 S2 主线）。
12 张主表 **11 张已建成并有代码**，另有 2 张归档表；主表 5 唯一未建（见表下注）。

dev `zo_wms` 实际核对（2026-12-03 17:1x）：`present=11 missing=1`，列数与设计文档一致
（`wm_s2_acceptance_record` 47、`wm_up_task` 与 `wm_bin_reservation` 各 26、`wm_s2_relocation_draft` 22、
`wm_lot_channel_policy` 17、`s2_conflict_outbox` 与 `agent_exec_grant_used` 各 18、
`wm_dock_lock_anchor` 4、`wm_s2_legacy_up_anomaly` 10）。

| 主表 | 表名 | 迁移件 | 落地片 | 验证 | 当前调用方 |
|---|---|---|---|---|---|
| 1~2 | `agent_idempotency_record`（+`_archive`）、`agent_idempotency_failure_log` | `migrate_s2_s0_write_safety.sql` | F-113 | `unit_pass`，真库 9 例 | 未接线（S0 门闩，等 M2 业务入口） |
| 3 | `agent_exec_grant_used`（+`_archive`） | 同上 | F-113 | `unit_pass` | 未接线 |
| 4 | `wm_bin_reservation` | `migrate_s2_bin_reservation.sql` | F-121 | `unit_pass`，离线 16 + 真库 12 | 未接线（M0b 容量投影） |
| 5 | `wm_bin_lock_anchor` | **未建** | — | — | 见注 |
| 6 | `wm_dock_lock_anchor` | `migrate_s2_a0_dock_lock.sql` | F-114 | `unit_pass`，真库 19 + 离线 11 | **已接**：`WmPlatIoServiceImpl` 的 add / update |
| 7 | `wm_up_task` | `migrate_s2_up_task.sql` | F-115 | `unit_pass`，离线 10 + 真库 10 | 未接线 |
| 8 | `wm_s2_legacy_up_anomaly` | 同上（建表）+ 检测器 | F-115 / **F-122** | `unit_pass`，真库 11 | **手动**：`detectAll()`，按约定**不挂定时任务** |
| 9~10 | `wm_s2_acceptance_record`、`wm_lot_channel_policy` | `migrate_s2_acceptance.sql` | F-127 | `unit_pass`，离线 31 + 真库 6 | 未接线（`doAccept` 被 M2 冻结阻塞） |
| 11 | `wm_s2_relocation_draft` | `migrate_s2_relocation_draft.sql` | F-129 | `unit_pass`，离线 7 + 真库 9 | 未接线（M1 才有调用方） |
| 12 | `s2_conflict_outbox` | `migrate_s2_conflict_outbox.sql` | F-128 | `unit_pass`，真库 10 | 未接线（无消费端） |

> **主表 5 `wm_bin_lock_anchor`**：DDL 已在 v2.2 §2.4 定稿，但没有任何一片需要它——储位加锁属于 M0b 容量投影的写路径，而 M0b 运行态受 M2 冻结。按「不追加无调用方的空壳」的约定，**它不单独建空表**，将与 M0b 的第一段加锁代码一起交付。这一条是本表里唯一「12 张表没有全部建成」的地方，不隐藏。

非表能力（同属 M0a / M0b 范围，全部已落地并有真库或离线证据）：

| 能力 | 片 | 要点 |
|---|---|---|
| S2-Pre 只读审计 | F-111 | 12 处写口（Java 8 + C++ 4：C++ 侧 2 处改数量/库位、2 处仅描述列）、`DownGoodsDAO.cpp:49` P0 缺陷、`ba_platform.id` 实为 `P01` 短码 |
| 月台键归一与锁锚 | F-114 | 全别名压台检查、旧+新月台同锁、会话变量还原 |
| 读口登记与缓存失效 | F-116 / F-117 | 9 键 / 8 上架域读口；上架、待上架、下架、批量改储位四个写口提交后失效 |
| 真实 Redis 取证 | F-119 | 真 Redis 5 例 `e2e_pass`（密码不入库） |
| 待上架净余量三方口径 | F-118 / F-120 | 三处谓词/单位/行集均不同，工具只读对账 |
| 一致性检查工具 | F-124 | 读口清单、文档「8 读口」口径校验 |
| 验收底座 | F-125 | `CriteriaParserAdapter` + `UnitNormalizer` + `s2_policy.yaml`（严格同单位，异单位 `B-00`），离线 14 例 |
| 验收决策引擎 | F-127 | `B-00 ~ B-07` 八格按 PRD v1.1 §7.1–7.2 顺序判定，离线 17 例 |

## B. 必须业务 / 技术会签才能继续（阻塞中）

| # | 事项 | 现状 | 卡住什么 | 依据 |
|---|---|---|---|---|
| B1 | `s2_policy.yaml` 的**数值** | 骨架已建（`version: v0.1.0-draft`）：8 个规范单位、8 条同义词、天/日=1、月=30、年=365 | 品类温层阈值、各渠道 `P_c` / `m` / 周转天数未填，`AcceptancePolicy` 只能吃常量兜底 | `wms-agent/config/s2_policy.yaml`、F-125 |
| B2 | `wm_up_task` 十态跃迁表 | **已签（技术口径，2026-12-04）**：确认 `CREATED → DATA_MISSING/DIRECT_DISPATCH_READY/RESERVED/WAIT_CAPACITY`、`RESERVED → IN_PROGRESS/EXPIRED/CANCELLED`、`IN_PROGRESS → CONFLICT_PENDING/COMPLETED`、`CONFLICT_PENDING → IN_PROGRESS/COMPLETED`，终态无出边；`CREATED` 不得直达 `COMPLETED` | 已闭环；后续改边须同步 `UpTaskStatus` 与真库用例 | F-115 |
| B3 | B-00 ~ B-07 的**外部配置** | 判定逻辑已冻结（PRD v1.1 §7.1–7.2）并实现；待签的只是数值 | 无签署则灰度判定只能人工 | 见 B1 |
| B4 | M2 账本 Q1~Q4 终签 + `A5` 两列 | 未签；`wm_om_notice_h.channel_code`、`md_goods.unit_cost_ref` 仍缺 | **`doAccept` 接线前置**：验收决策要读账本余额 | `harness/plans/M2-*.md`、v2.2 §1.2 |
| B5 | 压台口径「收紧一档」 | **已签（技术口径，2026-12-04）**：过渡期以 `in_data IS NOT NULL AND out_data IS NULL` 即阻断为准（比文档 `[in_data, +∞)` 更严）；`out_data` 非空（办理离场）不受阻断 | M0b 引入预约时间窗时再回退到区间相交，届时需重新签 | F-114 证据 §3 |
| B6 | 待上架净余量以哪一侧为准 | **已签（技术口径，2026-12-04）**：以 **C 侧（S1 账本口径，`bin_sta IN ('N','I')` + `base_goodscount`）为唯一真相**；A（首页 `bin_sta='N'`）与 B（列表 `<> 'Y' OR IS NULL`）视作展示口径，差异由 `harness/tools/s2_pending_balance.py` 持续观测 | 首页/列表与账本的对不上从此是**已知差异**，不再是口径悬案；`bin_id` 空值仍建议显式报错（待 B4 落地时一并处理） | F-118、F-120 |
| B7 | 移库草稿的跃迁表 | **已签（技术口径，2026-12-04）**：`PREPARED → DISPATCHED/CANCELLED`、`DISPATCHED → DONE/PARTIAL_FAILED`、`PARTIAL_FAILED → DONE/FAILED_FINAL`，`DONE/CANCELLED/FAILED_FINAL` 无出边；只有 `PREPARED` 可取消 | 已闭环；`PARTIAL_FAILED` 的两条出口由重试结果决定，不再是推导 | F-129 证据 §3 |

> **签署记录（技术口径）**：2026-12-04，由项目负责人拍板确认 B2 / B5 / B6 / B7 四项工程口径；
> 均为**仓内可实现、无外部依赖**的决定，签后即按上表执行。B1 / B3 / B4 仍待业务与上游，
> 其中 B3 的数值一旦由业务填表，B1 的 `s2_policy.yaml` 同步生效（`version` 升到 `v0.2.0` 需重签）。

### B6 附：`bin_sta` 字母口径校正（2026-12-04）

`wm_om_qm_i.bin_sta` 曾有两套互相矛盾的含义（PRD 与 Java 首页相反），2026-12-04 已按 PRD 修正代码：

| 含义 | PRD B-2 / §10.4 | Java 首页实现 |
| :--- | :--- | :--- |
| 待拣货（有单未拣） | `bin_sta = 'N'` | `bin_sta = 'N'`（`WmOmQmIServiceImpl.java:42`，2026-12-04 由 `I` 改正） |
| 拣货中（扫码中） | `bin_sta = 'I'` | `bin_sta = 'I'`（`WmOmQmIServiceImpl.java:80`，2026-12-04 由 `N` 改正） |

`harness/tools/s2_todo_ports.py` 的 `drift` 已清空（该字段保留给日后再次漂移），用例同时钉住「登记=PRD」与「代码行=登记」。
历史缓存由 `GOODS_AWAITING_PICKING` / `GOODS_PICKING_IN_PROGRESS` 两个 Redis 键承载，TTL 仅 1~10 分钟，无需手工清理。

## C. Python / PostgreSQL 编排层（部分已落地，其余未开工）

| # | 事项 | 备注 |
|---|---|---|
| C1 | PG `ragent` 槽位 `V024 ~ V028` | 目录 `wms-agent/app/scan/migrations/`。**V024 已由 F-130 落地**、**V025 已由 F-131 落地**（`agent_s2_proposals` 22 列 / `_revisions` 15 列 / `_signatures` 14 列 + 部分唯一索引 `uq_s2_proposal_dedup`）、**V027 已由 F-133 落地**（`agent_s2_budget_guard` 11 列 + 唯一键 + 5 条 CHECK + `idx_s2_budget_period`），三者 up/down 齐备并已应用 dev `ragent` 与测试库。**V026、V028 仍未开工**：v2.2 §2 只给表名清单、无列级 DDL，需先补设计评审（V026 受 MySQL 写口与 M2 冻结阻塞，V028 受 4 周订单流阻塞）。 |
| C2 | `wms-agent/app/s2/` 编排包 | **已落地四片**：证据 Manifest（F-130）、提案审批签章（F-131：`proposals.py` / `proposal_store.py` / `router.py`，并含与 Java `agent_exec_grant_used` v2 的只读字段对照工具）、预算三级熔断桶（F-133：`budget.py` / `budget_store.py`，`consume()` 单条 UPDATE 完成累加、档位取劣与版本递增，只开放只读端点 `GET /agent/s2/budget/guard`）。**仍缺**：场景 B 决策单元 tick、执行结算与「按真实 `usage.total_tokens` 记账」的接线、KPI 回写（V028）——均依赖 B1~B7 与业务放行。 |
| C3 | Switchback 实验与指标日汇总 | 与 C1 的 V028 绑定；4 周真实订单流实验未启动 |
| C4 | S2 前端抽屉 | **已 e2e（F-132）**：通用壳 `components/agent-drawer-shell` + `components/s2-drawer`（列表 / 详情 / 证据 Manifest / 签章历史 + 五角色按钮隔离），数据层 `src/apis/s2-proposals.ts`，挂在 `layouts/default.vue`；真实浏览器 e2e 9 条断言全过（Edge headless + CDP，截图 `.runtime_tmp/f132_s2_drawer.png`），`verification_level = e2e_pass`。未做：多角色/多视口/跨浏览器。 |
| C5 | S2 的网关路由与端到端 | **已打通（F-131 e2e）**：网关 `inner-paths` 含 `/agent/s2/**`、Nacos 有 `s2` 配置块、`s2_qa` 角色已种入 dev RBAC；真实网关 10001 + oauth2 10400 实测放行 / 401 / 403 / 8 路并发签章 `new=1 / replayed=7`。F-133 的只读端点目前只在 TestClient 验过，未过网关。仍缺：生产同构环境、≥64 并发、真实 LLM 生成提案。 |

> **接线备注（F-133 遗留）**：`GLOBAL_MONTH` 桶当前只有「用量 / 档位」两件事，`admission()` 返回空映射。
> 后续把它接到 B/C 准入时，**95% 与 100% 两档必须同时约束 B、C 的准入**（月度上限是全局兜底，不应只降 C）；
> 具体语义（是否比 SCENARIO_DAY 更严）需与会签 B 类一并定。


## D. 本仓已具备、相关方需要知道的能力

- **迁移件**（7 个，全部 `IF NOT EXISTS`，已在 dev `zo_wms` 连跑两次验证幂等）：
  `migrate_s2_s0_write_safety.sql`、`migrate_s2_a0_dock_lock.sql`、`migrate_s2_up_task.sql`、
  `migrate_s2_bin_reservation.sql`、`migrate_s2_acceptance.sql`、`migrate_s2_conflict_outbox.sql`、
  `migrate_s2_relocation_draft.sql`；另有只写不跑的 `migrate_s2_exec_grant_backfill.sql`（S1→S2 严格迁移，需停窗）。
- **门禁**：`./init.sh --quick`（含 `feature_list.json` / `PROGRESS.md` 体积门禁）、
  `./init.sh --cpp`（**必须先 `export PATH=/d/DownloadPackage/environment:$PATH`**，否则误报重复键）、
  `harness/tools/` 下的 6 个 S2 工具 `s2_pre_audit.py`、`s2_s0_ddl.py`、`s2_pending_balance.py`、
  `s2_todo_ports.py`、`s2_seven_read_ports.py`、`s2_read_ports.py`，以及 `harness/tools/tests/` 的对应离线用例。
- **真库 IT 的统一约束**：都跑独立 schema（`s2_a0_it` / `s2_binres_it` / `s2_anom_it` / `s2_acc_it` /
  `s2_outbox_it` / `s2_reloc_it`），`@AfterAll` 默认 DROP，`-Ds2.*.it.keepSchema` 保留现场；
  连接参数一律 `192.168.89.128:3306`（`-Ds2.*.it.host/port/user/password` 可覆盖）。
- **关键不变量**（跨片一致，改动前须同步）：
  ① 所有写口只在 `affectedRows > 0` 后失效缓存，且在事务提交后（`evictAfterCommit`）；
  ② 状态变更一律 `UPDATE ... WHERE version = ?`，0 行再区分「版本冲突 / 非法跃迁 / 不存在」；
  ③ 连接一律 `DataSourceUtils` + `try/finally releaseConnection`，**不得 try-with-resources**；
  ④ 入库单位严格同单位，异单位 / 空 / 未知一律 `B-00 DATA_MISSING`，不做换算；
  ⑤ VETO 只在行锁内阻断 `SPECIAL_ACCEPTED`，且重复否决幂等。

## E. 未验证边界（本批封箱时仍未证明的事）

1. **Java 写口仍无 HTTP 层证据**：F-111~F-129 全部是 Java 类 / 仓储 / 真库层，控制器与事务边界未联调；Python 侧 `/agent/s2/*` 已有真实网关 e2e（F-131）与浏览器 e2e（F-132）。
2. **没有并发压测**：版本守卫与锁等待只有「两条并发事务」级别的用例。
3. **没有生产量级数据**：dev `wm_in_qm_i` 7 行、`wm_to_up_goods` 13 行，且关联键与基数量全为空。
4. **C++ 侧只有编译链接证据**：`DownGoodsDAO.cpp:49` 修复记 `static_pass + runtime_unverified`。
5. **主表 5 未建**，且 12 张表都没有真实业务入口写入过（唯一例外是月台锚的 add/update 路径）。
6. **F-130 的 Manifest 尚无真实写入方**：S2 tick 不存在，当前只有 `python -m app.s2.manifest_tool` 与用例能写；CLI 冒烟用的 `source_refs` 是夹具引用而非真实拍输入；`policy_hash` 只存哈希、不存策略快照，无法复核策略内容本身。
