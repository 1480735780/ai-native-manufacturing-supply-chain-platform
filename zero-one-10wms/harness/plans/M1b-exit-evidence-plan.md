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
- **只读账号：已创建（2026-11-30）** `wms_s1_ro`@`%`（`zo_wms@192.168.89.128:3306`），Tier A `wm_ops_state_event` + Tier B 六张对账取证表，`SHOW GRANTS` 仅 `USAGE` + 8 条表级 `SELECT`。口令存**用户级环境变量** `WMS_PROD_RO_DB_PASSWORD` 与 gitignored 的 `.runtime_tmp/prod-ro-credentials.txt`，**不入仓库**；仓库内只留 `harness/tools/prod_readonly_grants.sql` 语句模板。
- **采样窗口：已定** `2026-11-30` → `2026-12-14`（用户指定「从现在开始，14 天后终止」）。预检 `NO-GO`（窗口尚无数据）；到期后重跑 `preflight` 再决定是否 `extract`。
- 禁止：任何 `INSERT/UPDATE/DELETE`；禁止导出客户名称、联系人、价格等敏感列；禁止把原始行提交进仓库。
- 仍待业务提供：**渠道映射规则集与渠道口径确认书**（见 §6 与 `harness/plans/s1-channel-mapping-acceptance.md`）。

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
   - **口径澄清（写死）**：「京东/猫超 ≥ 40%」**不是**仓库自然业务占比，而是 200 单人工抽检时的**分层过采样配比**——保证高门槛（京东+猫超）样本 **≥80 单**（=⌈200×40%⌉），否则「识别率 ≥99%」在小样本下没有统计意义。
   - **小样本兜底条款**：若某仓统计窗口内高门槛真实订单总数 **<80 单**，改为 ①高门槛 **100% 全量复核**、②剩余名额由**中/低门槛及 UNKNOWN 补足**到 200 单、③或**拉长抽样窗口**直到高门槛 ≥80；三选一，**必须在证据里注明用了哪一种**。兜底只放宽抽样，**不放宽识别率门槛**（99% 仍按实际样本算）。
   - **允许错判数**（高门槛识别率 ≥99%）：80 单→**0** 个；100 单→1 个；150 单→1 个；200 单→2 个。这就是「≥80 单」本身即精度约束的原因。
   - **UNKNOWN 处置**：计入 200 单额度，但**不进高门槛识别率**的分子分母；影子期统计 `unknown_ratio`（建议 ≤10%，阈值待业务确认）；**硬预留期禁止 UNKNOWN 跨池消耗高门槛预留库存**。
4. TBD-4：M2 冻结后接入 `unit_cost_ref` 再计算，当前 `UNMEASURED`。

## 4. 里程碑与依赖

| 阶段 | 内容 | 前置 | 预计 | 状态（2026-11-30） |
|---|---|---|---|---|
| P0 | 生产只读授权 + 窗口确认 + 渠道映射来源 | 用户审批 | 待定 | 🟡 账号 ✅、窗口 ✅（2026-11-30→12-14）、**渠道映射 ⏳ 业务交付** |
| P1 | 采集 + 脱敏 + manifest 校验 | P0 | 1 天 | 待窗口到期 |
| P2 | 回放 TBD-1 → 评估器 `OK` | P1 | 1 天 | 待 P1 |
| P3 | TBD-3 抽检 200 单 + 7 天影子 | P1（可与 P2 并行） | 7 天 | 待 P1 + 渠道规则集 |
| P4 | 三项证据汇总，更新 F-031/F-035 与 M1b 退出结论 | P2 + P3 | 0.5 天 | 待 P2+P3 |

**P0 的一个硬事实**：本环境 `wm_ops_state_event` 只有 10 行、全部落在 2026-11-28 一天，
回溯任何 14 天窗口都是 `spanDays=1` → `NO-GO`。因此 P1 最早只能在窗口自然积累真实流水后执行；
若届时仍不足，只能换到真正有历史的生产库采样，**不得调低门槛、不得造数**。

## 5. 风险

- 生产 `start_source` 可能仍以 `INFERRED_ASSIGN`/`NA` 为主，显式扫描 70% 未必达成 → 需与现场确认扫码改造进度，否则 TBD-1 无法通过，只能记 `blocked`（不得调低门槛）。
- 渠道映射若无系统表，只能由业务方给出规则集（需签字），否则 TBD-3 的抽样框不成立 → 见 §6。
- 上游 `wm_om_notice_h` **当前没有 `channel_code` 列**，最高优先级规则 P1 需上游新增/透传，应独立立项；在该列就位前规则表只能依赖 P2~P4。
- 7 天影子期间任何 `degraded`/数据源中断都会打断连续性，需预留重跑窗口。
- 小样本兜底一旦启用，高门槛识别率的分母变小（可能仅 80 单甚至更少），错判容忍度随之收紧到 0~1 个，需在评审时说明该风险。

## 6. 渠道映射承接（详见 `harness/plans/s1-channel-mapping-acceptance.md`）

- **业务交付（门禁）**：初始映射规则集 CSV（覆盖 ≥80%、一致率 ≥95%、UNKNOWN ≤10%）、≥20 张标定单据、渠道口径确认书、归口责任人与变更流程。
- **工程承接**：纯函数求值器 `evaluate_channel(order, rules) -> (channel, source, rule_id)`；规则表结构先冻结（CSV）后随 M2 落库；抽样框生成器；`unknown_ratio` 等四项影子期指标；判定留痕进批次 `attributes`。
- **求值优先级**：`ORDER_CHANNEL`（单据自带渠道）→ `OWNER_THIRD`（`cus_code`+`ocus_code`）→ `OWNER_CLASS_ORDER`（`cus_code`+`pi_class`+`order_type_code`）→ `OWNER_ONLY`（仅 `cus_code`，限单渠道专仓）→ 未命中 `UNKNOWN`（Fail-Safe，禁止静默归入低门槛）。
- **不是一对一**：同一货主多渠道是常态，渠道必须挂在订单/单据级规则上，不能挂在 `md_cus` 货主上。

## 7. 工程待实施项（本轮只出方案，未实施）

| # | 差距 | 现状 | 归属 |
|---|---|---|---|
| 1 | 渠道求值 | `app/s1/audit.py` 的 `channel_of(cus_code, mapping)` 是一对一 dict 查表（`WMS_AGENT_S1_AUDIT_CHANNEL_MAP`，仅够 dev 冒烟） | M1b 证据片 |
| 2 | 规则存储 | 环境变量 JSON dict，无生效区间与审计 | 结构 M1b 冻结、落库 M2 |
| 3 | 小样本兜底 | `stratified_sample` 在高门槛池 <⌈target×0.40⌉ 时直接 `AuditError` 拒绝 | M1b 证据片（改为「高门槛 100% + 其余补足 / 拉长窗口」并留痕） |
| 4 | UNKNOWN 留痕 | 候选只带 `channel` | M1b 证据片（追加 `channel_source`/`rule_id`/`matched_at`） |
| 5 | 未知率报表 | 无 | M1b 证据片（进每日 rollup） |
