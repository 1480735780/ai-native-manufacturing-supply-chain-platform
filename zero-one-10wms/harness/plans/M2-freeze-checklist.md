# M2 冻结评审清单（输入基线：设计文档 §6.6 附录 F）

> 状态：**待评审**（评审会未召开）。本清单是 M2 独立架构冻结的**唯一输入**，评审通过前不写任何 M2 代码。
> 依据：`wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md:485-520`（附录 F）、`V018__s1_runtime_and_metrics.up.sql`、`V022__s1_audit_samples.up.sql`、C++ `AdjustlistDAO.cpp:148` 旁路改数事实。
> 预审：2026-11-30 已完成 10 组 31 项核对，逐项判定见 `harness/evidence/M2-freeze-pre-review.md`；下表「结论」列填预审判定（A 已预审通过 / B 需评审会裁定 / C 缺前置条件），评审会的最终判定填在文末「评审签署」区。
> 判定口径：每项都必须给出「通过 / 带条件通过（列整改项）/ 退回」三选一，并附证据位置；全部为「通过」或「带条件通过且整改项有验收口径」才能签署冻结。
> 评审输入附件（2026-11-30 16:20 产出，均为**草案**，未纳入迁移目录、不会被执行）：
> `harness/plans/M2-appendix-F-revision-draft.md`（附录 F 修订）、`harness/plans/M2-ledger-ddl-mysql-draft.sql`（账本 DDL，**MySQL `zo_wms`**，归属 wms-j6）、`harness/plans/M2-reconciliation-sql-draft.sql`（对账 1~3 口径 SQL + 守恒自检）。
> **M2 实施计划与冻结前预审材料（2026-11-30 20:35 补齐）**：`harness/plans/M2-interface-contract-draft.md`（7 类操作触发点/幂等键/错误码）、`harness/plans/M2-state-machine-draft.md`（两桶/四类占用/守恒/熔断解冻）、`harness/plans/M2-test-plan-draft.md`（L1~L5 + P-1~P-5 + 数据门槛）、`harness/plans/M2-freeze-review-agenda.md`（议程/材料索引/D1~D6 待裁 + 证据仪表盘）。
> **2026-11-30 20:20 纠偏**：早期 `M2-ledger-ddl-draft-V023.sql`（PG `wms_agent.agent_s1_stock_*` 四表）已作废并 stub，原因见 `harness/evidence/M2-freeze-pre-review.md` 第五节（库放错、`bin_id`/`ku_wei_bian_ma` 混用、擅增设计外两表）。
> 「结论」列中的 **预审 C** 表示缺前置条件；标注 **载体草案已备** 的项，其 DDL/SQL/口径载体已产出，**仍需评审会逐项判定为通过**。

## 1. 键与字段映射（严禁混用 `bin_id`）

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 1.1 双键定义 | `ON_HAND` 桶以 `(location_code, pallet_id)` 为键；`bin_id` 仅在源表有该字段时映射为 `pallet_id` | 附录 F 表 1 的 5 张源表逐行核对（`wm_to_up_goods`/`wm_to_down_goods`/`wm_om_qm_i`/`wm_in_qm_i`/`wv_stock`） | **D1 已裁定 · 预审通过**：`location_code ← ku_wei_bian_ma`、`pallet_id ← bin_id`，8 列组合主键 + `version` 乐观锁 + `FOR UPDATE`（源码依据：j6 `ToShelvesServiceImpl.batchShelf` `setKuWeiBianMa(item.getBinId())` / `setBinId(item.getTinId())`，见 `M2-five-path-impact-list.md` §2.1） |
| 1.2 桶枚举 | 仅 `ON_HAND` / `IN_TRANSIT` 两个 `storage_bucket`；`IN_TRANSIT` 的 `location_code='IN_TRANSIT'`、`pallet_id` 取 `bin_id_to` 或 `order_id` | 迁移脚本与账本 DDL 对齐，枚举落 CHECK 约束 | 预审 C · 载体草案已备，待评审会判 |
| 1.3 单位口径 | 全部按 `base_unit` 核算；`base_goodscount` 为数量事实源，`goods_qua` 仅作旁路嫌疑列 | 对账 2 的换算式中 `md_goods.chl_shl` 用法明确 | **D4 已裁定**：主判定保留 `goods_qua × chl_shl = base_goodscount`，不因 dev 样本巧合同剔除换算；同单位比较降为诊断项 |

## 2. 状态机完备性（7 类账本操作 + S1 四动作）

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 2.1 触发点唯一 | `PUTAWAY`/`ALLOCATE`/`RELEASE`/`TRANSFER_OUT+IN`/`TRANSFER_REVERT`/`DEDUCT` 各自只有一个业务触发点，且与 Java 源码位置一一对应 | 附录 F 表 2 每行注明 `wms-j6`/`wms-j8` 类名与方法 | **D2 已收敛 + 2026-11-30 21:1x 跨栈核查更正**（`harness/plans/M2-five-path-impact-list.md` §3；证据 `harness/evidence/M2-write-point-check-2026-11-30.md`）：① `WmToDownGoodsServiceImpl:422`/`:439`（共用跃迁钩子 `:461-519`）=移位结果更新（`TRANSFER_OUT` 侧）、② `ReceiptServiceImpl:169`=回单新增（`DEDUCT`）、③ `ManyReceiptsServiceImpl:215`=状态跃迁（暂不落）、④ `LoadCheckServiceImpl:132`=复核推进（**改判为 `DEDUCT` 路 A 锚点**）、⑤ `TaskConfirmServiceImpl:141`=任务确认（不落）；`PUTAWAY`=j6 `ToShelvesServiceImpl.batchShelf`；**`ALLOCATE` 仓内写点 = `waveGen`（`POST /task-confirm/wave`）**、**`RELEASE` 载体 = W2/W3/W4** —— 既有「ALLOCATE 无写入点 / RELEASE 无载体」结论**已更正**。**遗留 Q1~Q5 见影响面清单 §3** |
| 2.2 禁止重复 ALLOCATE | `TaskConfirmServiceImpl.batchConfirmTask` 仅置 `bin_sta='Y'`，不得再次触发 `ALLOCATE` | 代码引用 + 单测断言（账本无第二条 ALLOCATE 事件） | 预审 A |
| 2.3 终态扣减唯一 | 只有写 `wm_notice_conf` 或 `wm_om_notice_h` 终态回单时才 `DEDUCT` | 与 M1a 只读口径（`wm_om_notice_h` 未达复核）不冲突 | 预审 A |
| 2.4 S1 四动作边界 | `RESERVE`/`TTL_RELEASE`/`LOCK`/`UNLOCK` 只改 `reserved_high_qty`/`reserved_mid_qty`/`locked_temp_qty`，不动 `physical_qty` | 与 §6.5 正逆向公式、`chk_lot_qty_conserve` 对齐 | 预审 C · 载体草案已备，待评审会判 |
| 2.5 状态机图 | 无悬空边（每个 `op_type` 有前驱与后继）、无自环、终态可判定 | 生成边表并人工走查 3 条典型路径（正常出库 / 下架撤销 / 取消波次） | 预审 C · 载体草案已备，待评审会判 |

## 3. 幂等、并发与冲销

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 3.1 幂等键 | `uk_ledger_biz_idem` 由 `(op_type, biz_table, biz_id, attempt_seq)` 组成，重复写入返回已有行 | 并发 20 线程同键插入只成功 1 次 | 预审 C · 载体草案已备，待评审会判 |
| 3.2 双边原子性 | `TRANSFER_OUT+IN` 在同一事务内完成；任一失败整体回滚，不留单边 | 真实 PG 事务用例（模拟中途失败） | 预审 C · 载体草案已备，待评审会判 |
| 3.3 冲销幂等 | `RELEASE`/`TRANSFER_REVERT` 重复执行不产生负数或双倍恢复 | 幂等用例 + 余额断言 | 预审 C · 载体草案已备，待评审会判 |

## 4. 守恒与不可变约束

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 4.1 余额非负 | `physical_qty ≥ 0`、`reserved_* + locked_temp_qty ≤ physical_qty`、`reserved_* ≥ 0` | DDL CHECK 约束 + 违约插入被拒用例 | 预审 C · 载体草案已备，待评审会判 |
| 4.2 明细守恒 | `sum(ledger.qty) = balance` 按桶恒等（`chk_lot_qty_conserve`） | 每日对账任务闭环 | 预审 C · 载体草案已备，待评审会判 |

## 5. 期初回填（停窗）

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 5.1 ON_HAND 回填 | 按 `(ku_wei_bian_ma, bin_id, cus_code, goods_id, goods_batch, goods_pro_data)` 聚合净量 | 回填 SQL + 行数核对 + 与 `wv_stock` 差异清单 | 预审 C · 载体草案已备，待评审会判 |
| 5.2 已分配回填 | `wm_om_qm_i (bin_sta IN ('N','I'))` 聚合进 `allocated_outbound_qty` | 与 `wv_today_stock_move` 待下架口径比对 | 预审 C · 载体草案已备，待评审会判。**2026-11-30 21:1x 补**：仓内写点 W1 已定位（`waveGen` 同事务埋点），**仓外插入**部分由**小时级对账作业**兜底（Q4 拍板方向）；dev 实测 `wm_om_qm_i` 仅 **4 行**（`bin_sta` `'I'`×2 / `'N'`×2，`wave_id`/`bin_id`/`tin_id`/`base_goodscount` **全 NULL**）→ **无真实流量，回填与熔断均无法在 dev 端到端验证**，须在影子期取样后复核 |
| 5.3 在途回填 | `wm_to_down_goods WHERE order_id NOT IN (wm_notice_conf)` | 行数与金额级抽样核对 | 预审 C · 载体草案已备，待评审会判 |
| 5.4 停窗与回滚 | 停窗步骤、校验点、失败回滚脚本齐备 | 演练记录（测试库执行一次并回滚） | 预审 C · 载体草案已备，待评审会判 |

## 6. 三方对账与漂移熔断

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 6.1 对账 1 | `s1_stock_lot_balance(ON_HAND).physical_qty` vs `wv_stock(kuctype='库存').base_goodscount` | 差异行清单与容忍度定义 | **D3 已裁定**：基本单位数量 **0 容忍** —— 任何非零差异 → 该批次 `DRIFT_FROZEN` + 人工处置，**不得自动抹平** |
| 6.2 对账 2（旁路） | 近 2 小时 `wm_to_up_goods.update_date` 变更行满足 `CAST(goods_qua AS DECIMAL(14,3)) * COALESCE(md_goods.chl_shl,1) == CAST(base_goodscount AS DECIMAL(14,3))` | **实测（2026-11-30）：该表达式在 dev 6 行里只有 2 行成立，4 行 DRIFT 全在 `chl_shl=50` 的 RL001；同单位比较 `goods_qua = base_goodscount` 6/6 成立** | **D4 已裁定**：**保留设计公式为主判定**，不因样本巧合同剔除换算；同单位比较降为**诊断项**（只记录不熔断）。`chl_shl` 语义若与公式不符须走**设计文档变更流程**修订 §6.6，不在实现里换公式 |
| 6.3 对账 3 | `IN_TRANSIT` 余额 vs 未回单 `wm_to_down_goods` 汇总 | 差异清单；**实测：dev `order_id` 46/46 为 NULL，NOT EXISTS 回单判定无区分度，且 42/46 行为 `TEST-DOWN-0-*` → 只能等生产只读数据取证** | 预审 C · 载体草案已备，待评审会判 |
| 6.4 漂移熔断 | 任一偏移 `!= 0` → 该批次 `reconcile_status='DRIFT_FROZEN'`，并冻结关联储位/托盘/批次的 S1 预留与释放写操作 | 熔断用例 + 冻结范围查询 | **D3 已裁定**：0 容忍 + **不得自动抹平**（禁止 `UPDATE ... SET physical_qty = 业务真账值`）；解除需人工确认后连续 2 次全 OK |
| 6.5 货值口径（D6 新增） | 货值金额口径与**数量熔断分离**：`md_goods.unit_cost_ref` 由商品主数据/财务补录；缺失率 `cost_missing_ratio < 5%` 才允许进入货值类判定 | `cost_missing_ratio` 统计 + 硬门禁用例 | **D6 已裁定**：缺失率 ≥ 5% → 阻断货值判定（走 TBD-4 口径），**不参与数量熔断**；两者不得混算 |

## 7. 底座 B 契约（可售库存 / 预留池）

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 7.1 可售库存定义 | `available = physical_qty − reserved_high_qty − reserved_mid_qty − locked_temp_qty`，且仅 `ON_HAND` 参与 | 公式与 §6.5 一致 | 预审 C · 载体草案已备，待评审会判 |
| 7.2 影子与真实隔离 | M1b dev 影子卡片不得影响余额（`productionEvidence=false` 的卡片禁止触发账本） | 网关闭环：影子卡调账本接口必须 403 | 预审 B |

## 8. PolicyProvider 切换契约

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 8.1 三态定义 | `disabled` / `dry_run` / `live` 的读写行为逐态定义；`live` 必须要求 `maturity_stage='ready'` | 与 `chk_s1_live_requires_ready` 对齐 | 预审 B |
| 8.2 回滚开关 | 任一 `policy_*` 可一键回 `disabled`，下一拍生效且保留历史记录 | 演练：切 `disabled` 后不再写账本 | 预审 A- |
| 8.3 fail-closed | 策略缺失/版本不一致/开关行缺失 → 拒绝写账本并告警，不默认放行 | 三个负向用例 | 预审 B |
| 8.4 审计字段 | 每次策略决策写 `policy_version`、`policy_hash`、`decision_mode`、操作人、trace_id | 字段清单与落库位置 | 预审 B |

## 9. 权限与审计

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 9.1 写权限 | 只有 `s1_sup` / 服务令牌（`agent_service`）可写账本；人工作废走审批流 | `@ResourcePermission` + `@S1HardAuthorize` 声明 | 预审 C · 载体草案已备，待评审会判 |
| 9.2 审计不可删 | 账本与决策审计只允许追加，删除走归档表 | DDL 无 DELETE 授权 + 归档策略 | 预审 C · 载体草案已备，待评审会判 |

## 10. 迁移与灰度

| 检查 | 判定标准 | 证据要求 | 结论 |
|---|---|---|---|
| 10.1 迁移约定 | `V023+` 每份 up/down 成对，down 先 `*_backup` 再删；版本号连续 | `tests/test_s1_migrations.py` 断言范围同步 | 预审 A |
| 10.2 灰度顺序 | 期初回填 → 对账 1/3 全绿 24h → 开 `ALLOCATE/RELEASE` dry_run → 比对 → 开 live 单仓 | 灰度检查表与每步回滚点 | 预审 C · 载体草案已备，待评审会判 |

## 评审会需裁定的四项（预审提出，不替人决定）

> **2026-11-30 评审反馈已裁定 D1/D3/D4/D5/D6**（详见各行「结论」列与 `M2-ledger-ddl-mysql-draft.sql` 头注）。
> 剩余待终签项收敛为 Q1~Q5（`harness/plans/M2-five-path-impact-list.md` §3；Q5 = 渠道验收线分两档）。
> **2026-11-30 22:44 已终签**：Q1/Q3/Q4/Q5 通过，Q2 带条件通过（整改项 R1）；见 `harness/evidence/M2-freeze-signoff-2026-11-30.md`。

| # | 待裁 | 现状与影响 | 当前状态 |
|---|---|---|---|
| 1.1 | **双键定义**：`pallet_id` 取 `bin_id` 还是 `ku_wei_bian_ma` | 附录 F 写「禁止混用 `bin_id`」，但真实库两个都存在。建议余额键 = `(warehouse, cus_code, goods_id, goods_batch, bin_id)`，`ku_wei_bian_ma` 作冗余列 | **已裁定（D1）**：8 列组合主键 `location_code ← ku_wei_bian_ma` / `pallet_id ← bin_id` + `version` 乐观锁 + `FOR UPDATE` |
| 2.1 | `PUTAWAY`/`TRANSFER_*` 触发点范围 | `S1EventType.Action` 全仓 13 处已枚举（COMPLETED 5、ASSIGNED 2、STARTED 3、REVERTED 1 + 测试 2）；5 条 COMPLETED 路径是账本 PUTAWAY 候选触发点，需逐条圈定 | **已收敛（D2）**：五条路径归属见影响面清单；遗留 Q1~Q5 待终签 |
| 6.1/6.2 | 对账容忍度与漂移熔断阈值 | 见 `M2-reconciliation-sql-draft.sql` §四建议值；容忍度直接决定 `DRIFT_FROZEN` 触发面 | **已裁定（D3/D4）**：数量 0 容忍、不得自动抹平；RECON_2 保留设计公式为主判定 |
| 6.3 | **`chl_shl` 业务语义**（2026-11-30 新增） | 附录 F 假定 `goods_qua × chl_shl = base_goodscount`，实测 6 行仅 2 行成立；同单位比较 6/6 成立 | **已裁定（D4）**：保留公式；语义若不符走设计文档变更流程，不在实现里换公式 |

## 2026-11-30 评审裁定落地对照表（D1/D3/D4/D5/D6）

| 裁定 | 内容 | 落点 |
|---|---|---|
| D1 | 8 列组合主键 + `version` 乐观锁 + `FOR UPDATE`；`ku_wei_bian_ma`=库位、`bin_id`=托盘 | `M2-ledger-ddl-mysql-draft.sql` §1/§2 注释、`M2-interface-contract-draft.md` §1/§2.1、`M2-freeze-checklist.md` 1.1 |
| D3 | 基本单位数量 0 容忍 → `DRIFT_FROZEN` + 人工处置，**不得自动抹平** | `M2-reconciliation-sql-draft.sql` RECON_2 头注 + §四熔断块、`M2-interface-contract-draft.md` §4 |
| D4 | RECON_2 保留 `goods_qua × chl_shl = base_goodscount` 主判定，同单位比较降为诊断项 | `M2-reconciliation-sql-draft.sql` RECON_2 头注、`M2-freeze-checklist.md` 1.3/6.2 |
| D5 | 渠道双轨：上游透传 `wm_om_notice_h.channel_code`（P1，列未就位）+ 业务映射表 `s1_channel_mapping`（P2~P5）；全未命中 → `UNKNOWN` | `M2-ledger-ddl-mysql-draft.sql` §4（映射表 DDL）、`M2-interface-contract-draft.md` §1/§3.1、`M2-state-machine-draft.md` I-5 |
| D6 | 货值口径依赖 `md_goods.unit_cost_ref`（上游补录）；`cost_missing_ratio < 5%` 硬门禁；货值与数量熔断分离 | `M2-ledger-ddl-mysql-draft.sql` 头注、`M2-interface-contract-draft.md` §1/§4、`M2-freeze-checklist.md` 6.5 |
| **Q5（已终签 2026-11-30）** | **渠道验收线分两档**：**≥95% = 初版映射规则表准入线（进影子模式）**；**≥98%/≥99% = TBD-3 切硬预留退出线**（200 单 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档数学同源、不冲突 | `M2-outbound-01-channel-mapping-rulesheet.md` §7（§7.1/§7.2）、`s1-channel-mapping-acceptance.md` §5.0、`M2-freeze-review-agenda.md` §2.1 Q5 |
| **D2 附则（2026-11-30 21:4x）** | **`bin_sta` 枚举分表写死**：出库 `wm_om_qm_i` = `I` 未分波次初值 / `N` 已分波次待下架 / `Y` 已确认下架；入库 `wm_in_qm_i` = `N` 未上架待上架 / `I` 上架中 / `Y` 已上架。**同字母异义，F-039 开发必须按表取枚举** | `M2-five-path-impact-list.md` §2.0、`M2-appendix-F-revision-draft.md` §二.1、`harness/evidence/M2-write-point-check-2026-11-30.md` §5、`M2-interface-contract-draft.md` §2.2/§2.3、`M2-test-plan-draft.md` §2 造数前置 |

## 评审签署

> **2026-11-30 22:44 已会签（带条件通过）**：完整记录见 `harness/evidence/M2-freeze-signoff-2026-11-30.md`。
> D1~D6 全部「通过」；Q1/Q3/Q4/Q5「通过」；**Q2「带条件通过」**（条件 = 上游出具 `om_sta` 完整枚举，见整改项 R1）。

| 项 | 内容 |
|---|---|
| 评审日期 | **2026-11-30** |
| 结论 | **带条件通过**（架构可冻结 = 是；运行态可放行 = **否**） |
| 整改项 | **R1** 上游 `om_sta` 完整枚举（Q2 条件，责任：出库/回单业务方 + 上游 ERP）；**R2** 渠道映射规则集（≥80% 覆盖 / ≥95% 准入线，责任：业务方）；**R3** `md_goods.unit_cost_ref` 补录（`cost_missing_ratio < 5%`，责任：商品主数据/财务）；**R4** `wm_om_notice_h.channel_code` 列（责任：上游 ERP）；**R5** TBD-1 生产 14 天窗口；**R6** TBD-3 连续 7 天影子（当前 1/7）。验收口径见 `M2-freeze-signoff-2026-11-30.md` §4 |
| 签署 | 评审会主任（用户，2026-11-30 会话指令）；记录人：实施 Agent |

## 冻结通过后的动作

1. 按附录 F 拆 M2 实施功能（F-036 起）：账本 DDL → 7 类操作服务 → 冲销与对账 → PolicyProvider 接入 → 影子回归。
2. 每项沿用「落码 + 真实 PG 取证 + 门禁 + 证据外置 + 提交」。
3. M3 live 继续禁止，直到 M2 冻结 + 期初回填 + 三方对账全绿。
