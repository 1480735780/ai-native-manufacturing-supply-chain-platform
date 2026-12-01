# M2 库存账本测试计划（草案 v0.2）

> 状态：**冻结前材料，未实施**。定义 M2 落地时必须产出的测试分层、用例清单与
> 数据门槛；不写测试代码。依据设计文档 §4.1（预算）、§4.4（门禁 + 7 项协议必测）、
> §5 M2 回滚预案、§6.1（锁序/SAVEPOINT）。
> 结论用途：冻结评审据此确认「验收口径是否可执行」，而非确认「已实现」。
> 2026-11-30 评审裁定 **D1（并发）/ D3（数量 0 容忍）/ D4（RECON_2 主判定公式）/
> D5（渠道双轨）/ D6（货值口径与门禁）** 已回填为验收用例，见 §2.1；D2（五路径只读
> 影响面）见 `M2-five-path-impact-list.md`。

## 1. 分层与责任

| 层 | 范围 | 载体 | 通过标准 |
|---|---|---|---|
| L1 纯函数 | 幂等键生成、桶迁移选择、守恒判定、对账判定（MATCH/DRIFT）、渠道求值（D5 P1~P5/UNKNOWN）、货值缺失率计算（D6） | Python 或 Java 单测（与 §4.4 一致的既有门禁） | 全部用例通过、覆盖率不降 |
| L2 MySQL 集成 | 埋点与业务同事务、行级锁、`version` 递增、唯一键幂等、8 列组合主键 + `FOR UPDATE`（D1） | 真实 MySQL `zo_wms`（测试库或 dev，必须真实事务） | 每类操作至少 1 正 1 反 |
| L3 对账作业 | RECON_1/2/3 + 守恒自检、`DRIFT_FROZEN` 写回、解冻滞回 | 真实 MySQL + 定时任务（可手动触发） | 构造偏移能熔断、修正后连续 2 次 OK 能解冻 |
| L4 数据门槛 | TBD-1 / TBD-3 / TBD-4 退出证据 | `harness/tools/replay_backtest.py`、`shadow_observe.py`、`prod_sampling.py` | 闸门结论为 `GO` 且证据批可追溯（sha256 + manifest） |
| L5 回滚演练 | `PolicyProvider` 一键切回、全量对账快照归档 | 演练脚本 + 归档目录 | 切换后主流程不变、账本快照可恢复 |

## 2. L1/L2 用例清单（按操作）

> **造数前置条件（2026-11-30 21:4x 写死）**：`bin_sta` **按表取值** ——
> 出库 `wm_om_qm_i`：`I`=未分波次初值 / `N`=已分波次待下架 / `Y`=已确认下架；
> 入库 `wm_in_qm_i`：`N`=未上架待上架 / `I`=上架中 / `Y`=已上架。
> **两表同字母异义**，涉及 `ALLOCATE`/`RELEASE`/`PUTAWAY` 的用例必须分表造数（权威表：`M2-five-path-impact-list.md` §2.0）。

| 操作 | 正向 | 反向（必须被拒） |
|---|---|---|
| `PUTAWAY` | 余额 `physical +q`、流水 1 行、`version +1`；幂等键 `PUTAWAY:wm_to_up_goods:<wm_to_up_id>` 重复投递只记一次 | 数量来源全 NULL → 拒绝且业务回滚；同 `wm_to_up_id` 重放 → 不重复记账；`ku_wei_bian_ma`（储位编码）与 `bin_id`（物理储位主键）混用 → 拒绝 |
| `ALLOCATE` | **仓内写点 W1**：`POST /task-confirm/wave` → `waveGen` 置 `bin_sta='N'` → `allocated +q`、流水 1 行；仓外插入部分由**小时级对账**按 `bin_sta IN ('N','I')` 聚合同步 | `TaskConfirmServiceImpl.batchConfirmTask` 路径**不得**触发；`AcceptServiceImpl`（写 `wm_in_qm_i`）与 `S1OutboundOpsService.startOps`（`STARTED` 语义）**不得**当 ALLOCATE 触发点 |
| `RELEASE` | `allocated -q`（W2/W3/W4 三条载体各记一次） | 对已 `'Y'` 确认的任务 → 拒绝；扣到负数 → 拒绝 |
| `TRANSFER_OUT+IN` | 双边各 1 行、总量不变；触发点 `WmToDownGoodsServiceImpl.java:422`（单条）/`:439`（批量），跃迁判定见 `:491-496` | 只写一侧 → 回滚；目标批次 `DEDUCT` 后 → 拒绝 |
| `TRANSFER_REVERT` | 第一版**显式未闭合**（W4 硬删有载体但**缺权威撤销原因**、且**不回填 `wm_to_up_goods`**）→ 断言零流水并进入人工处置队列 | 不得凭空生成还原流水；不得把下架硬删（`removeDownGoods`）当成 REVERT |
| `DEDUCT` | **路 A（优先）**一键复核 `LoadCheckMapper.xml:5-16`（同一条 SQL 写 `goods_quaok` + `om_sta='复核完成'`）+ 既有路 `ReceiptServiceImpl.java:169`（写点 `:87-94` / `:112-130`）：`IN_TRANSIT -q` | 更新/删除回单 → 不埋点（断言零流水）；`om_sta` 不在白名单 → **默认拒绝**，不记 DEDUCT；`已删除`/作废态 → 严禁扣减实物 |
| 守恒 | `I-3` 边界值相等 → 通过 | 越界 1 单位 → 拒绝 + 冻结 |
| 加锁 | 并发两事务按 8 列字典序 → 无死锁 | 反向加锁顺序 → 由代码审查 + 压测发现（不允许人工绕序） |

### 2.1 裁定专项用例（D1 / D3 / D4 / D5 / D6）

| 编号 | 裁定 | 验收用例 | 通过判据 |
|---|---|---|---|
| S-D1 | D1 并发 | 两线程对同一 8 列组合键 + `version` 乐观锁更新；`FOR UPDATE` 按全局锁序加锁 | 恰好一线程成功、另一线程 `version` 冲突回滚；无死锁、无双写 |
| S-D3 | D3 数量 0 容忍 | 构造 1 单位数量偏移 | 账本行置 `DRIFT_FROZEN`；**断言期间无任何 `UPDATE ... SET physical_qty / allocated_qty`**（禁止自动抹平）；货值偏差**不参与**本熔断 |
| S-D4 | D4 主判定公式 | 主判定 `goods_qua × chl_shl = base_goodscount`；诊断项 `goods_qua = base_goodscount`（同单位） | DRIFT 判定只按主判定公式；同单位比较结果仅落诊断字段，不改判、不触发熔断 |
| S-D5 | D5 渠道双轨 | P1 上游透传 `wm_om_notice_h.channel_code`；P2~P5 查 `s1_channel_mapping`（唯一键 `(priority, warehouse_code, match_key)`）；全未命中 | P1 命中取透传值；映射表按优先级唯一命中；未命中 → `UNKNOWN` 且 `is_high_gate=false`；`UNKNOWN` 不得消耗高门槛配额；留痕落命中的规则行 |
| S-D6 | D6 货值门禁 | `md_goods.unit_cost_ref` 缺失比例，阈值 `cost_missing_ratio < 5%` | `ratio >= 5%` → 硬门禁拒绝放行（边界 `= 0.05` 判拒绝）；货值熔断与数量熔断**分离**（货值缺失不触发 `DRIFT_FROZEN`） |

## 3. 协议级用例（§4.4 中与 M2 相关的 5/6/7 已由 F-034 覆盖，M2 需新增/复用）

| 编号 | 场景 | M2 验收点 |
|---|---|---|
| P-1 | 幂等并发撞键 | 两实例同时 `PUTAWAY` 同一 `biz_idem_key` → 只有 1 行流水、余额只加一次；叠加 `version` 乐观锁断言（D1） |
| P-2 | SAVEPOINT 原子性 | 账本写成功后业务抛异常 → 账本回滚零残留；仅事件表约束异常 → 主业务提交并降级告警 |
| P-3 | 跨库补偿对账 | 账本与 `wv_stock` 分属同库同事务，禁止出现「账本已写、业务未写」的可观测窗口 |
| P-4 | 锁序 | j6/j7 并发埋点不产生锁序反转死锁（压测 ≥ 100 并发 5 分钟零死锁） |
| P-5 | 熔断/解冻 | 构造 1 单位偏移 → `DRIFT_FROZEN`；修正 + 2 次全 OK → 解冻；全程不得出现自动抹平写库动作（D3） |
| P-6 | 渠道求值（D5） | P1 透传 / P2~P5 映射表 / 全未命中三路各 1 例 + `UNKNOWN` 不跨池 | 求值留痕落 `s1_channel_mapping` 命中的规则行；未命中留痕 `UNKNOWN` 且高门槛不消耗 |
| P-7 | 货值门禁（D6） | `cost_missing_ratio` 取 0.04 / 0.05 两例 | `< 5%` 放行、`= 5%` 拒绝；货值缺失不写 `DRIFT_FROZEN` |

## 4. 数据门槛（与 TBD 绑定，当前均为 INSUFFICIENT）

| 证据 | 门槛 | 当前状态 | 依赖 |
|---|---|---|---|
| TBD-1 | 14 天、≥2 峰值日、`EXPLICIT_SCAN ≥ 0.70`、三桶各 ≥100、MAPE < 0.20 | **INSUFFICIENT**（测试环境 10 行/1 天/0.50/仅 NORMAL） | 生产只读采样（`wms_s1_ro` 已建，窗口 2026-11-30→12-14） |
| TBD-3 | 200 单（京东+猫超 ≥ 40%）双人复核 ≥98%/≥99% + 7 天影子零严重漏保护 | **INSUFFICIENT**（影子第 1 天、19 天倒计时；渠道映射规则集未交付） | 业务映射规则集（D5 P2~P5）+ 22:00 每日 `capture`（已挂计划任务）；D5 P1 依赖上游 `wm_om_notice_h.channel_code` 列就位 |
| TBD-4 | 货值加权覆盖率 T+60 ≥80%、T+120 ≥90%；`cost_missing_ratio < 5%` | **未开始**（`md_goods` 无货值列、`s1_stock_lot_balance` 未建） | M2 落地 + 单价补录；D6 硬门禁依赖 `md_goods.unit_cost_ref`（上游前置，M2 不擅自 ALTER `md_goods`） |

> 三条门槛未 GO 之前，冻结会只能给出「架构可冻结、运行态不可放行」的结论；这与 §5 放行表 L351 一致。

## 5. 回滚演练（L5）

1. `PolicyProvider` 切回 `YamlPolicyProvider` → 主业务链路无感、S1 决策读旧策略；
2. 切回前强制执行一次全量对账快照归档（`harness/data/reconcile-snapshots/<ts>/`）；
3. 演练记录（操作人、时间、切换前后各 1 小时业务错误率）进 `harness/evidence/`；
4. 演练失败即视为 M2 未达冻结条件，不允许带病上线。

## 6. 门禁接入（实施时）

- Python：`wms-agent` 全量 pytest 零退化（当前 940 passed / 12 skipped 为基线）；
- Java：`init.sh --java-test` 全部测试类实际执行（当前 34 类）；
- 新增 MySQL 相关用例：**必须**在真实 MySQL 运行（沿用 `WMS_AGENT_TEST_DB_URL` 的显式跳过约定，不得用 SQLite 替代）；
- 文档门禁：`check-feature-json` + `init.sh --quick` 保持绿。

## 7. 待评审会裁定

### 7.1 承接 D2 影响面清单的 Q1~Q5（见 `M2-five-path-impact-list.md` §3）

| # | 待裁 | 核查结论（2026-11-30 21:1x 跨栈核查后） | 影响到的用例 |
|---|---|---|---|
| Q1 | `TRANSFER_OUT` 的唯一触发点在哪 | `WmToDownGoodsServiceImpl.java:422`（单条 `modifyAdPick`）/ `:439`（批量 `modifyAdPickList`）**共用跃迁钩子** `:461-519`；原记的 `:503` 是事件构造链里的 `.action(...)` 行（`builder()` 起于 `:500`）不是 UPDATE；另有 T3 复核 `LoadCheckMapper.xml:5-16` 也写 `goods_quaok`，但归 `DEDUCT` 路 A 不归移位 | §2 `TRANSFER_OUT+IN` 行 |
| Q2 | `wm_om_notice_h.om_sta` 跃迁白名单能否给出 → 决定 `DEDUCT` 是否双路 | 白名单**草案已出**（`harness/plans/M2-om-sta-whitelist-draft.md`）：Fail-Safe 默认拒绝、配置化 `md_om_sta_whitelist`、白名单第 1 项 = `复核完成`、路 A（复核同事务）优先 + 路 B（回单补录）、禁「先扣后冲正」；「已发运/已回单」字面量**待业务给权威枚举** | §2 `DEDUCT` 行、S-D5 |
| Q3 | `RELEASE` / `TRANSFER_REVERT` 补埋点，还是第一版显式未闭合 + 人工处置 | 载体已确认：`RELEASE` = W2/W3/W4 三条删除路径（其中 W2 只删 `bin_sta='I'`）；`TRANSFER_REVERT` = W4 硬删，**缺撤销原因、不回填 `wm_to_up_goods`** → 载体在、语义缺 | §2 `RELEASE` / `TRANSFER_REVERT` 行 |
| Q4 | `ALLOCATE` 补写入点，还是只做期初回填/对账 | 仓内**有**写点 W1 = `waveGen`（`POST /task-confirm/wave` → `update wm_om_qm_i set wave_id=?, bin_sta="N"`）→ 可同事务埋点；**仓外插入**（无 `INSERT INTO wm_om_qm_i`）只能小时级对账汇总 | §2 `ALLOCATE` 行 |
| Q5 | 渠道验收线分两档（初版导入 vs TBD-3 切硬预留） | 两个数字**不冲突**：**≥95%** = 初版映射表**准入线**（进影子模式；原型 v3.1 冷启动 Modal 口径），**≥98% / ≥99%** = TBD-3 **切硬预留退出线**（v2.3-rc1 §4.2，200 单 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档数学同源 | §2 `DEDUCT`/渠道求值用例、S-D5、P-6（渠道求值） |

> **用例前置条件（2026-11-30 21:4x 写死）**：构造 `wm_om_qm_i` 数据时，`bin_sta` 必须按**出库口径**取值 ——
> `I`=未分波次初值 / `N`=已分波次待下架 / `Y`=已确认下架；
> **不得**照搬入库表 `wm_in_qm_i` 的 `N`=未上架 / `I`=上架中 / `Y`=已上架（见 `M2-five-path-impact-list.md` §2.0）。
> 凡涉及 `ALLOCATE`/`RELEASE` 的用例，入库表与出库表**分表造数**，防止断言写反。

> 未终签前，相关用例按「第一版显式未闭合 + 人工处置」口径准备，不写自动补账逻辑。

### 7.2 本计划自身待裁

1. L2 是否允许在 dev `zo_wms` 上建账本表（还是必须独立测试库）；
2. P-4 压测规模（100 并发 5 分钟是否足够）；
3. TBD-4 的单价补录责任人与时限（否则覆盖率门槛无法计算）。
