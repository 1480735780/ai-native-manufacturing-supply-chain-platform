# S2 → live 解冻验收单（四道闸门，按序不可跳）

> 用途：把「S2 什么时候能放开 live」变成一张能逐条打勾的单子，每条都有**命令**和**期望输出**，不靠记忆与口头结论。
> 关联：`harness/plans/s2-open-signoffs.md`（B 区会签）、`harness/plans/M2-data-source-remediation-tracking.md`（数据源台账）、`harness/plans/s2-acceptance-write-contract.md`（写入契约）、PRD v1.1 §12–§13。
> 快照日期：2026-12-05 晚（虚拟机在线：G2 五个判据命令与 G4-1 的判据 SQL 均已实跑，结果就地记在各条下方；G1 未变，G3 记数据层进度）

---

## 0. 结论先说

四道闸门**有严格顺序**，前一道没过，后一道的结论都不可信：

| 闸门 | 内容 | 当前状态 |
|---|---|---|
| G1 | 会签：B1 数值 / B3 外部配置 / B4（M2 账本 + 两列） | 🔴 未签 |
| G2 | 数据源落地：两列补齐、账本表进真库、PG 服务库就绪 | 🔴 未闭环（两列仍缺、渠道映射 0 行；账本表已落 dev `zo_wms`、PG 服务库迁移齐） |
| G3 | Java 侧 S2 写端点接 `doAccept`（V026） | 🟡 数据层已落地（提交 `d477e20`，13 例真库 IT 全绿）；HTTP 端点与 `doAccept` 服务方法未开工，闸门整体未过 |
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

**2026-12-05 核对**：M2 的 D1~D6 与 Q1~Q5 **已于 2026-11-30 22:44 由评审会主任终签**（带条件通过；Q2 的条件即整改项 R1），见 `harness/evidence/M2-freeze-signoff-2026-11-30.md` §3、§6。所以第一项里真正未闭环的不是「Q1~Q4」，而是：整改项 R1~R6（R1 `om_sta` 枚举、R2 渠道规则集、R3 `unit_cost_ref`、R4 `channel_code`、R5 TBD-1 生产窗口、R6 连续 7 天影子），以及 S2 写链新增两条口径（`decision_status` 八态、outbox 同事务）的会签。上面这条勾选文字写于该核对之前，待项目负责人改写。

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

**2026-12-05 实跑**：结论 **BLOCKED**（退出码 2）——`s1_channel_mapping` 表存在、7 列齐，但 0 行，四条覆盖率判据无分母；`wm_om_notice_h.channel_code` 探测为**不存在**（表 35 列）。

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

**2026-12-05 实跑**：结论 **BLOCKED**（退出码 2）——`a5.column.present`：`md_goods.unit_cost_ref` 仍不存在（表 54 列）。

**过渡观察**：`--min-fill 0.95` 可看过半程状态，但**非 100% 时冻结判定不得引用该列**。

### G2-3 账本表进真库（R7）

- [x] `s1_stock_lot_balance`、`s1_stock_reservation_ledger`、幂等/执行表在 `zo_wms` 真实存在 —— 2026-12-05 实测（dev `zo_wms`）：两张账本表存在、各 0 行；`s1_deploy_checklist.py` 判定 mysql 侧 **7/7 个迁移件已落地**
- [x] `migrate_s1_*.sql` 全部执行成功 —— 同上 7/7（原文写「5 个」，清单已不止 5 个）；pg（`ragent`）侧 9/9

**判据**：

```powershell
python harness\tools\s1_deploy_checklist.py      # 待执行清单应为空
python harness\tools\smoke_m2_ddl.py             # 一次性 schema 内 3 张表结构断言全绿
```

**2026-12-05 实跑**：
- `s1_deploy_checklist.py` → 退出码 0，「全部迁移件已落地」。
- `smoke_m2_ddl.py` → **33 PASS / 0 FAIL，退出码 0**（当晚修掉工具的过期前置之后）。原先它把「冒烟前 `zo_wms` 中不存在三张账本表」当前置断言——写于账本表落库之前，落库后必然 1 FAIL；现改为只报现状，「不触碰 `zo_wms`」统一由「冒烟前后表清单一致」证明（比对范围从 `s1_stock*` 两张扩到全库 263 张表）。修前 33 PASS / 1 FAIL；模拟清单漂移时守卫会点名报 FAIL 并以 1 退出。详见 `harness/evidence/F-039.md` §七。

### G2-4 PG 服务库（R8）

- [x] 服务 DSN 指向的库存在，且 `V001~V027` 全部就绪 —— 2026-12-05 实测：`s1_pg_schema_preflight.py` → **READY（30/30 张 S1 表）**；另查服务库 `ragent`：`V001~V027` 共 26 个迁移件声明的 30 张表全部存在（S2 表只核了存在，未逐列比对）

**判据**：

```powershell
python harness\tools\s1_pg_schema_preflight.py   # 期望 READY
./init.sh --s1-gates                             # S1_GATES_STRICT=1 时只报告项也判失败
```

**2026-12-05 晚**：preflight READY（退出码 0）；`./init.sh --s1-gates` 结果 **PASS**（`PASS_WITH_WARNINGS`，exit 0）——必过项 config / 写端点 / advice 全 PASS，MySQL 与 PG 两侧表体检 PASS；只报告项两条 WARN：渠道映射 BLOCKED（0 行）、影子窗口 INCOMPLETE（2026-11-28 ~ 12-04 缺 3 天，已观察 4/7）。发版前需用 `S1_GATES_STRICT=1` 复核。

### G2-5 渠道映射装载

- [ ] `s1_channel_mapping` 迁移执行
- [ ] 规则集回收并装载（一致率 ≥ 95%、`UNMAPPED` ≤ 10%）

**判据**：`channel_mapping_gate.py` 的装载三项全部 PASS。

**2026-12-05 实跑**：`s1_channel_mapping` 0 行，装载三项无分母（BLOCKED）。

---

## G3 Java 侧 S2 写端点（V026，本仓开发）

> **现状（2026-12-05）**：数据层已落地——`AcceptanceRecordRepository` INSERT 29 → 43 列、撞键回放（`findReplay()`）、`AcceptanceStateGate` 特采守卫，`S2AcceptanceWriteContractMySqlIT` 7 例 + `S2AcceptanceRecordMySqlIT` 6 例在 dev MySQL 上 13 passed / 0 skipped。**HTTP 端点、`doAccept` 服务方法、outbox 同事务未开工**，所以本闸门整体未过；下面的勾只代表数据层已被真库 IT 证明的部分。

### G3-1 端点与事务边界

- [ ] `POST /s2/acceptance/{...}/decision`（或等价）落 `wm_s2_acceptance_record`
- [ ] 与 `s2_conflict_outbox` **同事务**；连接用 `DataSourceUtils`，**禁止 try-with-resources**
- [ ] 幂等：同 `idempotency_key` 同内容 → 200 重放；内容不同 → 409
  （数据层已落，2026-12-05：`findReplay()` 同键同内容回放既有行、不同才 409 且错误体带新旧 `B-0x`；HTTP 层的 200 / 409 要等端点）

### G3-2 列级完整性（按 F-139 契约）

- [ ] A 类 13 列由调用方写入；B 类 12 列由决策引擎写入；C 类 3 列走 DB 默认；D 类 15 列**显式占位**
  （部分已证，2026-12-05：D 组 15 列显式写入与 C 组默认由 `contract1` 回读证明；A / B 的写入方要等端点）
- [x] `decision_status` 初值按 `zone_result` 推导，不得一律留 `OPEN`
  （数据层已证，2026-12-05：`contract5a` GREEN 首写落 `DIRECT_ACCEPTED`、`contract5b` HOLD_GRAY 首写 `OPEN`；推导在仓储 INSERT 时做）
- [x] 插入后按 `record_id` 回读，逐列断言 D 组 15 个占位值（`contract1`）
  （2026-12-05 更正：原文写「断言 15 个占位列不是 NULL」，与契约 §2 不符——占位是 `NA` / 显式 NULL / 0 三种）

**判据**：F-139 §7 列的 **6 条真库 IT** 全绿（临时 schema，用完即 DROP）。
**2026-12-05**：`S2AcceptanceWriteContractMySqlIT` 7 例 + `S2AcceptanceRecordMySqlIT` 6 例，在 dev MySQL 上 **13 passed / 0 skipped**。

### G3-3 失败即响

- [ ] 表缺失 → 503（不得静默降级）
- [ ] 行锁超时/死锁 → 409 且错误码可区分
- [x] 否决（`vetoed_flag=1`）在锁内硬阻断，返回 `ACCEPTANCE_VETOED`
  （数据层已证，2026-12-05：`contract5b`——`AcceptanceStateGate.transition()` 到 `SPECIAL_ACCEPTED` 抛 409 `ACCEPTANCE_VETOED`，终态再跃迁抛 409 `INVALID_TRANSITION`；锁内语义见 F-128）

前两条没有 HTTP 端点就无从触发，本轮未验证。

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

**当前（2026-12-05 实跑判据 SQL）**：服务库 `ragent` 的 `wms_agent.agent_s1_tick_runs` 为 **0 行 → days = 0**，属正常：V023 是 12-02 09:40 停拍之后才建的，tick 至今未用新代码重启过，该表从未写入；停拍前的旧历史在 `agent_s1_snapshots`（实测 775 行，11-28 21:13 → 12-02 09:40）。本判据要等 tick 用新代码恢复后才会有数据，影子期从零起算。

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
