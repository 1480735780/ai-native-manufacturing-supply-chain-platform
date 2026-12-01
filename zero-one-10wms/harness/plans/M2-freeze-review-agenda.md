# M2 冻结评审议程与材料索引（v0.3，2026-11-30）

> 依据：设计文档 §5 六阶段放行路线（`S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md:351`）——
> M2 正式冻结需要：**独立立项交付底座 B + 独立评审并冻结 §6.6 附录 F + 补 `channel_code`/底座 A/排班技能表 + 跑完 §4.2 全部 TBD-1/3/4**。
> 因此本评审会分成两段结论：**架构可冻结**（材料齐、口径定）与 **运行态可放行**（证据齐）。
>
> **v0.2 变更（2026-11-30）**：评审会已对 **D1~D6 给出裁定**（见 §2「裁定结论」列），D2 的五条路径只读影响面清单已产出
> （`harness/plans/M2-five-path-impact-list.md`）。本次评审的重心由「裁 D1~D6」转为「**签署 D1~D6 + 终签 Q1~Q5 + 确认两段结论**」。
>
> **v0.3 变更（2026-11-30 晚）**：全部 **8 份 M2 材料**（账本 DDL / 对账 SQL / 接口契约 / 状态机 / 冻结清单 /
> 评审议程 / 测试计划 v0.2 / 附录 F 修订稿）口径已对齐 D1~D6，材料内部无残留矛盾；
> 评审会只需**签署裁定 + 终签 Q1~Q5**，不必再逐份改口径。

> **v0.4 变更（2026-11-30 22:44）**：**本评审会已会签完成**——D1~D6 全部「通过」，Q1/Q3/Q4/Q5「通过」，
> **Q2「带条件通过」**（条件 = 上游 `om_sta` 完整枚举，整改项 R1）。二段结论：**架构可冻结 = 是 / 运行态可放行 = 否**。
> 完整记录见 `harness/evidence/M2-freeze-signoff-2026-11-30.md`；签署已回填 `M2-freeze-checklist.md` §「评审签署」。
> 本文件此后仅作会议材料留档，**不再作为待办**。

## 1. 材料索引（全部为草案，未实施）

| # | 材料 | 文件 | 状态 |
|---|---|---|---|
| 1 | 冻结清单（10 组 31 项） | `harness/plans/M2-freeze-checklist.md` | 预审完成（A 4 / B 9 / C 18）；**D1/D3/D4/D5/D6 已回填结论列**，待评审会签署 |
| 2 | 预审报告 + 纠偏记录 | `harness/evidence/M2-freeze-pre-review.md` | 完成（含 2026-11-30 20:20 纠偏第五节） |
| 3 | 附录 F 修订稿 | `harness/plans/M2-appendix-F-revision-draft.md` | 草案（列名按真实库修订；**§四已改为 D1~D6 裁定对照表**，§二 触发点已补源码 file:line，§六 渠道/货值口径） |
| 4 | 账本 DDL（MySQL `zo_wms`） | `harness/plans/M2-ledger-ddl-mysql-draft.sql` | 草案（两表、8 列主键 + `s1_channel_mapping` §4，未入迁移目录） |
| 5 | 对账口径 SQL | `harness/plans/M2-reconciliation-sql-draft.sql` | 草案（RECON_1/2/3 + 守恒自检，已实跑；D3/D4 已回填） |
| 6 | 接口与埋点契约 | `harness/plans/M2-interface-contract-draft.md` | 草案（7 类操作触发点/幂等键/错误码 + §3.1 渠道口径） |
| 7 | 库存账本状态机 | `harness/plans/M2-state-machine-draft.md` | 草案（两桶/四类占用/守恒/熔断解冻 + §3.1 并发锁序） |
| 8 | 测试计划 | `harness/plans/M2-test-plan-draft.md` | 草案（**v0.2**：L1~L5 分层、P-1~P-7 协议用例、**§2.1 裁定专项用例 S-D1/S-D3/S-D4/S-D5/S-D6**、§7.1 承接 Q1~Q5） |
| 9 | 渠道映射承接方案 | `harness/plans/s1-channel-mapping-acceptance.md` | 草案（五级求值、UNKNOWN 兜底、业务前置四项） |
| 10 | 退出证据缺口报告 | `harness/evidence/EVIDENCE-GAP.md` | 已更新（含生产只读账号与窗口结论） |
| 11 | **五条路径只读影响面清单（D2 交付）** | `harness/plans/M2-five-path-impact-list.md` | **完成**（五路径归属 + 源码 file:line + 缺口 + Q1~Q5；**2026-11-30 21:1x 已补入跨栈核查结论；21:4x 已补入 `bin_sta` 分表写死（§2.0）**） |
| 12 | **跨栈写入点核查（2026-11-30 21:1x）** | `harness/evidence/M2-write-point-check-2026-11-30.md` | **完成**（Java 写点 W1~W5 / T1~T5、C++ 栈影响、DB 侧存储过程与触发器、`bin_sta` 与 `om_sta` 语义、对既有 D2 两处结论的更正） |
| 13 | **`om_sta` 白名单草案（Q2 交付物）** | `harness/plans/M2-om-sta-whitelist-draft.md` | 草案（默认拒绝四原则、状态分类表、`md_om_sta_whitelist` 表设计、DEDUCT 两路、3 个衔接方案、待业务回答 4 问） |
| 14 | **写入点断言表 + 机器复核器（21:5x 新增）** | `harness/evidence/M2-write-point-claims.tsv`、`harness/tools/verify_m2_claims.py` | **完成**：29 条 `file:line` 断言；`python harness/tools/verify_m2_claims.py` = **29 PASS / 0 FAIL**（有 FAIL 即 exit 1）。首轮抓出 5 处材料口径漂移并已修正 |

> 已作废：`M2-ledger-ddl-draft-V023.sql`（PG 版）已 stub，仅留 git 历史作纠偏记录。
>
> 新增（2026-11-30 21:5x）：证据页 `M2-write-point-check-2026-11-30.md` §8 起，**全部 `file:line` 断言可机器复核** —— 评审会可直接跑复核器，不必逐行比对源码；`:503` 的表述已精确化为"事件构造链里的 `.action(...)` 行（`builder()` 起于 `:500`）"。

## 2. 待裁定事项（每项需给出「通过/带条件/退回」）

| # | 事项 | 选项/建议 | 缺证据时的影响 | 裁定结论（2026-11-30） |
|---|---|---|---|---|
| D1 | 余额主键与 `pallet_id` 来源 | 8 列主键 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`；`location_code`←`ku_wei_bian_ma`、`pallet_id`←`wm_to_up_goods.bin_id`/`wm_to_down_goods.bin_id_from`/`wm_om_qm_i.tin_id`；锁用 `FOR UPDATE` + `version` | 定错会撞键或错位记账 | **已裁定**：与建议一致。并发三层 = `version` 乐观锁 + 8 列主键 `FOR UPDATE` + §6.1 全局锁序；`ku_wei_bian_ma`=库位、`bin_id`=托盘，二者**不混用**。落位：`M2-ledger-ddl-mysql-draft.sql` 头注、`M2-state-machine-draft.md` §3.1、`M2-freeze-checklist.md` 1.1 |
| D2 | `PUTAWAY`/`ALLOCATE` 触发范围 | `PUTAWAY`=j6 `ToShelvesServiceImpl`→`wm_to_up_goods`；`ALLOCATE`=生成 `wm_om_qm_i(bin_sta IN ('N','I'))`；`batchConfirmTask` 只置 `'Y'` 不重复 ALLOCATE；5 条 COMPLETED 路径逐条裁定 | 定错会把出库确认当入库上架 | **已收敛 + 2026-11-30 21:1x 跨栈核查更正**：五条路径归属已落 `M2-five-path-impact-list.md`（①`WmToDownGoodsServiceImpl:422`/`:439`（跃迁钩子 `:461-519`）=TRANSFER_OUT 侧、②`ReceiptServiceImpl:169`=DEDUCT 落点、③`ManyReceiptsServiceImpl:215`=暂不落、④`LoadCheckServiceImpl:132`=**`DEDUCT` 路 A 锚点**（T3 复核）、⑤`TaskConfirmServiceImpl:141`=不落；`PUTAWAY`=j6 `ToShelvesServiceImpl.batchShelf:257-299`）；**新增**：`ALLOCATE` 仓内写点 W1=`waveGen`（`POST /task-confirm/wave`）、`RELEASE` 载体 W2/W3/W4、仓外插入走小时级对账。既有两处结论**已更正**（证据 `harness/evidence/M2-write-point-check-2026-11-30.md`）。**`bin_sta` 枚举分表写死（21:4x）**：出库 `wm_om_qm_i` `I`=未分波次初值/`N`=已分波次待下架/`Y`=已确认下架，入库 `wm_in_qm_i` `N`=未上架/`I`=上架中/`Y`=已上架，见 `M2-five-path-impact-list.md` §2.0。**Q1~Q5 已于 2026-11-30 22:44 终签（Q2 带条件）** |
| D3 | 对账容忍度 | 建议 RECON_1/3 与守恒绝对差 = 0；RECON_2 语义裁定前只告警不熔断；熔断写 `reconcile_status='DRIFT_FROZEN'`，连续 2 次全 OK 解冻 | 过松会漏账，过紧会频繁熔断 | **已裁定**：基本单位数量 **0 容忍** → 任何非零差异即 `DRIFT_FROZEN` + 人工处置，**不得自动抹平**（禁 `UPDATE ... SET physical_qty=…`）。落位：`M2-reconciliation-sql-draft.sql` 头注 + §四、`M2-interface-contract-draft.md` §4、`M2-state-machine-draft.md` §4 |
| D4 | `chl_shl` 语义 | 保留 §6.6 原公式（`goods_qua × chl_shl = base_goodscount`）为主判定；用「1 箱=12 瓶」的已知规格生产 SKU 判定；dev 实测设计公式 2/6、同单位 6/6 | 定错会全量误报或漏报 | **已裁定**：**保留设计公式为主判定**，不因 dev 样本巧合同剔除换算；同单位比较降为**诊断项**（只记录不熔断）。`chl_shl` 语义若与公式不符须走**设计文档变更流程**，不在实现里换公式。落位：`M2-reconciliation-sql-draft.sql` RECON_2 头注、`M2-freeze-checklist.md` 1.3/6.2 |
| D5 | `channel_code` 落地形态 | 先 CSV 规则集（业务交付）后 M2 落表；未命中 `UNKNOWN` + `unknown_ratio` 监控 | 无映射则 TBD-3 分层抽样框不成立 | **已裁定（双轨）**：**P1** 上游透传 `wm_om_notice_h.channel_code`（该列**当前不存在**，上游改造未就位前 P1 永不命中）+ **P2~P5** 业务映射表 `s1_channel_mapping`（DDL 草案 `M2-ledger-ddl-mysql-draft.sql` §4，规则集 `harness/plans/channel-rules-template.csv`）；全部未命中 → `UNKNOWN` + `is_high_gate=false`。落位：`M2-interface-contract-draft.md` §3.1、`M2-state-machine-draft.md` I-5、`M2-ledger-ddl-mysql-draft.sql` §4 |
| D6 | TBD-4 单价补录责任 | `md_goods` 无货值列；需业务补 `unit_cost_ref` 并给出 `cost_missing_ratio < 5%` 的时限 | 覆盖率门槛无法计算，M2 运行态不能放行 | **已裁定**：货值口径依赖 `md_goods.unit_cost_ref`（上游商品主数据/财务补录，**M2 不擅自 ALTER `md_goods`**）；硬门禁 `cost_missing_ratio < 5%` 才允许进入货值类判定；**货值与数量熔断分离**（缺失率 ≥5% 只阻断货值判定，不触发 `DRIFT_FROZEN`）。落位：`M2-ledger-ddl-mysql-draft.sql` 头注、`M2-interface-contract-draft.md` §1/§4、`M2-freeze-checklist.md` 6.5 |

### 2.1 D2 终签问题（Q1~Q5，2026-11-30 22:44 已签）

| # | 问题 | 备选 | 影响 |
|---|---|---|---|
| Q1 | ① `WmToDownGoodsServiceImpl:422`/`:439` 是否作为 `TRANSFER_OUT` 的**唯一**触发点 | 确认唯一 / 另指定点 | 决定 TRANSFER_OUT 流水落点唯一性；T3 复核路径（`LoadCheckMapper.xml:5-16`，同 SQL 写 `goods_quaok`）须**排除**在移位之外，归 `DEDUCT` 路 A |
| Q2 | ③ `ManyReceiptsServiceImpl:215` 的「回单完成」`om_sta` **字面量白名单**能否给出 | 给出白名单 → `DEDUCT` 双路；给不出 → 只认 `wm_notice_conf` 一路 | 两表语义不同（回单明细行 vs 出库单主表），**不可混记**。草案已出：`harness/plans/M2-om-sta-whitelist-draft.md` —— **默认拒绝 + 配置化**（`md_om_sta_whitelist`），`复核完成`=白名单第 1 项（推荐方案 A）；**上游需提供** `om_sta` 完整枚举表 |
| Q3 | `RELEASE` / `TRANSFER_REVERT` 采用「**补埋点**」还是「**第一版显式未闭合 + 人工对账处置**」 | 二选一 | `RELEASE` **已有 3 条载体**（W2 `delMission` / W3 `removeNoticeH` / W4 硬删）→ 补埋点可闭合；`TRANSFER_REVERT` 载体有（W4）但**缺权威撤销原因**且**不回填 `wm_to_up_goods`**（账面漂移）→ 第一版建议显式未闭合 + 漂移源进对账登记 |
| Q4 | `ALLOCATE` 采用「**仓内同事务埋点 + 仓外小时级对账**」还是「**只做期初回填与对账**」 | 二选一 | 仓内写点 W1 已定位（`waveGen` 置 `bin_sta='N'`）；仓外 insert 由上游完成、仓内无 insert 写点。评审建议「**不强造假入口 + 小时级对账兜底**」与「仓内同事务埋点」**可并存**（仓内部分**无需等 S3**） |

| Q5 | 渠道映射验收线**分两档**（初版导入 vs TBD-3 切硬预留） | 确认「两档并存」/ 只认一档 | **两个数字不冲突**（评审会顺口定）：**≥95%** = 业务交回初版映射表的**准入线**（进影子模式；原型 v3.1 冷启动 Modal 口径），**≥98% / ≥99%** = **TBD-3 从影子切硬预留的退出线**（v2.3-rc1 §4.2，200 单分层抽检 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档**数学同源**。落点：`M2-outbound-01-channel-mapping-rulesheet.md` §7（§7.1 / §7.2）、`s1-channel-mapping-acceptance.md` §5.0；并把 v2.3-rc1 §7 第 3 条的「待同步」改读为两档口径 |

## 3. 证据仪表盘（评审时逐项核）

| 门槛 | 工具 | 当前结论 | 阻塞原因 |
|---|---|---|---|
| TBD-1 | `harness/tools/prod_sampling.py preflight` + `replay_backtest.py` | **NO-GO** | 生产窗口 2026-11-30→12-14 尚无数据；测试环境仅 10 行/1 天 |
| TBD-3 | `harness/tools/shadow_observe.py` + `audit` 端点 | **INSUFFICIENT**（1/7 天） | 影子期第 1 天；渠道映射规则集未交付。**第 2 天样本待 2026-11-30 22:00 计划任务首次自动执行后累积** |
| TBD-4 | 待实施（覆盖率 SQL + 单价） | **未开始** | 账本未建、`md_goods.unit_cost_ref` 缺失（**D6 已裁定：缺失率 `cost_missing_ratio < 5%` 硬门禁；M2 不擅自 ALTER `md_goods`**，需上游商品主数据/财务补录） |
| 7 项协议测试 | `init.sh` + Python 全量 | 5/6/7 已绿（F-034），1~4 待 M2/M3 实施时补 | 需 M2 代码 |

TBD-3 的每日取证已挂 **Windows 计划任务 `S1-Shadow-Daily-Capture`（每天 22:00）**：用 dev 专用只读账号 `s1_shadow_ro` 取令牌 → 写 Redis `s1_shadow_ro:token` → `capture` → `verify`，日志 `harness/data/shadow-observations/daily.log`、索引 `index.json`（同日重跑会更新当天条目与 sha）。**不再使用 admin 账号，也不覆写 `admin:token`**；工具带 dev-only 硬护栏（base URL 主机非回环即拒绝运行）。

## 4. 会前检查（主持人用）

- [ ] 21 天影子窗口要有 ≥ 21 天数据才可能连续 7 天全绿（当前 1 天）；**评审会不能替数据提前开绿灯**；
- [ ] 生产只读账号 `wms_s1_ro` 只读性复核（`SHOW GRANTS` 8 条表级 SELECT）；
- [ ] 已确认 `wm_ops_state_event` 在生产库是否真有 14 天历史（当前测试库无）；
- [ ] 业务方书面交付：映射规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人；
- [ ] 对账 SQL 在评审意见后重新实跑一次并附时间戳。

## 5. 议程（60 分钟）

1. 10 min：预审结论过一遍（31 项 A/B/C，重点看 9 项 B）+ D1~D6 裁定回填确认；
2. 20 min：**签署 D1~D6 裁定** + **终签 Q1~Q5**（Q1 TRANSFER_OUT 触发点唯一性 / Q2 回单完成白名单 / Q3 RELEASE+TRANSFER_REVERT 补埋点与否 / Q4 ALLOCATE 补写与否 / **Q5 渠道验收线分两档：≥95% 初版导入 vs ≥98%/≥99% TBD-3 切硬预留**）；
3. 10 min：证据门槛状态（TBD-1/3/4 + 协议测试），确认「架构冻结」与「运行态放行」分开；
4. 10 min：回滚演练与 `PolicyProvider` 切换方案；
5. 5 min：签署与下一步（F-039 起的实施项登记条件）。

## 6. 会后产出

1. 签署后的 `M2-freeze-checklist.md`（结论列改成评审会判定，附整改项与验收口径）；
2. 冻结结论记录（进 `harness/evidence/`，含「架构可冻结 / 运行态暂不放行」的二段结论）；
3. 若判定「架构可冻结」：登记 F-039 起的 M2 实施项（默认开关关闭、逐片合入）；
4. 若任一 D 项「退回」：列出补齐材料与复评时间，**不登记 M2 实施项**。

## 7. 不变的限制

- M2 业务代码在正式冻结前不落库；
- M3 `live` 继续禁止；
- 影子/回放/对账数据不得以 `DEV_FIXTURE` 或合成数据充当退出证据。

## 8. 会签结果（2026-11-30 22:44）

| 项 | 结论 |
|---|---|
| D1~D6 | 全部**通过**（回填确认，口径见 §2「裁定结论」列） |
| Q1 | **通过**：`WmToDownGoodsServiceImpl:422`/`:439` 为 `TRANSFER_OUT` 唯一触发点；T3 复核路径排除、归 `DEDUCT` 路 A |
| Q2 | **带条件通过**：默认拒绝 + `md_om_sta_whitelist` 配置化，`复核完成` 为白名单首项；条件 = 上游 `om_sta` 完整枚举（整改项 R1），未满足前不得新增字面量 |
| Q3 | **通过**：`RELEASE` 补埋点（W2/W3/W4）；`TRANSFER_REVERT` 第一版显式未闭合 + 漂移进对账登记 |
| Q4 | **通过**：仓内 W1 同事务埋点 + 仓外小时级对账**并存** |
| Q5 | **通过**：两档并存（≥95% 准入线 / ≥98%≥99% TBD-3 退出线） |
| 二段结论 | **架构可冻结 = 是；运行态可放行 = 否**（TBD-1 NO-GO / TBD-3 1/7 天 / TBD-4 未开始） |
| 整改项 | R1~R6（验收口径见 `harness/evidence/M2-freeze-signoff-2026-11-30.md` §4） |
| 下一步 | 登记并开工 **F-039**（M2 第一片：账本 DDL），默认开关关闭、逐片合入 |
