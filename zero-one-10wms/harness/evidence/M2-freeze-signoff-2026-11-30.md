# M2 冻结评审会签记录（D1~D6 + Q1~Q5）

- 会签日期：2026-11-30 22:44（Asia/Shanghai）
- 会签依据：评审会主任在会话中直接下达「**可以，开始评审会签 D1~D6 + Q1~Q5。再开始 F-039。**」——即授权按 §2/§2.1 的建议结论签署，并登记 F-039 起的 M2 实施项。
- 输入材料：`harness/plans/M2-freeze-review-agenda.md` 材料索引 14 项（全部草案，未实施）；`M2-write-point-claims.tsv` + `verify_m2_claims.py`（**29 PASS / 0 FAIL**，任何 FAIL 即 exit 1）。
- 记录人：实施 Agent（非决策人）；**Q2 为带条件通过，条件未满足前不产生任何行为变化**。

## 1. 二段结论（本会签的核心产物）

| 结论 | 判定 | 依据 |
|---|---|---|
| **架构可冻结** | **是** | 8 份 M2 材料口径已对齐 D1~D6；跨栈写入点全部有源码 `file:line` 且可机器复核；D2 附则 `bin_sta` 分表写死；Q1~Q5 已给出终签结论 |
| **运行态可放行** | **否** | TBD-1 NO-GO（生产窗口 2026-11-30→12-14 无数据）；TBD-3 **1/7 天**（22:00 计划任务首日已跑通，`INSUFFICIENT`）；TBD-4 未开始（账本未建 + `md_goods.unit_cost_ref` 不存在）；`wm_om_notice_h.channel_code` 列当前不存在 |

> 冻结的含义：**可以按附录 F 拆片实施代码**，不等于可以在生产库开写。默认开关必须关闭，逐片合入，每片带证据。

## 2. D1~D6 签署（回填确认）

| # | 事项 | 签署 | 签署口径（与各行「结论」列一致） |
|---|---|---|---|
| D1 | 余额主键与 `pallet_id` 来源 | **通过** | 8 列复合主键 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`；`location_code ← ku_wei_bian_ma`（库位）、`pallet_id ← bin_id`（托盘），**不混用**；并发 = `version` 乐观锁 + 8 列主键 `FOR UPDATE` + §6.1 全局锁序 |
| D2 | `PUTAWAY`/`ALLOCATE` 触发范围 | **通过** | 五条 COMPLETED 路径逐条圈定（见 `M2-five-path-impact-list.md`）；`PUTAWAY` = j6 `ToShelvesServiceImpl.batchShelf`；`ALLOCATE` = 仓内 W1 `waveGen`（`POST /task-confirm/wave`）+ 仓外小时级对账；`batchConfirmTask` 只置 `'Y'`，不重复 `ALLOCATE`；**附则**：`bin_sta` 分表写死（出库 `I`/`N`/`Y` ≠ 入库 `N`/`I`/`Y`） |
| D3 | 对账容忍度与熔断 | **通过** | 基本单位数量 **0 容忍**；任何非零差异 → `reconcile_status='DRIFT_FROZEN'` + 人工处置；**禁止 `UPDATE ... SET physical_qty=...` 自动抹平**；连续 2 次全 OK 才解冻 |
| D4 | `chl_shl` 语义 | **通过** | 保留设计公式 `goods_qua × chl_shl = base_goodscount` 为主判定；同单位比较降为**诊断项**（只记录不熔断）；语义若与公式不符走**设计文档变更流程**，不在实现里换公式 |
| D5 | `channel_code` 落地形态 | **通过（双轨）** | P1 上游透传 `wm_om_notice_h.channel_code`（列未就位 → P1 永不命中）+ P2~P5 业务映射表 `s1_channel_mapping`（按 `harness/plans/channel-rules-template.csv` 交付）；全未命中 → `UNKNOWN` + `is_high_gate=false` |
| D6 | TBD-4 单价补录责任 | **通过** | 货值只认 `md_goods.unit_cost_ref`（**M2 不擅自 ALTER `md_goods`**）；`cost_missing_ratio < 5%` 硬门禁；货值熔断与数量熔断**分离**（缺失率 ≥5% 仅阻断货值判定） |

## 3. Q1~Q5 终签

| # | 问题 | 终签 | 结论与执行口径 |
|---|---|---|---|
| Q1 | `WmToDownGoodsServiceImpl:422`/`:439` 是否为 `TRANSFER_OUT` 唯一触发点 | **通过** | 确认为唯一触发点（`modifyAdPick` 执行行 `:422`、`modifyAdPickList` 执行行 `:439`，共用跃迁钩子 `appendDownPickEvents:461-519`）；`T3` 复核路径（`LoadCheckMapper.xml:5-16`，同 SQL 写 `goods_quaok`）**排除**在移位之外，归 `DEDUCT` 路 A |
| Q2 | ③ `ManyReceiptsServiceImpl:215`「回单完成」`om_sta` 字面量白名单 | **带条件通过** | 采用 `M2-om-sta-whitelist-draft.md` **方案 A**：默认拒绝 + 配置化（`md_om_sta_whitelist`），`复核完成` 为白名单首项，DEDUCT 走**路 A**（`复核完成` ≡ 出库确认完成）；**条件**：上游提供 `om_sta` 完整枚举前，白名单只有 `复核完成` 一项，**不得**再增字面量；若上游枚举与 `复核完成` 语义冲突，DEDUCT 降为**只认 `wm_notice_conf` 一路** |
| Q3 | `RELEASE`/`TRANSFER_REVERT` 补埋点还是显式未闭合 | **通过** | **RELEASE 补埋点**（3 条载体已定位：W2 `delMission` / W3 `removeNoticeH` / W4 硬删）；**TRANSFER_REVERT 第一版显式未闭合** + 漂移源进对账登记（缺权威撤销原因、且 W4 硬删不回填 `wm_to_up_goods`），**不得虚构撤销流程** |
| Q4 | `ALLOCATE` 仓内埋点还是只做期初回填与对账 | **通过** | **两者并存**：仓内 W1 `waveGen` 同事务埋点（无需等 S3）+ 仓外 insert 走小时级对账兜底（`wm_om_qm_i (bin_sta IN ('N','I'))` 汇总）；对账兜底为**唯一**覆盖仓外插入的手段 |
| Q5 | 渠道映射验收线分两档 | **通过** | **两档并存**：**≥95%** = 业务交回初版映射表的**准入线**（进影子模式，原型 v3.1 冷启动 Modal 口径）；**≥98% 总准确率 / ≥99% 高门槛识别率** = **TBD-3 从影子切硬预留的退出线**（200 单分层抽检 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档数学同源、不冲突。落点：`M2-outbound-01-channel-mapping-rulesheet.md` §7.1/§7.2、`s1-channel-mapping-acceptance.md` §5.0 |

## 4. 整改项（带条件项与运行态门禁，编号即登记号）

| 编号 | 内容 | 验收口径 | 责任方 | 状态 |
|---|---|---|---|---|
| R1 | 上游提供 `om_sta` 完整枚举表（Q2 条件） | 枚举表 + 各状态是否允许 `DEDUCT` 的书面判定；落 `md_om_sta_whitelist` | 出库/回单业务方 + 上游 ERP | 未就位（Q2 条件未满足） |
| R2 | 渠道映射规则集交付（D5 / Q5 准入线） | 规则集覆盖 ≥80%、抽样一致率 **≥95%**、UNMAPPED ≤10%、标定 ≥20 张 | 业务方（归口责任人） | 未交付 |
| R3 | `md_goods.unit_cost_ref` 补录（D6） | `cost_missing_ratio < 5%` 才能开货值判定 | 商品主数据 / 财务 | 未开始（列不存在） |
| R4 | `wm_om_notice_h.channel_code` 列（D5 P1） | 列存在 + 上游透传可用；未就位前 P1 永不命中 | 上游 ERP | 未就位 |
| R5 | TBD-1 生产窗口样本（14 天只读） | 窗口 2026-11-30→12-14 数据齐 + 回放全绿 | 平台/运维 | 进行中（无数据） |
| R6 | TBD-3 连续 7 天影子 | 每日 22:00 计划任务 `S1-Shadow-Daily-Capture` 连续 7 天 `usable=true` 且零严重漏保护 | 实施 Agent | 1/7 天（首日 22:00 已自动跑通，`Last Result 0`） |

## 5. 实施放行条件（F-039 起的硬约束）

1. **默认开关关闭**：账本写入默认 `s1.ledger.enabled=false`；开关未开时新旧逻辑无差异，可随时回滚。
2. **逐片合入**：按附录 F 顺序「账本 DDL → 7 类操作服务 → 冲销与对账 → PolicyProvider 接入 → 影子回归」，每片单独提交 + 独立证据文件。
3. **对账 0 容忍**：不得为让对账变绿而自动抹平差异（D3）。
4. **不改上游主数据**：`md_goods` 不 ALTER（D6）；`wm_om_notice_h.channel_code` 由上游加（R4）。
5. **`bin_sta` 按表取枚举**：出库/入库同字母异义，任何新代码必须引用分表枚举（D2 附则）。
6. **M3 live 继续禁止**，直到 M2 冻结 + 期初回填 + 三方对账全绿。
7. 影子/回放/对账数据**不得**以 `DEV_FIXTURE` 或合成数据充当退出证据。

## 6. 签署记录

| 项 | 内容 |
|---|---|
| 评审日期 | 2026-11-30 |
| 结论 | **带条件通过**（D1~D6 通过；Q1/Q3/Q4/Q5 通过；Q2 带条件通过，见 R1） |
| 二段结论 | 架构可冻结 = 是；运行态可放行 = 否 |
| 整改项 | R1~R6（见 §4） |
| 签署 | 评审会主任（用户，会话指令 2026-11-30 22:44）；记录人：实施 Agent |
| 生效范围 | 仅放开「按附录 F 拆片实施代码」；不放行运行态（生产库写、M3 live） |
