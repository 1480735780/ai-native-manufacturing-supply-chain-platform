# M1b 退出证据采集方案（TBD-1 / TBD-3 / TBD-4）

> 用户口径（2026-11-30）：**测试环境补录优先**，但只允许「脱敏真实业务数据回放」或「测试仓真实作业流」；**禁止 `DEV_FIXTURE` / 合成数据充当退出证据**。若无法满足「京东+猫超 ≥ 40%」或「显式扫描 ≥ 70%」，升级为**生产只读采样**。
> 本文记录实测可用性、结论与采集协议；不含任何数据文件（数据按批次落 `harness/data/` 并附 manifest）。

## 1. 测试环境实测（2026-11-30，库 `zo_wms@192.168.89.128`）

| 数据源 | 实测 | 能否支撑 TBD-1（14 天） | 能否支撑 TBD-3（200 单 + 7 天影子） |
|---|---|---|---|
| `wm_ops_state_event` | **10 行、仅 2026-11-28 一天**；`complexity_bucket` 全 `NORMAL`；`start_source` = EXPLICIT_SCAN 5 / INFERRED_ASSIGN 1 / NA 4（**50%**）；`is_peak_day` 全 0；`entity_id` 多为 `PROBE-*`（探针痕迹） | 否：跨度 1/14 天、显式 50%/70%、仅 1 个复杂度桶、每桶 10/100、峰值日 0/2 | 否 |
| `wm_to_down_goods` | 46 行，2026-11-15 ~ 11-21（7 天，日均 6~8 行） | 否：只有下架记录、无 `start_source`/复杂度，且 7 天 < 14 天 | 否（无卡型/档位） |
| `wm_to_up_goods` | 13 行，2026-11-17 ~ 11-23（7 天） | 否：同上 | 否 |
| `wm_om_notice_h` / `wm_om_notice_i` | **0 行** | 否（订单主表为空，回测/抽检的真实业务载体不存在） | 否 |
| `wm_notice_conf` | 0 行 | 否（`DEDUCT` 终态样本为零） | 否 |
| `md_goods` | 有 `chl_shl`/`chl_kong_zhi`，**无货值列** | — | TBD-4 货值加权缺 `unit_cost_ref`（属 M2 范围） |
| 渠道归属 | `ba_platform` 是月台（PT01/PT02/PT03），非销售渠道；**无「客户 → 京东/猫超」映射表** | — | 否：`京东+猫超 ≥ 40%` 在测试环境无数据源 |
| `agent_s1_backtest_samples`（PG） | 0 行 | 否 | — |
| `agent_s1_verify_samples`（PG） | 0 行 | — | 否（对照组样本为零，`net_heal_rate` 只能 `INSUFFICIENT_CONTROL`） |
| `agent_s1_audit_samples`（PG） | 16 行，来自 F-031 的 2 个 dev 批次（含 6 单批次），**属 dev 抽样留痕，不作退出证据** | — | 否（0 天有效影子，且候选本身是 dev 数据） |

## 2. 结论（按用户规则执行）

1. **测试环境不满足 TBD-1 与 TBD-3 的任一硬门槛**：无 14 天历史、无订单主表数据、无渠道映射、显式扫描仅 50%、复杂度只有 NORMAL 一桶、峰值日 0。继续在测试环境补录只能靠造数，违反「禁止合成数据充当退出证据」。
2. 因此按用户预设的升级条件，**申请生产只读采样**（只读账号 + 限定表 + 14 天窗口 + 脱敏），TBD-3 的 7 天影子则在测试环境用**真实回放流**连续跑。
3. 在拿到生产只读权限前，三项证据维持 `INSUFFICIENT`，不得改写结论、不得用 dev 数字充数。

## 3. 生产只读采样协议（待授权）

### 3.1 授权与边界
- 需要：只读账号（`SELECT` only，建议独立 replica 或从库）、库名、14 天窗口起止日期、可用的渠道映射来源（客户编码 → 京东/猫超/其它）。
- 禁止：任何 `INSERT/UPDATE/DELETE`；禁止导出客户名称、联系人、价格等敏感列；禁止把原始行提交进仓库。

### 3.2 采集范围（最小集）
| 用途 | 表 | 列（脱敏后） | 窗口 |
|---|---|---|---|
| TBD-1 回测 | `wm_ops_state_event` | `entity_type, stage, attempt_seq, complexity_bucket, is_peak_day, start_source, occurred_at, shift_code, team_code`（`entity_id`/`biz_key_raw` 哈希） | 14 天 |
| TBD-1 实际时长 | `wm_to_down_goods` / `wm_to_up_goods` | `create_date, update_date, ku_wei_bian_ma, bin_id, base_goodscount`（客户码保留 code，名称丢弃） | 14 天 |
| TBD-3 抽检候选 | `wm_om_notice_h` / `wm_om_notice_i` + 效期视图 | `cus_code, goods_id, goods_pro_data, dqr, base_goodscount` | 采样日 |
| TBD-4 货值（若 M2 已定稿） | `md_goods` | `unit_cost_ref`（M2 提供） | 快照 |

### 3.3 脱敏规则
- `entity_id` / `biz_key_raw` / `operator_id`：`sha256(salt + 原值)[:16]`，salt 存本地不入库。
- 客户：保留 `cus_code`（用于渠道映射），丢弃 `cus_name`/联系人/地址。
- 价格/金额：TBD-1/3 一律不采；TBD-4 只采 M2 冻结后的 `unit_cost_ref`。
- 输出：`harness/data/<batch>/raw.csv` + `manifest.json`。

### 3.4 Provenance manifest（每批必填）
`batch_id`、抽取 SQL 的 sha256、源库/账号（脱敏）、时间窗、行数、列清单、脱敏脚本版本与 sha256、`raw.csv` 的 sha256、采集人、采集时间、审批单号。
回放脚本读取 manifest 并校验：**出现 `PROBE`/`TEST-`/`F030-SEED`/`F002-FIX`/`DEV_` 前缀或 manifest 缺失即整批拒绝**，并记 `EXCLUDED_NON_PRODUCTION`。

### 3.5 回放与评估
1. `harness/tools/replay_backtest.py`：把脱敏事件换算为 `agent_s1_backtest_samples`（predicted 由轴一模型按当时快照参数回算，`start_source` 原样保留），写 `agent_s1_backtest_samples` 之前先做三道校验：跨度、显式扫描比、三桶样本数；不满足即拒绝写入并输出缺口报告。
2. 跑 F-035 `GET /agent/s1/backtest/exit-evidence` → 期望 `OK`；若 `INSUFFICIENT` 按缺口报告补采。
3. TBD-3：用同一批回放流在测试环境连续跑 **7 天** `axis4_expiry=dry_run` 影子（`S1TickScheduler` 300s 节拍，`degraded` 自动滞回生效），每日跑一次 `rollup` 生成抽检批次，累计 200 单；`GET /audit/shadow-window` 必须连续 7 天且 `severeMiss=0`。
4. TBD-4：M2 冻结后接入 `unit_cost_ref` 再计算，当前 `UNMEASURED`。

## 4. 里程碑与依赖

| 阶段 | 内容 | 前置 | 预计 |
|---|---|---|---|
| P0 | 生产只读授权 + 窗口确认 + 渠道映射来源 | 用户审批 | 待定 |
| P1 | 采集 + 脱敏 + manifest 校验 | P0 | 1 天 |
| P2 | 回放 TBD-1 → 评估器 `OK` | P1 | 1 天 |
| P3 | TBD-3 抽检 200 单 + 7 天影子 | P1（可与 P2 并行） | 7 天 |
| P4 | 三项证据汇总，更新 F-031/F-035 与 M1b 退出结论 | P2 + P3 | 0.5 天 |

## 5. 风险

- 生产 `start_source` 可能仍以 `INFERRED_ASSIGN`/`NA` 为主，显式扫描 70% 未必达成 → 需与现场确认扫码改造进度，否则 TBD-1 无法通过，只能记 `blocked`（不得调低门槛）。
- 渠道映射若无系统表，只能由业务方给出客户编码→渠道清单（需签字），否则 `京东+猫超 ≥ 40%` 不可计算。
- 7 天影子期间任何 `degraded`/数据源中断都会打断连续性，需预留重跑窗口。
