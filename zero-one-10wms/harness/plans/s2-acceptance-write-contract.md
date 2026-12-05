# S2 验收记录写入契约 v1（`wm_s2_acceptance_record`）

> 状态：**草案**，交 Java 侧实施前需业务确认 §8 的未决项。
> 依据：S2 实施设计文档 v2.2 §2.5（主表 9）、PRD v1.1 §7.1–7.2、F-127 落地表结构、F-128 状态门闩。
> 适用片：F-139（本契约）、F-127（表与引擎）、F-128（`decision_status` 门闩与 outbox）。
> 最后核对：2026-12-04，`migrate_s2_acceptance.sql` 与 `AcceptanceRecordRepository.java` 实测。

---

## 0. 这份文档解决什么问题

现状是三段互不认识：

| 段 | 现状 |
|---|---|
| 表 | `wm_s2_acceptance_record` 已在 dev `zo_wms` 建好，**47 列**，`uk_acc_idem` 等 3 个索引/约束齐备 |
| Java | `AcceptanceRecordRepository.insert()` 只写 **29 列**，`AcceptanceRecordRow` 也只覆盖这 29 列 |
| Python | 决策引擎产出六态 `zone_result`，但 ADR-005 禁止直写 MySQL，**没有写口** |

缺口是 **18 列没有写入方**。`doAccept` 一旦解冻、照现有仓储直接写，**插入不会报错**——这 18 列要么可空、要么有 DB 默认值——于是 `decision_status` 恒为 `OPEN`、`vetoed_flag` 恒为 0、`proposal_id`/`applied_approval_seq` 为空。失败的形态是**静默落默认值**，不是异常：等于把「谁批的、批的是哪一版、有没有被质量否决」全部丢掉，且事后无法补。

这份契约把 47 列逐列定死归属，让 Java 侧一次写对，而不是等线上发现再来改数据。

---

## 1. 边界

| 项 | 约定 |
|---|---|
| 写方 | **只有 Java**（j6 `stockln` 域的验收服务）。Python 侧只读。 |
| 读方 | Python `GET /agent/s2/proposals/{id}/readiness` 及后续对账作业 |
| 不在本契约内 | 审批与签章（V025 已定义）、特采执行本身、库位预占（M0b 已定义） |
| 事务边界 | 由调用方（`doAccept` 所在服务方法）持有，仓储不自开事务 |

---

## 2. 列级归属

四类：**A** 调用方必填（业务输入）、**B** 决策结果（由引擎/决策对象填）、**C** DB 默认（不写）、**D** 后续片（本片留空但必须显式写）。

### A. 调用方必填（13 列）

| 列 | 类型 | 说明 |
|---|---|---|
| `record_id` | `VARCHAR(40)` | 建议 `acc-` + 32 位 hex；不要用 UUID 带连字符（长度预算见 §4） |
| `idempotency_key` | `VARCHAR(128)` | 见 §4，**必填** |
| `warehouse_code` | `VARCHAR(32)` | 默认 `W01` |
| `im_notice_id` | `VARCHAR(36)` | 收货通知单 |
| `im_notice_item_id` | `VARCHAR(36)` | 通知单明细，`idx_acc_notice_item_open` 的左列 |
| `cus_code` | `VARCHAR(32)` | |
| `goods_id` | `VARCHAR(64)` | |
| `goods_unit` / `base_unit` | `VARCHAR(36)` | 必须经 `UnitNormalizer` 归一后再落库，异单位在入口就应 `B-00` |
| `accept_qty` / `base_accept_qty` | `DECIMAL(14,3)` | `chk_acc_qty_pos` 要求两者都 > 0，**0 或负数直接违反约束** |
| `operator_id` | `VARCHAR(64)` | 实际执行验收的人 |
| `config_hash` | `CHAR(64)` | 本次判定用的策略版本哈希，来自 `S2Policy`/策略装载 |

### B. 决策结果（12 列）

| 列 | 写入来源 | 说明 |
|---|---|---|
| `rule_cell_code` | `AcceptanceDecision.ruleCellCode()` | `B-00 ~ B-07`，八格互斥 |
| `zone_result` | `AcceptanceDecision.zone()` | 六态之一 |
| `qc_conclusion` | 输入 | `GOOD`/`FAILED`/`PENDING` |
| `rec_deg_raw` / `rec_deg_celsius` | 输入 + 解析 | 原始字符串必须保留，便于复核「解析错还是温度错」 |
| `net_ratio_main` | `AcceptanceDecisionEngine.netRatio()` | `DECIMAL(7,4)`，**已按 4 位 HALF_UP 舍入**，不要二次格式化 |
| `channel_eval_json` | 决策 | 各渠道 `net_ratio` 与阈值命中情况 |
| `missing_fields_json` | 决策 | `B-00` 时必须非空，否则事后无法解释为什么缺数据 |
| `target_main_channel` | 策略 | |
| `pro_data_raw` / `pro_data_norm` / `pro_source` | 输入 + `CriteriaParserAdapter` | 原始值一定保留；`pro_source` 六值 `SCAN\|QC\|MANUAL\|RETURN\|SUPPLIER\|LEGACY` |
| `missing_fields_json` 之外的可空列 | — | `sup_code`、`plat_io_id` 允许 NULL |

### C. DB 默认（3 列，不要显式写）

`data_origin`（默认 `REAL`）、`version`（默认 1）、`updated_at`（`ON UPDATE`）。

例外：**回填历史数据时必须显式写 `data_origin='LEGACY'`**，否则历史行会被当成真实实时行参与统计。

### D. 本片留空但必须显式写默认值的列（15 列）

这 15 列当前仓储完全没写。它们要么可空、要么有 DB 默认值，所以**插入不报错、也不提示**——这正是危险所在。契约要求**显式写入下表的取值**，让「没人管」在代码里看得见：

| 列 | 本片写什么 | 后续片由谁改 |
|---|---|---|
| `decision_status` | 按 §3 的初值规则 | 验收处理 / 超时作业 |
| `hold_cargo_mode` | `NA` | 判定为 `HOLD_RE_TEST`/`HOLD_GRAY` 时改 |
| `quarantine_location_code` | `NULL` | 隔离上架时写 |
| `quarantine_reservation_id` | `NULL` | 与 `wm_bin_reservation` 关联时写 |
| `vehicle_wait_deadline_at` | `NULL` | `ON_VEHICLE` 时写 |
| `retest_deadline_at` | `NULL` | `HOLD_RE_TEST` 时写 |
| `retest_deg_celsius` | `NULL` | 复检时写 |
| `vetoed_flag` / `veto_reason` / `veto_by` | `0` / `NULL` / `NULL` | 质量否决时三者一起写 |
| `proposal_id` | `NULL`（`SPECIAL_ACCEPTED` 时必填） | 特采批准时写 |
| `applied_approval_seq` | `NULL`（同上） | 同上，且必须与 V025 生效审批序号一致 |
| `discount_rate` | `NULL` | 特采折扣时写 |
| `wm_in_qm_i_id` | `NULL` | 落 `wm_in_qm_i` 后回填 |
| `pallet_id` | `''`（空串，不是 NULL） | 分托时写 |

---

## 3. `decision_status` 状态机

八态（列注释原文）：
`OPEN`、`RETEST_PASS`、`RETEST_FAIL`、`DIRECT_ACCEPTED`、`SPECIAL_ACCEPTED`、`REJECTED_RETURNED`、`VETOED_REJECTED`、`TIMEOUT_CONSERVATIVE`。

**首写初值**（`insert` 时）：

| `zone_result` | 首写 `decision_status` |
|---|---|
| `GREEN` | `DIRECT_ACCEPTED` |
| `RED_REJECT` | `REJECTED_RETURNED` |
| `HOLD_RE_TEST` | `OPEN` |
| `HOLD_GRAY` | `OPEN` |
| `POLICY_MISSING_MANUAL` | `OPEN` |
| `DATA_MISSING` | `OPEN` |

**允许的跃迁**（`DecisionStatus.canTransitionTo` 的实际实现，2026-12-04 核对）：

```
OPEN → RETEST_PASS | RETEST_FAIL | DIRECT_ACCEPTED | SPECIAL_ACCEPTED
      | REJECTED_RETURNED | VETOED_REJECTED | TIMEOUT_CONSERVATIVE
其余七个终态 → （无任何出边）
```

即这是一个**单跳模型**：决策单元从 `OPEN` 一次落到某个终态，终态之间互不流转。注意它与直觉的差异：

- `RETEST_PASS → DIRECT_ACCEPTED` **不允许**（复检结论本身就是终态）。若业务要求「复检通过后再直收」，需要改 `DecisionStatus` 的终态集合——属 §8 未决项，本片不改。
- `DIRECT_ACCEPTED → VETOED_REJECTED` 也**不允许**。质量否决的作用点是**锁内阻断**：`AcceptanceStateGate.transition()` 在读到 `vetoed_flag=1` 且目标 `blockedByVeto()` 时抛 409 `ACCEPTANCE_VETOED`，否决权因此不会表现为状态回退。
- `vetoed_flag` 的置位由 `markVetoed()` 单独走，带 `INVALID_VETO_STATE` 守卫（只允许 `OPEN` 置位）。

三条不变量：

1. **终态不改状态**：终态之后任何 `transition` 都返回 409 `INVALID_TRANSITION`；`vetoed_flag=1` 后同一 `im_notice_item_id` 的特采必须在行锁内被阻断。
2. **`SPECIAL_ACCEPTED` 必须同时有 `proposal_id` 与 `applied_approval_seq`**（写入时校验，见 §8 第 4 条：违规是拒绝还是告警待签）。
3. **终态不改数量**：`accept_qty`/`base_accept_qty` 在终态后只读，任何调整走冲正单而非改行。

---

## 4. 幂等与并发

`uk_acc_idem(idempotency_key)` 是唯一闸门。

**键的组成**（建议，需业务确认）：

```
idempotency_key = "acc|" + warehouse_code + "|" + im_notice_item_id
                  + "|" + goods_id + "|" + goods_batch + "|" + pro_data_norm
```

总长度上限 128；上述组合实测在 120 以内。**不要把时间戳放进键**，否则重试会生成第二行。

**撞键处理的现状与目标**（这两者必须分清，别把「应然」当「已然」）：

| | 行为 |
|---|---|
| **现状**（`AcceptanceRecordRepository:123`） | 撞键直接 `409 DUPLICATE_IDEMPOTENCY_KEY`，不做回读 |
| **本契约要求** | 撞键 → `FIND_BY_KEY` 回读 → 内容相同视作重放（200 + 既有 `record_id`）→ 内容不同才 409 |

判定「内容相同」看 `rule_cell_code` 与 `zone_result` 两列；任一不同即冲突，错误体带上「既有 B-0x / 新 B-0y」。

> `FIND_BY_KEY` 目前只 `SELECT rule_cell_code, zone_result`，用作比较够；若要回放整行（把既有 `record_id`/`version` 返给前端）需扩列。

**为什么现在就要写进契约**：`doAccept` 会由 MQ/前端重试触发，若保持「撞键即 409」，客户端只能当失败处理并人工排查，而绝大部分重试其实是**同一次决策**的重复投递。

**并发**：状态推进一律 `UPDATE ... WHERE record_id = ? AND version = ?`（`AcceptanceStateGate` 已如此实现），0 行即 `409 VERSION_CONFLICT`；禁止无 `version` 条件的 UPDATE。

---

## 5. 事务与 outbox

- 写 `wm_s2_acceptance_record` 与写 `s2_conflict_outbox` **必须在同一事务**：否则出现「记录已写、outbox 丢了」或反之，冲突协调永远对不上账。
- 连接一律 `DataSourceUtils.getConnection` / `releaseConnection`，**不要 try-with-resources**（会关掉事务里的共享连接，F-129 踩过）。
- outbox 幂等键建议 `(proposal_id, entity_version)`，与 F-128 的复发版本键一致，避免同一决策重放时重复投递。
- 顺序：先落 `acceptance_record`（拿到 `record_id`），再落 outbox；outbox 里保存 `record_id` 作为关联。

---

## 6. 错误码映射

错误码全部是代码里**已经存在**的名字（2026-12-04 从 `AcceptanceRecordRepository` / `AcceptanceStateGate` 逐个核对），契约不再另造新码：

| 触发 | HTTP | `errorCode` | 现有位置 |
|---|---|---|---|
| `idempotency_key` 撞键 | 409 | `DUPLICATE_IDEMPOTENCY_KEY` | `AcceptanceRecordRepository:123`（契约要求改为「同内容重放」） |
| `chk_acc_qty_pos` 违反（数量 ≤ 0） | 409 | `ACCEPT_RECORD_CHECK_VIOLATION` | `AcceptanceRecordRepository:126` |
| 表缺失（1146/42S02） | 503 | `ACCEPT_RECORD_UNAVAILABLE` / `ACCEPT_TABLE_UNAVAILABLE` | 仓储 / 状态门 |
| 锁等待超时（1205） | 409 | `ACCEPT_RECORD_LOCK_TIMEOUT` / `ACCEPT_LOCK_TIMEOUT` | 仓储 / 状态门 |
| 死锁（1213） | 409 | `ACCEPT_RECORD_DEADLOCK` / `ACCEPT_DEADLOCK` | 仓储 / 状态门 |
| `version` 不匹配 | 409 | `VERSION_CONFLICT` | `AcceptanceStateGate:86/132/176` |
| 非法状态跃迁 | 409 | `INVALID_TRANSITION` | `AcceptanceStateGate:94` |
| 目标状态为空 | 400 | `INVALID_TARGET_STATUS` | `AcceptanceStateGate:80` |
| 已否决仍要特采 | 409 | `ACCEPTANCE_VETOED` | `AcceptanceStateGate:90` |
| 非 `OPEN` 行置否决 | 409 | `INVALID_VETO_STATE` | `AcceptanceStateGate:117` |
| 记录不存在 | 409 | `RECORD_NOT_FOUND` | `AcceptanceStateGate:151` |
| 特采缺审批溯源 | 409 | `SPECIAL_ACCEPT_WITHOUT_APPROVAL` | `AcceptanceStateGate.transition()`（2026-12-05 新增） |

异常类型沿用 `S2AcceptException`（继承 `IllegalArgumentException`——j6 控制器只捕获它，F-114 踩过同一坑）。

---

## 7. Java 侧需补的真库 IT（6 条）

| # | 用例 | 要证明什么 |
|---|---|---|
| 1 | `insert` 后按 `record_id` 回读，47 列里 **D 组 15 列**的值与契约表一致 | 默认值不是「没人管」 |
| 2 | 同 `idempotency_key` 二次插入且内容相同 → 200 重放、行数不变 | 重试安全 |
| 3 | 同键不同 `rule_cell_code` → 409 且错误体含旧/新码 | 重放与冲突可区分 |
| 4 | `accept_qty = 0` → 409 且**不留下半行** | CHECK 生效 |
| 5 | `GREEN` 首写即 `DIRECT_ACCEPTED`；从 `VETOED_REJECTED` 再跃迁被拒 | §3 的两条不变量 |
| 6 | `SPECIAL_ACCEPTED` 缺 `proposal_id` 或 `applied_approval_seq` → 拒绝 | 特采可追溯 |

---

## 8. 未决项（需业务/上游签）

1. ~~**注释笔误**~~：已按「实测 47 / 17」改掉 `migrate_s2_acceptance.sql` 末尾注释（2026-12-05），不加列。
2. `hold_cargo_mode`/`vehicle_wait_deadline_at`/`retest_deadline_at` 的默认时限（是否 24h/72h）没有事实源，本片一律留 NULL。
3. `discount_rate` 的精度与上下限（`DECIMAL(6,4)` 可存 99.9999，语义上不该超过 1）。
4. ~~`applied_approval_seq` 的一致性校验~~：已定为「**拒绝写入**」——`AcceptanceStateGate.transition()` 在缺 `proposal_id` 或 `applied_approval_seq` 时抛 409 `SPECIAL_ACCEPT_WITHOUT_APPROVAL`（2026-12-05）。
5. `data_origin` 除 `REAL`/`LEGACY` 外是否还有 `MIGRATED`/`SIMULATED`（C++ 迁移批回填会用到）。
6. 幂等键组成是否包含 `goods_batch`/`pro_data_norm`：不加则同批次不同日期会互相覆盖，加了则补录场景可能生成多行。**建议加**，但需业务确认补录流程。
7. **状态机是单跳还是可续推**：`DecisionStatus` 实为「`OPEN` → 七终态」单跳，若业务要求 `RETEST_PASS → DIRECT_ACCEPTED`（复检通过后直收）或允许终态被否决改写，需要改枚举与 `canTransitionTo`，并同步 `tests` 与 F-127 证据。**本片不改，等业务确认**。
8. 撞键「重放」是否要落到实现（现状是直接 409）：涉及仓储返回值从 `void` 改成 `record_id`，会影响既有调用方签名。

---

## 9. 引用

- 表结构：`zero-one-10wms/documents/02、项目需求/数据库/migrate_s2_acceptance.sql`
- 现有仓储：`zero-one-10wms/wms-java/wms-common/src/main/java/com/zeroone/star/project/s2/accept/AcceptanceRecordRepository.java`
- 决策引擎：`.../project/s2/accept/AcceptanceDecisionEngine.java`、`AcceptanceDecision.java`、`AcceptanceInput.java`
- 状态门闩：`.../project/s2/accept/AcceptanceStateGate.java`、`DecisionStatus.java`
- outbox：`.../project/s2/accept/S2ConflictOutboxRepository.java`、`OutboxStatus.java`
- 证据：`harness/evidence/F-127.md`、`F-128.md`、`F-139.md`

---

## 9. 实施落地记录（2026-12-05）

§7 的 6 条真库 IT 已落地并通过，仓储与状态门同步改到位：

| 契约要求 | 落地 | 证据 |
|---|---|---|
| D 组 15 列显式写入 | `AcceptanceRecordRepository.insert()` 的 INSERT 从 29 列扩到 43 列；`pallet_id` 一律落空串；`decision_status` 按 §3 由 `zone_result` 推导 | `S2AcceptanceWriteContractMySqlIT` §7-1、§7-5 前半 |
| 撞键回放 | 新增 `findReplay()`；同 `rule_cell_code` + 同 `zone_result` 返回既有 `record_id`，不同则 409 且错误体带旧码/新码 | §7-2、§7-3 |
| `SPECIAL_ACCEPTED` 必须可追溯 | `transition()` 锁内校验，缺审批溯源即 409 | §7-6 |
| CHECK 不留半行 | 既有行为，契约 IT 复验 | §7-4 |

**记录一次红**：这批 IT 首跑时 7 例中 2 绿 5 红——`decision_status` 实测为 DB 默认的 `OPEN`、
撞键抛 409 而非回放、`SPECIAL_ACCEPTED` 无守卫也放行。这正是 §0 说的「静默落默认值」；
该次提交的说明里保留了红的结果，不当作回归失败。

**仍未落地**：`doAccept` 服务方法本身（HTTP 端点、outbox 同事务、与 `applyUpdate` 的调用顺序），
它是 G3 的后半段，取决于 M2 冻结口径与两列落地。
