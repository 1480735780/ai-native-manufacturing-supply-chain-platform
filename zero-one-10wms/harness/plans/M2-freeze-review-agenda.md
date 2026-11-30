# M2 冻结评审议程与材料索引（v0.1，2026-11-30）

> 依据：设计文档 §5 六阶段放行路线（`S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md:351`）——
> M2 正式冻结需要：**独立立项交付底座 B + 独立评审并冻结 §6.6 附录 F + 补 `channel_code`/底座 A/排班技能表 + 跑完 §4.2 全部 TBD-1/3/4**。
> 因此本评审会分成两段结论：**架构可冻结**（材料齐、口径定）与 **运行态可放行**（证据齐）。

## 1. 材料索引（全部为草案，未实施）

| # | 材料 | 文件 | 状态 |
|---|---|---|---|
| 1 | 冻结清单（10 组 31 项） | `harness/plans/M2-freeze-checklist.md` | 预审完成（A 4 / B 9 / C 18），待评审会最终判定 |
| 2 | 预审报告 + 纠偏记录 | `harness/evidence/M2-freeze-pre-review.md` | 完成（含 2026-11-30 20:20 纠偏第五节） |
| 3 | 附录 F 修订稿 | `harness/plans/M2-appendix-F-revision-draft.md` | 草案（列名按真实库修订） |
| 4 | 账本 DDL（MySQL `zo_wms`） | `harness/plans/M2-ledger-ddl-mysql-draft.sql` | 草案（两表、8 列主键，未入迁移目录） |
| 5 | 对账口径 SQL | `harness/plans/M2-reconciliation-sql-draft.sql` | 草案（RECON_1/2/3 + 守恒自检，已实跑） |
| 6 | 接口与埋点契约 | `harness/plans/M2-interface-contract-draft.md` | 草案（7 类操作触发点/幂等键/错误码） |
| 7 | 库存账本状态机 | `harness/plans/M2-state-machine-draft.md` | 草案（两桶/四类占用/守恒/熔断解冻） |
| 8 | 测试计划 | `harness/plans/M2-test-plan-draft.md` | 草案（L1~L5 分层、P-1~P-5 协议用例、数据门槛） |
| 9 | 渠道映射承接方案 | `harness/plans/s1-channel-mapping-acceptance.md` | 草案（五级求值、UNKNOWN 兜底、业务前置四项） |
| 10 | 退出证据缺口报告 | `harness/evidence/EVIDENCE-GAP.md` | 已更新（含生产只读账号与窗口结论） |

> 已作废：`M2-ledger-ddl-draft-V023.sql`（PG 版）已 stub，仅留 git 历史作纠偏记录。

## 2. 待裁定事项（每项需给出「通过/带条件/退回」）

| # | 事项 | 选项/建议 | 缺证据时的影响 |
|---|---|---|---|
| D1 | 余额主键与 `pallet_id` 来源 | 8 列主键 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`；`location_code`←`ku_wei_bian_ma`、`pallet_id`←`wm_to_up_goods.bin_id`/`wm_to_down_goods.bin_id_from`/`wm_om_qm_i.tin_id`；锁用 `FOR UPDATE` + `version` | 定错会撞键或错位记账 |
| D2 | `PUTAWAY`/`ALLOCATE` 触发范围 | `PUTAWAY`=j6 `ToShelvesServiceImpl`→`wm_to_up_goods`；`ALLOCATE`=生成 `wm_om_qm_i(bin_sta IN ('N','I'))`；`batchConfirmTask` 只置 `'Y'` 不重复 ALLOCATE；5 条 COMPLETED 路径逐条裁定 | 定错会把出库确认当入库上架 |
| D3 | 对账容忍度 | 建议 RECON_1/3 与守恒绝对差 = 0；RECON_2 语义裁定前只告警不熔断；熔断写 `reconcile_status='DRIFT_FROZEN'`，连续 2 次全 OK 解冻 | 过松会漏账，过紧会频繁熔断 |
| D4 | `chl_shl` 语义 | 保留 §6.6 原公式（`goods_qua × chl_shl = base_goodscount`）为主判定；用「1 箱=12 瓶」的已知规格生产 SKU 判定；dev 实测设计公式 2/6、同单位 6/6 | 定错会全量误报或漏报 |
| D5 | `channel_code` 落地形态 | 先 CSV 规则集（业务交付）后 M2 落表；未命中 `UNKNOWN` + `unknown_ratio` 监控 | 无映射则 TBD-3 分层抽样框不成立 |
| D6 | TBD-4 单价补录责任 | `md_goods` 无货值列；需业务补 `unit_cost_ref` 并给出 `cost_missing_ratio < 5%` 的时限 | 覆盖率门槛无法计算，M2 运行态不能放行 |

## 3. 证据仪表盘（评审时逐项核）

| 门槛 | 工具 | 当前结论 | 阻塞原因 |
|---|---|---|---|
| TBD-1 | `harness/tools/prod_sampling.py preflight` + `replay_backtest.py` | **NO-GO** | 生产窗口 2026-11-30→12-14 尚无数据；测试环境仅 10 行/1 天 |
| TBD-3 | `harness/tools/shadow_observe.py` + `audit` 端点 | **INSUFFICIENT**（1/7 天） | 影子期第 1 天；渠道映射规则集未交付 |
| TBD-4 | 待实施（覆盖率 SQL + 单价） | **未开始** | 账本未建、`unit_cost_ref` 缺失 |
| 7 项协议测试 | `init.sh` + Python 全量 | 5/6/7 已绿（F-034），1~4 待 M2/M3 实施时补 | 需 M2 代码 |

TBD-3 的每日取证已挂 **Windows 计划任务 `S1-Shadow-Daily-Capture`（每天 22:00）**：刷新管理员令牌 → 写 Redis `admin:token` → `capture` → `verify`，日志 `harness/data/shadow-observations/daily.log`、索引 `index.json`（同日重跑会更新当天条目与 sha）。

## 4. 会前检查（主持人用）

- [ ] 21 天影子窗口要有 ≥ 21 天数据才可能连续 7 天全绿（当前 1 天）；**评审会不能替数据提前开绿灯**；
- [ ] 生产只读账号 `wms_s1_ro` 只读性复核（`SHOW GRANTS` 8 条表级 SELECT）；
- [ ] 已确认 `wm_ops_state_event` 在生产库是否真有 14 天历史（当前测试库无）；
- [ ] 业务方书面交付：映射规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人；
- [ ] 对账 SQL 在评审意见后重新实跑一次并附时间戳。

## 5. 议程（60 分钟）

1. 10 min：预审结论过一遍（31 项 A/B/C，重点看 9 项 B）；
2. 25 min：D1~D6 逐项裁定，记录「通过/带条件/退回」与整改项；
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
