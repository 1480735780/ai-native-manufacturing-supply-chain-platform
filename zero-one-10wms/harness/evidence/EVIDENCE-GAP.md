# 退出证据缺口报告（TBD-1 / TBD-3 / TBD-4）

> 日期：2026-11-30　状态：**BLOCKED（数据不足，需生产只读采样授权）**
> 结论先行：测试环境无法提供任何满足门槛的真实数据；按用户 m09721 的预设条件，升级为**生产只读采样**。本文所有数字均来自当次真实查询与 `harness/tools/replay_backtest.py` 的实际输出，未使用任何合成/装载数据。

## 1. 「卖仓」假设的结论：不成立

| 事实 | 证据 |
|---|---|
| 客户主数据表是 **`md_cus`**（不是 `ba_customer`，后者在 `zo_wms` 中不存在） | `information_schema.TABLES` 查询 |
| `wv_stock.cus_code` 对应 `md_cus.ke_hu_bian_ma`，即**货主客户编码** | `1250`→大成陶瓷有限公司、`710500`→可口可乐饮料有限公司、`X00001`→XXXX-KH有限公司 |
| 6 行在库记录的货主分布 | `1250` 3 行（KW-A-01/A-02/B-01）、`710500` 2 行（KW-A-01/C-01）、`X00001` 1 行（KW-D-01） |
| 计费方式字段 `ke_hu_zhuang_tai` | `1250='02'`（按克计费）、其余 `'10'`（未在 `ba_kehuzhuangtai` 的 01~04 中定义，数据质量问题） |
| 储位归属 `md_bin.suo_shu_ke_hu` | 5 个在用储位全为 **NULL**（货主由库存行带出，不由储位带出）；F-002 补种的两个空储位才是 `C001` |

**结论**：`cus_code` 是货主（客户）编码，不是「下游已售仓」标识；轴四按 `cus_code` 划分货主范围的语义成立，`agent_user_customer_scope` 的过滤口径不需要改。此前「卖仓」的担心可以关闭——真正的问题只是**数据量太小**。

## 2. 测试环境可用性（`zo_wms@192.168.89.128`）

| 数据源 | 实测 | TBD-1 要求 | 结论 |
|---|---|---|---|
| `wm_ops_state_event` | 10 行、仅 2026-11-28 一天；`TEST-OM-*` 2 行 + `PROBE-*` 6 行 + 真实退货单号 2 行 | 跨度 ≥14 天 | 不足 |
| 显式扫描占比 | 5/10 = **0.5000** | ≥0.70 | 不足 |
| 复杂度分桶 | 仅 `NORMAL` 10 行 | 三桶各 ≥100 | 不足 |
| 峰值日 | **0** 天 | ≥2 天 | 不足 |
| 预测/实际时长 | 表里**没有**这两列 | 需要模型回算的预测值 | 缺列即拒绝写入 |
| `wm_om_notice_h` / `wm_om_notice_i` | **0 行** | TBD-3 抽检候选池 | 不足 |
| `wm_notice_conf` | **0 行** | 终态扣减样本 | 不足 |
| 渠道归属 | `ba_platform` 是月台；无「客户→京东/猫超」映射表 | 京东+猫超 ≥40% | 无法计算 |
| `md_goods` | 无货值列（`chl_shl`/`chl_kong_zhi` 是换算率） | TBD-4 货值加权 | 需 M2 提供 `unit_cost_ref` |
| PG `agent_s1_backtest_samples` / `agent_s1_verify_samples` | 0 / 0 行 | — | 空 |
| PG `agent_s1_audit_samples` | 16 行（F-031 的 dev 批次，含 6 单批次） | TBD-3 200 单 + 7 天 | 不足且属 dev 留痕 |

## 3. 回放闸门实测

批次 `harness/data/F036-testenv-ops-20261128`（真实导出，manifest 齐备）：

```
$ python harness/tools/replay_backtest.py --batch harness/data/F036-testenv-ops-20261128
[REJECTED] 第 1 行 entity_id=TEST-OM-003 是探针/dev 数据，整批拒绝
exit=2
```

即使忽略污染标记、强行计算门槛，结果仍是 `INSUFFICIENT`，缺口 6 项：

| 缺口 | 实际 | 门槛 |
|---|---|---|
| 可用样本（预测+实际） | 0 | >0 |
| 观测跨度（天） | 1 | ≥14 |
| 峰值日（天） | 0 | ≥2 |
| 显式扫描占比 | 0.5000 | ≥0.70 |
| SIMPLE / NORMAL / COMPLEX 桶样本 | 0 / 0 / 0 | 各 ≥100 |

即：**闸门按设计工作**，测试环境这批数据连「进入评估」的资格都没有。

## 3.1 生产只读账号与窗口实测（2026-11-30 下午）

用户已授权由工程侧创建生产只读账号，并指定候选窗口「**从现在开始，14 天后为终止日期**」。执行结果：

| 项 | 结果 | 说明 |
|---|---|---|
| 只读账号 | **已创建** `wms_s1_ro`@`%`（`zo_wms@192.168.89.128:3306`） | Tier A：`wm_ops_state_event`；Tier B：`wv_stock`/`wm_to_up_goods`/`wm_to_down_goods`/`md_goods`/`wm_om_qm_i`/`wm_in_qm_i`/`wm_notice_conf`（M2 第 6 组对账取证用）。`SHOW GRANTS` 共 9 行 = 1 条 `GRANT USAGE` + 8 条表级 `SELECT`，**无任何写权限** |
| 凭据存放 | 口令随机生成后写入**用户级环境变量** `WMS_PROD_RO_DB_PASSWORD` 与 gitignored 的 `.runtime_tmp/prod-ro-credentials.txt` | **不入仓库**；仓库内只保留语句模板 `harness/tools/prod_readonly_grants.sql`（`git check-ignore` 验证 `.runtime_tmp/` 被忽略） |
| 窗口 | `2026-11-30` → `2026-12-14` | 用户指定。这是**未来**窗口 |
| 预检（指定窗口） | `preflight` exit 3 → `[READONLY] 直接授权=['SELECT','USAGE']`；`rows=0 spanDays=0 peakDays=0 explicitRatio=0.0` → **`[VERDICT] NO-GO`** | 窗口尚未产生数据，符合预期 |
| 预检（回溯候选窗口） | `2026-11-16`→`2026-11-30` → `rows=10 spanDays=1 peakDays=0 explicitRatio=0.5` → **NO-GO**；更早窗口均 0 行 | 本环境 `wm_ops_state_event` **总量只有 10 行、全部落在 2026-11-28 一天** |

**结论**：只读账号与采集链路已就绪，但**本环境的数据量本身不足以支撑 TBD-1**——不是窗口选错，是 `wm_ops_state_event` 没有历史。
因此 TBD-1 只能等未来 14 天窗口自然积累真实流水后重跑（或在真正有历史的生产库上采样），**不得为凑门槛造数**。

## 4. 需要的输入（状态更新）

| # | 输入 | 状态 | 说明 |
|---|---|---|---|
| 1 | 生产只读账号 | ✅ **已就绪** | `wms_s1_ro`，仅 8 张表 SELECT；口令在环境变量/本地 gitignored 文件，**不入库** |
| 2 | 采样窗口 | ✅ **已定** | `2026-11-30` → `2026-12-14`（今天起 14 天）；预检 NO-GO（尚无数据），到期后重跑 |
| 3 | 客户→渠道映射 | ⏳ **业务前置门禁** | 方案已出（`harness/plans/s1-channel-mapping-acceptance.md`）：四级优先级规则表 + UNKNOWN Fail-Safe；**规则内容**由业务交付（初始规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人），未交付前 TBD-3 抽样框不成立 |
| 4 | TBD-4 货值 | ⏳ 待 M2 冻结 | `unit_cost_ref` 属 M2 范围，当前不采 |

## 5. 拿到授权后的执行顺序

| 步骤 | 动作 | 产出 |
|---|---|---|
| P1 | `harness/tools/extract_ops_batch.py` 按窗口只读导出 → 脱敏 → manifest | `harness/data/<batch>/` |
| P2 | 离线模型回算 `predicted_duration_sec` 回填批次 | 补齐列 |
| P3 | `replay_backtest.py --batch` 校验 → `--write --dsn` 写入 | 回测样本表 |
| P4 | `GET /agent/s1/backtest/exit-evidence?warehouse=W01` | TBD-1 `OK` 或逐项缺口 |
| P5 | 测试环境连续 7 天 `axis4_expiry=dry_run` 影子 + 每日 rollup 抽检，累计 200 单 | TBD-3 结论 |
| P6 | 汇总更新 `F-031` / `F-035` 与 M1b 退出结论 | 证据更新 |

## 6. 不变的限制

- M2（库存账本）仍冻结，TBD-4 无法完成；
- M3 live 未放行；
- 在 P4/P5 产出前，TBD-1/TBD-3 一律记 `INSUFFICIENT`，不得用 dev 数字、不得用 `DEV_FIXTURE` 充数。
