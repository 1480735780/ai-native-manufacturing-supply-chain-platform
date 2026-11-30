# M2 库存账本接口与埋点契约（草案 v0.1）

> 状态：**冻结前材料，未实施**。本文件只描述「谁在哪一行、以什么幂等键、改哪些列」，
> 不含实现代码；所有行号以 2026-11-30 的 `main` 为准，实施时须复核。
> 依据：设计文档 §3.1(2)（账本表结构）、§6.6 附录 F（7 类操作与触发点）、§6.1（全局锁序/SAVEPOINT）。
> 账本落位：**MySQL `zo_wms`**，表 `s1_stock_lot_balance`（余额）+ `s1_stock_reservation_ledger`（流水），归属 `wms-j6`。

## 1. 统一约定

| 项 | 约定 |
|---|---|
| 库/事务 | 与业务写入**同一个 MySQL 本地事务**；禁止跨库（PG）双写 |
| 幂等键 | `biz_idem_key`：`<op_type>:<biz_table>:<biz_id>:<attempt_seq?>`，写流水唯一索引 `uk_ledger_biz_idem` |
| 余额主键 | 8 列 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)` |
| 定位键 | `location_code` ← `ku_wei_bian_ma`；`pallet_id` ← `wm_to_up_goods.bin_id` / `wm_to_down_goods.bin_id_from` / `wm_om_qm_i.tin_id`；**`bin_id` 不得当库位** |
| 并发 | 先 `SELECT ... FOR UPDATE`（按 8 列主键字典序加锁，遵守 §6.1 全局锁序），再 `version = version + 1` |
| 失败语义 | 余额写入失败 → 业务事务回滚（SAVEPOINT 局部回滚仅允许发生在事件表异常时，见 §6.1 契约 7） |
| 数量来源 | `wm_to_up_goods.goods_qua` / `wm_om_qm_i.base_goodscount` / `wv_stock.base_goodscount`；**单位一律取 `base_unit`，不做换算** |
| 并发（D1 裁定） | 8 列组合主键 + `version` 乐观锁 + `SELECT ... FOR UPDATE`（按 8 列主键字典序加锁，遵守 §6.1 全局锁序） |
| 容忍度（D3 裁定） | 基本单位数量 **0 容忍**：任何非零差异 → `DRIFT_FROZEN` + 人工处置，**不得自动抹平** |
| 渠道（D5 裁定） | 上游透传 `wm_om_notice_h.channel_code`（P1，列未就位）+ 业务映射表 `s1_channel_mapping`（P2~P5）双轨；全未命中 → `UNKNOWN` |
| 货值（D6 裁定） | 货值口径依赖 `md_goods.unit_cost_ref`（上游商品主数据/财务补录）；缺失率 `cost_missing_ratio >= 5%` → 阻断货值判定，**不参与数量熔断** |

## 2. 七类操作的触发点与效果

### 2.1 `PUTAWAY`（入库上架 → ON_HAND 增加）

- 触发点：**j6 `wms-j6-stockln` `ToShelvesServiceImpl.batchShelf(List<String> ids)`**（写 `wm_to_up_goods` 的主业务事务内，`@Transactional`）。
- 幂等依据（源码已核实）：`batchShelf` 先按 `wm_to_up_id` 查重（`selectCount`）→ 天然幂等，账本幂等键与之同源。
- 入参：`warehouse_code, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data, qty, base_unit, lot_trust_level`（取 F-030 的批次可信度，缺省 `UNKNOWN`）。
- **字段映射（D1 裁定的源码依据）**：`up.setKuWeiBianMa(item.getBinId())` → `ku_wei_bian_ma` = **库位**；`up.setBinId(item.getTinId())` → `bin_id` = **托盘**。
  - `location_code ← wm_to_up_goods.ku_wei_bian_ma`；`pallet_id ← wm_to_up_goods.bin_id`。
  - **禁止**把 `wm_to_up_goods.bin_id` 当库位用（源表 `wm_in_qm_i.bin_id` 是库位、`tin_id` 是托盘，映射时不可交叉）。
- 效果：余额 `physical_qty += qty`；流水 `op_type='PUTAWAY', delta_qty=+qty`。
- 幂等键：`PUTAWAY:wm_to_up_goods:<wm_to_up_id>`。
- 边界：`wm_to_up_goods.base_goodscount` 在 dev 全为 NULL → 实施时**必须回退到 `goods_qua`** 并记录来源列名，不得静默按 0 记账。

### 2.2 `ALLOCATE`（生成待下架任务 → 已分配出库量增加）

- 触发点：`wm_om_qm_i` 行**生成时**（`bin_sta IN ('N','I')` 即已下架/待下架）。
- **源码事实（只读核查结论，D2）**：`wm_om_qm_i` 在本仓**没有 insert 写入点**（`grep "insert into wm_om_qm_i"` 全仓 0 命中，`WmOmQmIMapper.xml` 只有 update/delete/select），行由**上游 ERP / 外部系统**写入。
  → 因此 M2 无法在 Java 侧「补一个 insert 埋点」；落地方式须评审会在 Q4 裁定（读取入口补写 vs 第一版只做期初回填与对账）。
- 入参：`warehouse_code, location_code, pallet_id, cus_code, goods_id, qty`。
  - `location_code ← wm_om_qm_i.bin_id`（库位）；`pallet_id ← wm_om_qm_i.tin_id`（托盘）。
- 效果：余额 `allocated_outbound_qty += qty`；流水 `op_type='ALLOCATE'`。
- 幂等键：`ALLOCATE:wm_om_qm_i:<id>`。
- **禁止**：`TaskConfirmServiceImpl.batchConfirmTask`（j7 `wm-j7-outgoodsmanage`）只把 `bin_sta` 置 `'Y'` 并追加 `COMPLETED` 事件，**绝不重复触发 ALLOCATE**（§6.6 原文明写）。
- **禁止**：`AcceptServiceImpl:91` 的 `acceptDTO.setBinSta("N")` 写的是 `wm_in_qm_i`（收货质检行），**不是 ALLOCATE**。
- **禁止**：`S1OutboundOpsService.startOps` 读取 `wm_om_qm_i`，但其语义是「作业开始上报」`Action.STARTED`，**不等于分配**，不得当 ALLOCATE 触发点。

### 2.3 `RELEASE`（取消未下架任务 → 释放已分配量）

- 触发点：`wm_om_qm_i` 行被删除且此前 `bin_sta` 非 `'Y'`。
- 效果：`allocated_outbound_qty -= qty`（不足则拒绝并告警，不写负数）；流水 `op_type='RELEASE'`。
- 幂等键：`RELEASE:wm_om_qm_i:<id>:<delete_seq>`。
- **已知缺口（D2）**：本仓**没有** `wm_om_qm_i` 删除路径的埋点载体；`Action.REVERTED` 在全仓只出现在计数 SQL 里，无任何业务代码写它 → 第一版落地方式须评审裁定（Q3）。

### 2.4 `TRANSFER_OUT` + `TRANSFER_IN`（移位双边）

- 触发点：**j7 `WmToDownGoodsServiceImpl:503`**（写 `wm_to_down_goods` 结果更新：数量/状态跃迁时写 `wm_ops_state_event`，`stage=DOWN_PICK`/`entity=WM_TO_DOWN`）所在事务内成对写两行流水（`bin_id_from` → `bin_id_to`）。
- 映射：`location_code ← wm_to_down_goods.ku_wei_bian_ma`（库位）；`pallet_id ← wm_to_down_goods.bin_id_from`（托盘）。
- 效果：`ON_HAND`：源 `-qty`、目标 `+qty`；**总量守恒**（`chk_lot_qty_conserve` 兜底）。
- 幂等键：`TRANSFER_OUT:<down_id>` / `TRANSFER_IN:<down_id>`，成对出现，缺一侧即回滚。
- **不得**把 ③ `ManyReceiptsServiceImpl`（`wm_om_notice_h.om_sta` 跃迁）当移位触发点。

### 2.5 `TRANSFER_REVERT`（移位撤销）

- 触发点：未回单的 `wm_to_down_goods` 被硬删/撤销。
- 效果：目标 `-qty`、源 `+qty`（与 2.4 相反）；流水 `op_type='TRANSFER_REVERT'`。
- **已知缺口（D2）**：`WmToDownGoodsServiceImpl:188-211` 的批量更新与硬删路径**刻意不写事件**（注释理由：删除行无法配对、缺权威撤销原因）→ 当前**无埋点载体**，落地方式须评审裁定（Q3）。

### 2.6 `DEDUCT`（回单 → 真正离仓）

- 触发点（**D2 已核实的唯一落点**）：j8 `wms-j8-exportmana` `ReceiptServiceImpl.addReceipt`（`:87-94`）与 `ReceiptServiceImpl.importExcel`（`:112-130`）——**只在新增回单时写** `wm_ops_state_event`（`stage=RETURN_RECEIPT`/`entity=WM_NOTICE_CONF`）。
- 明确不埋点：`ReceiptServiceImpl.updateReceipt`（`:98-101`）、`ReceiptServiceImpl.deleteReceipt`（`:105-107`）→ 与附录 F「回单新增是唯一终态时点」一致。
- 效果：`IN_TRANSIT` 桶 `physical_qty -= qty`；流水 `op_type='DEDUCT'`。
- 幂等键：`DEDUCT:wm_notice_conf:<wm_notice_id>`。
- **禁止**：更新/删除回单不埋点（类注释已声明「新增是唯一终态时点」）。
- **待裁定（Q2）**：③ `ManyReceiptsServiceImpl:215`（`wm_om_notice_h.om_sta` 跃迁）**当前不落账本**。类注释明确「代码库无回单完成字面量，只断言状态跃迁」。若业务方能给出「回单完成」的 `om_sta` 字面量白名单，则白名单命中时另写 `DEDUCT:wm_om_notice_h:<id>`；未给出前只认 `wm_notice_conf` 一路。
  - 两表语义不同，**不可混记**（`wm_notice_conf` = 回单明细行；`wm_om_notice_h` = 出库单主表）。

### 2.7 S1 四个安全动作（`TTL_RELEASE` / `TTL_PROMO_LOCK` / `GRAY_CLEARANCE_TRANSFER` / `LOW_TRUST_TEMP_LOCK`）

- 触发点：仅 M3 `live` 放行后，经 `S1ExecGrant` 验签的动作端点（当前 `dry_run`，M1b 影子不下写）。
- 效果：只改 `reserved_high_qty` / `reserved_mid_qty` / `locked_temp_qty` / `promo_lock_until`，**永不改 `physical_qty`**。
- 幂等键：`<action>:<card_id>:<execution_id>`。
- 高门槛隔离：`is_high_gate=true` 的预留不得来自 `UNKNOWN` 渠道（DDL 层已有 `chk_reservation_high_gate_channel` 兜底）。

## 3. 流水表字段（`s1_stock_reservation_ledger`）

| 列 | 说明 |
|---|---|
| `ledger_id` | 自增主键 |
| `biz_idem_key` | 唯一键，见 §1 |
| `execution_id` / `card_id` | S1 动作关联；业务埋点为空 |
| `op_type` | 七类 + `RECONCILE_FIX`（人工对账处置） |
| `delta_qty` | 带符号；`PUTAWAY/TRANSFER_IN` 正、`RELEASE/DEDUCT` 负 |
| `storage_bucket` / `location_code` / `pallet_id` / `cus_code` / `goods_id` / `goods_batch` / `pro_data` / `base_unit` | 与余额同口径 |
| `channel_code` / `is_high_gate` | 渠道与高门槛标记（**D5 裁定：上游透传 + 业务映射表双轨**，见 §1.1；未命中一律 `UNKNOWN`） |
| `operator_id` / `operator_type` | 人/系统/服务账号 |
| `created_at` | MySQL `CURRENT_TIMESTAMP(3)` |

### 3.1 `channel_code` 取值口径（D5 裁定）

- 双轨解析，优先级固定 **P1 > P2 > P3 > P4 > P5**：
  1. **P1 上游透传**：`wm_om_notice_h.channel_code` —— 该列**当前不存在**，需上游 OMS/ERP 新增/透传；**未就位前 P1 永不命中**（已记入评审结论，属跨系统改造项）。
  2. **P2~P5 业务映射表**：`s1_channel_mapping`（MySQL `zo_wms`，DDL 草案见 `M2-ledger-ddl-mysql-draft.sql` §4），规则集来源 `harness/plans/channel-rules-template.csv`。
- 全部未命中 → `channel_code='UNKNOWN'`、`is_high_gate=false`。
- **高门槛隔离**：`is_high_gate=true` 的预留流水 `channel_code` 不得为 `UNKNOWN`（状态机不变量 I-5，DDL 层有 `chk_reservation_high_gate_channel` 兜底）。
- `UNKNOWN` 占比进每日 KPI（F-037 `unknownRatio` 已落地观测口径）。

## 4. 错误码与拒绝语义（供评审会确认）

| 场景 | 行为 |
|---|---|
| `reconcile_status='DRIFT_FROZEN'` | 拒绝所有写账本操作，返回业务失败（既有人工通道可查），只允许对账与 `RECONCILE_FIX` |
| 余额出现负值 | 拒绝并回滚整个业务事务，落 ERROR 日志 + 指标 `s1_ledger_negative_blocked` |
| 守恒校验会让 `reserved_* + allocated > physical` | 拒绝（`chk_lot_qty_conserve`），同样回滚 |
| 幂等键重复 | 视为成功重放，不重复记账、不覆盖原流水 |
| `physical_qty` 数量来源缺失（列全 NULL） | 拒绝记账并返回明确原因，**不得按 0 记账** |
| 对账数量偏差非零（**D3：0 容忍**） | 该批次 `DRIFT_FROZEN` + 人工处置；**不得自动抹平**（禁止 `UPDATE ... SET physical_qty = 业务真账值`） |
| 货值口径缺失（**D6**） | `md_goods.unit_cost_ref` 缺失率 `cost_missing_ratio >= 5%` → 阻断货值类判定（走 TBD-4 口径），**不参与数量熔断** |

## 5. 未决项（评审会裁定）

> 2026-11-30 D2 已把原第 1 条（五条 `COMPLETED` 路径归属）收敛为 `harness/plans/M2-five-path-impact-list.md`，
> 剩余问题以 Q1~Q4 形式列出；第 2~4 条保持不变。

1. ~~`PUTAWAY` 的 5 条 `COMPLETED` 路径归属~~ → **已收敛**，见 `M2-five-path-impact-list.md`：
   - Q1：`WmToDownGoodsServiceImpl:503` 是否作为 `TRANSFER_OUT` 的唯一触发点？
   - Q2：`ManyReceiptsServiceImpl:215` 的「回单完成」`om_sta` 字面量白名单能否给出？给出则 `DEDUCT` 双路，否则只认 `wm_notice_conf`。
   - Q3：`RELEASE` / `TRANSFER_REVERT` 采用「补埋点」还是「第一版显式未闭合 + 人工对账处置」？
   - Q4：`ALLOCATE` 采用「读取入口补写」还是「第一版只做期初回填与对账」？若选前者须指认具体入口。
2. `SYSTEM_OUT` / `SYSTEM_IN`（S1 四个动作在 `wm_ops_state_event` 里的动作码）是否也需落账本流水；
3. `TRANSFER_OUT+IN` 是否允许跨仓（当前设计只描述同仓位移）；
4. 期初回填（首次部署时 `ON_HAND = wv_stock.base_goodscount` 快照）的时点与幂等键。
