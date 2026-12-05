# S2 → live 解冻验收单（四道闸门，按序不可跳）

> 用途：把「S2 什么时候能放开 live」变成一张能逐条打勾的单子，每条都有**命令**和**期望输出**，不靠记忆与口头结论。
> 关联：`harness/plans/s2-open-signoffs.md`（B 区会签）、`harness/plans/M2-data-source-remediation-tracking.md`（数据源台账）、`harness/plans/s2-acceptance-write-contract.md`（写入契约）、PRD v1.1 §12–§13。
> 快照日期：2026-12-05（网络中断，运行时命令均未能复跑，状态取自文档与既有证据）

---

## 0. 结论先说

四道闸门**有严格顺序**，前一道没过，后一道的结论都不可信：

| 闸门 | 内容 | 当前状态 |
|---|---|---|
| G1 | 会签：B1 数值 / B3 外部配置 / B4（M2 账本 + 两列） | 🔴 未签 |
| G2 | 数据源落地：两列补齐、账本表进真库、PG 服务库就绪 | 🔴 未闭环（两列缺、账本表缺、服务库可连） |
| G3 | Java 侧 S2 写端点接 `doAccept`（V026） | 🔴 未开工 |
| G4 | 灰度与 live 判据：影子 4 周 + 真实数据反事实对照 + 7 项指标 | 🔴 未开始计时 |

**为什么不能跳**：G3 写不进去是显性失败（可以修）；G1/G2 没做却「假装能跑」，系统会把缺列当 `UNKNOWN`、把无知价当 0，**不报错**——这是 M2 台账里写明的「本阶段最大的误判风险」。G4 不做就 live，等于拿合成数据证明 Agent 有增益。

---

## G1 会签（业务 + 上游，本仓只提供材料）

### G1-1 B1：`s2_policy.yaml` 的数值

- [ ] 温层阈值（常温/冷藏/冷冻的边界温度）书面确认
- [ ] 各渠道 `P_c`（可售阈值）与 `m`（安全边际）确认
- [ ] 各渠道周转天数 `turnoverDays` 确认

**落点**：`wms-agent/config/s2_policy.yaml`（当前 `status: draft`）；签完把 `status` 改成签发值并记录日期与签署人。
**判据**：`python -m pytest wms-agent/tests/test_s2_policy.py -q` 全绿，且 `s2_policy.yaml` 的 `signoff` 字段不再是「待业务签署」。

### G1-2 B3：`B-00 ~ B-07` 的外部配置

- [ ] 8 个规则格的**外部数值**（非判定逻辑；逻辑已由 PRD §7.1–7.2 冻结并实现）确认
- [ ] 确认「未配置时行为」= `B-04 POLICY_MISSING_MANUAL`（转人工，不猜）

**判据**：`wms-agent/tests/test_s2_acceptance_engine.py` 与 `harness/tools/` 下预算/准入用例全绿；抽查一次真实决策，`rule_cell_code` 落在 `B-00~B-07` 且与人工判定一致。

### G1-3 B4：M2 账本终签 + 两列

- [ ] M2 账本 Q1~Q4 会签（含 `decision_status` 八态与 outbox 同事务要求）
- [ ] 明确「两列未落地期间是否允许 live」——本仓建议：**不允许**（见 G2）

**判据**：`harness/plans/s1-open-signoffs.md` A5 与 `s2-open-signoffs.md` B4 的「状态」列改为已签，并写明日期与签署人。

---

## G2 数据源落地（外部执行，本仓已交付验收工具）

> 本仓只交迁移脚本与门禁，**没有执行入口**（`s1_deploy_checklist.py` 的设计前提）。以下命令在 `zero-one-10wms/` 下执行。

### G2-1 `wm_om_notice_h.channel_code`

- [ ] 列已建（`VARCHAR(32) NULL`）
- [ ] 上游回填，生产抽样非空率 ≥ 95%
- [ ] 值域与 `s1_channel_mapping.channel_code` 一致

**判据**：

```powershell
python harness\tools\channel_mapping_gate.py
# 期望：upstream.r4.channel_code 由 BLOCKED → PASS，退出码 0
```

**不得做的事**：用 `store_code`/`om_plat_no` 猜渠道。猜错会让渠道规则命中错误渠道，且只在生产暴露。

### G2-2 `md_goods.unit_cost_ref`

- [ ] 列已建（`DECIMAL(18,6) NULL`，建议 `CHECK (>= 0)`）
- [ ] 主数据给初始值，非空率 100%
- [ ] 无负值

**判据**：

```powershell
python harness\tools\s1_a5_value_column_gate.py
# 期望：结论 PASS，退出码 0；当前是 BLOCKED（列不存在）
```

**过渡观察**：`--min-fill 0.95` 可看过半程状态，但**非 100% 时冻结判定不得引用该列**。

### G2-3 账本表进真库（R7）

- [ ] `s1_stock_lot_balance`、`s1_stock_reservation_ledger`、幂等/执行表在 `zo_wms` 真实存在
- [ ] 5 个 `migrate_s1_*.sql` 全部执行成功

**判据**：

```powershell
python harness\tools\s1_deploy_checklist.py      # 待执行清单应为空
python harness\tools\smoke_m2_ddl.py             # 一次性 schema 内 3 张表结构断言全绿
```

### G2-4 PG 服务库（R8）

- [ ] 服务 DSN 指向的库存在，且 `V001~V027` 全部就绪

**判据**：

```powershell
python harness\tools\s1_pg_schema_preflight.py   # 期望 READY
./init.sh --s1-gates                             # S1_GATES_STRICT=1 时只报告项也判失败
```

### G2-5 渠道映射装载

- [ ] `s1_channel_mapping` 迁移执行
- [ ] 规则集回收并装载（一致率 ≥ 95%、`UNMAPPED` ≤ 10%）

**判据**：`channel_mapping_gate.py` 的装载三项全部 PASS。

---

## G3 Java 侧 S2 写端点（V026，本仓开发）

### G3-1 端点与事务边界

- [ ] `POST /s2/acceptance/{...}/decision`（或等价）落 `wm_s2_acceptance_record`
- [ ] 与 `s2_conflict_outbox` **同事务**；连接用 `DataSourceUtils`，**禁止 try-with-resources**
- [ ] 幂等：同 `idempotency_key` 同内容 → 200 重放；内容不同 → 409（现状是撞键一律 409，见契约 §4）

### G3-2 列级完整性（按 F-139 契约）

- [ ] A 类 13 列由调用方写入；B 类 12 列由决策引擎写入；C 类 3 列走 DB 默认；D 类 15 列**显式占位**
- [ ] `decision_status` 初值按 `zone_result` 推导（`AcceptanceStateGate`），不得一律留 `OPEN`
- [ ] 插入后回读，断言 15 个占位列不是 NULL

**判据**：F-139 §7 列的 **6 条真库 IT** 全绿（临时 schema，用完即 DROP）。

### G3-3 失败即响

- [ ] 表缺失 → 503（不得静默降级）
- [ ] 行锁超时/死锁 → 409 且错误码可区分
- [ ] 否决（`vetoed_flag=1`）在锁内硬阻断，返回 `ACCEPTANCE_VETOED`

**判据**：`mvn -o -pl wms-j6-stockln -am test '-Dtest=S2*IT' -DskipTests=false` 全绿，含新增的 6 条。

---

## G4 灰度与 live 判据（PRD §12–§13）

### G4-1 影子期（≥ 4 周）

- [ ] 每天至少一次 tick，且 28 个自然日**无断裂**
- [ ] 期间不断流、不手工补数

**判据**：

```sql
SELECT COUNT(DISTINCT DATE(created_at)) AS days,
       MIN(DATE(created_at)) AS first_day,
       MAX(DATE(created_at)) AS last_day
FROM agent_s1_tick_runs;
-- 期望 days >= 28 且 last_day - first_day >= 27
```

**当前**：未满（12-05 时点不足 7 天，且网络已断无法复跑）。

### G4-2 反事实对照（真实数据）

- [ ] 同一灰区同时记录「规则兜底方案」与「Agent 方案」
- [ ] 采纳差异 + 事后履约差异**在真实数据上**显著

**判据**：`harness/tools/shadow_daily.py` / `shadow_observe.py` 产出的对照报告；合成数据结论**不得**作为 live 依据（PRD §12.2 第 3 条）。

### G4-3 七项指标达标

| # | 指标 | 判据 |
|---|---|---|
| 1 | 规则直通率 | 按场景×日类型建基线，只做漂移告警 |
| 2 | 异常唤醒率 | 与 1 耦合展示，不设考核线 |
| 3 | 建议采纳率（三分） | 原样+修改+驳回=100%，分母剔除 `EXPIRED`/`STALE` |
| 4 | Agent 增益 | 唯一 live 依据 |
| 5 | 决策时延 | `T_proposal` P95：B ≤ 10s、C ≤ 8s |
| 6 | 成本与 ROI | 周趋势 |
| 7 | 降级覆盖 | 兜底可用、无重大失控 |

### G4-4 退出条件

- [ ] 明确「连续 N 周无显著增益 → 该场景降级为纯规则」的 N（PRD 写「N 周」，未定值，需业务拍）

---

## 附：本轮已交付的支撑材料

| 材料 | 路径 |
|---|---|
| 写入契约（47 列归属/状态机/幂等/错误码） | `harness/plans/s2-acceptance-write-contract.md` |
| 上游补列请求书（两列的类型/来源/验收/回滚） | `harness/plans/s2-b4-a5-upstream-request.md` |
| 货值口径门禁 | `harness/tools/s1_a5_value_column_gate.py` |
| 渠道映射门禁 | `harness/tools/channel_mapping_gate.py` |
| 迁移待执行清单 | `harness/tools/s1_deploy_checklist.py` |
| PG 服务库预检 | `harness/tools/s1_pg_schema_preflight.py` |
| 账本 DDL 冒烟 | `harness/tools/smoke_m2_ddl.py` |
