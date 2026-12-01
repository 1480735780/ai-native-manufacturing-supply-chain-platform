# M3 逐动作 live 放行清单（待会签材料）

> 来源：《S1 每日巡检与异常自愈 Agent 代码实施设计文档 v2.3-rc1》§5 放行表、§6.3 契约 2、
> §6.4 迁移表与 `migrate_s1_m3_exec_safety.sql:16` 的明写要求。
> 本文件只列**放行前必须成立的事实**。一项不成立，对应动作就不能切 `live`；
> 任何"先放行再补"的想法都与文档冲突。

## A. 代码侧已具备（可复核）

| 项 | 证据 |
|---|---|
| 幂等门闩（同键仅一次业务写、败者回放、锁等待 409 / 在途 409 / 补偿后拒绝） | F-052、F-053、F-064（真库并发） |
| 一次性 ExecGrant（HMAC + `kid` 轮换 + `jti` 防重放） | F-058 装配、F-064 端到端 |
| 首个真实写端点 `OUTSOURCE_CALL`（正向 + 补偿），默认 `dry_run` | F-052 |
| j6 三个动作入口 `TTL_RELEASE` / `TTL_PROMO_LOCK` / `TTL_RESTORE`，默认 `dry_run` | F-065、F-067、F-068 |
| j2 两个通知动作 `CUSTOMER_NOTICE` / `OWNER_CLEARANCE_NOTICE`，入队侧 | F-066、F-069 |
| Outbox 崩溃恢复与人工裁决 | F-050、F-057 |
| 跨库补偿对账器 + Saga 步骤写入 | F-051、F-054、F-055、F-056 |
| 卡状态 23 条迁移与 9 类 SLA 与文档逐行对齐 | F-060 |
| 促销锁加/减/守恒 | F-067、F-068、F-070 |

## B. 放行前缺失（必须补齐，属阻塞）

1. **约束已存在，但从未验证过它在库里生效**：`app/scan/migrations/V019__s1_capability_switches.up.sql:17`
   有 `chk_s1_live_requires_ready CHECK (execution_mode <> 'live' OR maturity_stage = 'ready')`。
   F-071 用真库测试证明它确实拦住了 `cold_start/shadow + live`（含 UPDATE 路径）。
   仍缺的是：**Java 侧没有任何代码读 `execution_mode`**——放行状态只体现在 `s1.m3.write-enabled` 这个全局开关上。
2. **逐动作安全评审记录不存在**：本文档只列事实，**不是评审结论**。每个动作需要：
   - 影响面（改哪张表、可否逆、逆操作是什么）
   - 幂等键与去重键
   - 失败模式与人工恢复路径
   - 责任人签署
3. **真实发信通道未接**：发信侧仍是 `S1NoopNoticeSender`，两个通知动作即使放行也只写 Outbox 不发信。
4. **端到端未验**：所有动作都没有「真实 HTTP + 网关三路分流 + 票据签发方」的完整链路证据。
5. **冻结闸与账本未在真实业务上跑过**：`s1.m3.write-enabled=false` 至今没有一行真实记账；
   F-045 期初回填与 F-046 对账均未在真实 PG/MySQL 上长期运行。

## C. 每个动作单独要过的门（逐动作，不可批量）

| 门 | 判据 |
|---|---|
| 账本口径 | 该动作改哪些 counter、是否可能为负、负值如何处置 |
| 可逆性 | 逆动作是什么、逆动作的幂等键、逆动作失败后停在哪 |
| 幂等 | 幂等键取值、去重键（若有）、重试是否必然同键 |
| 范围 | 票据的仓库/货主/实体范围是否限制到最小 |
| 幂等指纹 | 指纹含哪些字段、改了哪个字段必须 422 |
| 冻结行为 | 冻结仓下该动作必须被账本内核拒绝（不该在服务层另写一份） |

## D. 放行动作本身

1. 由责任人在 `agent_s1_capability_switches` 把该动作 `execution_mode` 置 `live`（且需先有 B.1 的约束兜底）。
2. 同步把 `s1.m3.write-enabled` 打开——**它是全局总闸**，只按动作打开不现实；
   因此开关打开前必须确认：所有已存在的调用方都期望写库。
3. 放行后 24h 内必须盯 `s1_idempotency_record`、`s1_notice_outbox`、`s1_stock_lot_balance` 三张表的增长与异常。

## E. 结论

代码路径已齐，**放行条件不齐**。M3 维持「未放行」，`s1.m3.write-enabled=false` 保持不变。

## E. 判定函数已存在但没有入口（2026-12-02 追加）

这一节记录的**不是缺失的能力，而是缺失的接线**：判定写好了，没人调用它。
按「没有调用的判定等于没有该能力」处理，因此仍计入放行前置。

| 编号 | 事实 | 现状 | 影响 |
|---|---|---|---|
| E.1 | `app/s1/policy_guard.py`（F-073）实现了 `policy_hash` 执行前复核 | 仓库内**无任何调用方**；`card_service.evaluate` 仍只在决策时写指纹 | 策略在决策与执行之间变更时，执行入口不会拦，`9996` 永远不会被返回 |
| E.2 | `app/s1/capability_switch.py`（F-072）实现了开关变更 + 审计 | 无端点、无调度器调用 | 放行仍靠人改配置文件，审计表靠手工调用才会写入 |
| E.3 | `wms-common` 的 `S1IdempotencyGate` / `S1ExecGrantReplayGuard` | 已有真实调用方（`S1HardAuthorizeAspect`） | 无 |

**E.1 与 E.2 的接线属于 M3 放行前置（B 区）的一部分**：在逐动作安全评审里必须写明
「该动作的执行入口调用了 F-073 复核」；否则放行即为在无策略变更保护的情况下开写。
## E. 2026-12-02 新增未决（真库取证后）

1. **灰区/清货区桶口径（阻塞 A1）**：`S1LedgerPosting` 强校验 `TRANSFER_IN` 只接受 `IN_TRANSIT`，
   「灰区 → 清货区」（均 `ON_HAND`）用现有 op 表达不出来 → F-074 记 `in_progress`。
   放行前必须先定：新增同桶转移 op，或改桶划分。证据 `harness/evidence/F-074.md`。
2. **`execution_mode` 无人读（B2）**：DB 层 `CHECK (execution_mode <> 'live' OR maturity_stage = 'ready')`
   已生效并有真库测试（F-071），但 Java 侧没有任何代码读该列；当前放行仍只由
   `s1.m3.write-enabled` 决定。切 `live` 前需先接上这个读取点，否则「按动作放行」只是数据库里的约束。
