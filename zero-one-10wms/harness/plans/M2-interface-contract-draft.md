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

## 2. 七类操作的触发点与效果

### 2.1 `PUTAWAY`（入库上架 → ON_HAND 增加）

- 触发点：j6 `wms-j6-stockln` 上架链路 `ToShelvesServiceImpl`（写 `wm_to_up_goods` 的主业务事务内）。
- 入参：`warehouse_code, location_code(ku_wei_bian_ma), pallet_id(up.bin_id), cus_code, goods_id, goods_batch, pro_data, qty(goods_qua), base_unit, lot_trust_level`（取 F-030 的批次可信度，缺省 `UNKNOWN`）。
- 效果：余额 `physical_qty += qty`；流水 `op_type='PUTAWAY', delta_qty=+qty`。
- 幂等键：`PUTAWAY:wm_to_up_goods:<id>`。
- 边界：`wm_to_up_goods.base_goodscount` 在 dev 全为 NULL → 实施时**必须回退到 `goods_qua`** 并记录来源列名，不得静默按 0 记账。

### 2.2 `ALLOCATE`（生成待下架任务 → 已分配出库量增加）

- 触发点：`wm_om_qm_i` 行**生成时**（`bin_sta IN ('N','I')` 即已下架/待下架）。
- 入参：`warehouse_code, location_code(bin_id), pallet_id(tin_id), cus_code, goods_id, qty(base_goodscount)`。
- 效果：余额 `allocated_outbound_qty += qty`；流水 `op_type='ALLOCATE'`。
- 幂等键：`ALLOCATE:wm_om_qm_i:<id>`。
- **禁止**：`TaskConfirmServiceImpl.batchConfirmTask`（j7 `wm-j7-outgoodsmanage`）只把 `bin_sta` 置 `'Y'` 并追加 `COMPLETED` 事件，**绝不重复触发 ALLOCATE**（§6.6 原文明写）。

### 2.3 `RELEASE`（取消未下架任务 → 释放已分配量）

- 触发点：`wm_om_qm_i` 行被删除且此前 `bin_sta` 非 `'Y'`。
- 效果：`allocated_outbound_qty -= qty`（不足则拒绝并告警，不写负数）；流水 `op_type='RELEASE'`。
- 幂等键：`RELEASE:wm_om_qm_i:<id>:<delete_seq>`。

### 2.4 `TRANSFER_OUT` + `TRANSFER_IN`（移位双边）

- 触发点：写 `wm_to_down_goods` 同一事务内成对写两行流水（`bin_id_from` → `bin_id_to`）。
- 效果：`ON_HAND`：源 `-qty`、目标 `+qty`；**总量守恒**（`chk_lot_qty_conserve` 兜底）。
- 幂等键：`TRANSFER_OUT:<down_id>` / `TRANSFER_IN:<down_id>`，成对出现，缺一侧即回滚。

### 2.5 `TRANSFER_REVERT`（移位撤销）

- 触发点：未回单的 `wm_to_down_goods` 被硬删/撤销。
- 效果：目标 `-qty`、源 `+qty`（与 2.4 相反）；流水 `op_type='TRANSFER_REVERT'`。

### 2.6 `DEDUCT`（回单 → 真正离仓）

- 触发点：j8 `wms-j8-exportmana` 两条互斥路径 ——
  - `ReceiptServiceImpl.addReceipt`（实体 `wm_notice_conf`）；
  - `ManyReceiptsServiceImpl`（实体 `wm_om_notice_h`）。
- 效果：`IN_TRANSIT` 桶 `physical_qty -= qty`；流水 `op_type='DEDUCT'`。
- 幂等键：`DEDUCT:<notice_table>:<notice_id>`。
- **禁止**：更新/删除回单不埋点（类注释已声明「新增是唯一终态时点」）。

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
| `channel_code` / `is_high_gate` | 渠道与高门槛标记（来自 M2 规则表或 `UNKNOWN`） |
| `operator_id` / `operator_type` | 人/系统/服务账号 |
| `created_at` | MySQL `CURRENT_TIMESTAMP(3)` |

## 4. 错误码与拒绝语义（供评审会确认）

| 场景 | 行为 |
|---|---|
| `reconcile_status='DRIFT_FROZEN'` | 拒绝所有写账本操作，返回业务失败（既有人工通道可查），只允许对账与 `RECONCILE_FIX` |
| 余额出现负值 | 拒绝并回滚整个业务事务，落 ERROR 日志 + 指标 `s1_ledger_negative_blocked` |
| 守恒校验会让 `reserved_* + allocated > physical` | 拒绝（`chk_lot_qty_conserve`），同样回滚 |
| 幂等键重复 | 视为成功重放，不重复记账、不覆盖原流水 |
| `physical_qty` 数量来源缺失（列全 NULL） | 拒绝记账并返回明确原因，**不得按 0 记账** |

## 5. 未决项（评审会裁定）

1. `PUTAWAY` 的 5 条 `COMPLETED` 路径（`WmToDownGoodsServiceImpl:503`、`ReceiptServiceImpl:169`、`ManyReceiptsServiceImpl:215`、`LoadCheckServiceImpl:132`、`TaskConfirmServiceImpl:141`）中，哪些算上架、哪些算内部状态推进；
2. `SYSTEM_OUT` / `SYSTEM_IN`（S1 四个动作在 `wm_ops_state_event` 里的动作码）是否也需落账本流水；
3. `TRANSFER_OUT+IN` 是否允许跨仓（当前设计只描述同仓位移）；
4. 期初回填（首次部署时 `ON_HAND = wv_stock.base_goodscount` 快照）的时点与幂等键。
