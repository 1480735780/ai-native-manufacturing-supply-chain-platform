# M2 库存账本状态机（草案 v0.1）

> 状态：**冻结前材料，未实施**。描述余额行的桶、合法迁移、不变量与对账/冻结状态，
> 不写实现细节。依据设计文档 §3.1(2)、§6.6 附录 F、§6.1 锁序契约。
> 落位：MySQL `zo_wms.s1_stock_lot_balance` / `s1_stock_reservation_ledger`（wms-j6）。

## 1. 两个桶（`storage_bucket`）

| 桶 | 含义 | 主要数量列 | 进入条件 | 离开条件 |
|---|---|---|---|---|
| `ON_HAND` | 库内可用实物 | `physical_qty` | `PUTAWAY` 落库 | `TRANSFER_OUT`（移位出）/ 期初回填反向 |
| `IN_TRANSIT` | 已下架、未回单 | `physical_qty` | `TRANSFER_IN` 或下架任务完成 | `DEDUCT`（回单）或 `TRANSFER_REVERT` |

**不变量 I-1**：`IN_TRANSIT` 行**不得**持有预留（`reserved_high_qty = reserved_mid_qty = locked_temp_qty = 0`），因为已有下架任务接管。
**不变量 I-2**：`ON_HAND + IN_TRANSIT` 的 `physical_qty` 之和 = 该仓该批次的实物总量，且 `TRANSFER_OUT/IN` 只做仓内搬运，不改变总量。

## 2. 余额行的四类占用量

| 列 | 语义 | 谁能改 |
|---|---|---|
| `physical_qty` | 实物数量 | `PUTAWAY/DEDUCT/TRANSFER_*`；S1 动作**永不改** |
| `allocated_outbound_qty` | 已被待下架任务占用 | `ALLOCATE`(+) / `RELEASE`(-) / `DEDUCT`(-) |
| `reserved_high_qty` | 高门槛渠道预留 | 仅 M3 `live` 的 `TTL_*` / 高门槛动作 |
| `reserved_mid_qty` | 中门槛/一般预留 | 同上（`GRAY_CLEARANCE_TRANSFER` 等） |
| `locked_temp_qty` | 低可信临时锁 | 仅 `LOW_TRUST_TEMP_LOCK`（M3） |

**不变量 I-3（守恒）**：`reserved_high + reserved_mid + locked_temp + allocated_outbound ≤ physical_qty`（DDL `chk_lot_qty_conserve` 兜底；越界即拒绝写入并回滚业务事务）。
**不变量 I-4（非负）**：任何数量列 `< 0` 都是非法状态（`chk_lot_qty_non_neg`），出现即视为数据事故，冻结该仓账本。
**不变量 I-5（高门槛隔离）**：`is_high_gate=true` 的预留写流水时 `channel_code` 不得为 `UNKNOWN`。

## 3. 操作 → 迁移表（M2 范围只含前六类）

| 操作 | 桶/列迁移 | 允许前置 | 事务边界 |
|---|---|---|---|
| `PUTAWAY` | `ON_HAND.physical += q` | 业务上架记录未回滚 | 与 `wm_to_up_goods` 同事务 |
| `ALLOCATE` | `allocated_outbound += q` | 任务行 `bin_sta IN ('N','I')` 且未重复 | 与 `wm_om_qm_i` 生成同事务 |
| `RELEASE` | `allocated_outbound -= q` | 该任务未 `'Y'` 确认 | 与删除同事务 |
| `TRANSFER_OUT` | `ON_HAND.physical -= q` | 目标批次尚未 `DEDUCT` | 与 `wm_to_down_goods` 同事务 |
| `TRANSFER_IN` | `IN_TRANSIT.physical += q` | 与 OUT 成对 | 同上（缺一侧回滚） |
| `TRANSFER_REVERT` | `IN_TRANSIT.physical -= q`、`ON_HAND.physical += q` | 未回单 | 与撤销同事务 |
| `DEDUCT` | `IN_TRANSIT.physical -= q`、`allocated_outbound -= q`（若未释放） | 回单为新增（非更新/删除） | 与 `wm_notice_conf` / `wm_om_notice_h` 同事务 |
| `SYSTEM_*`（S1 动作） | 只动 `reserved_*` / `locked_temp` / `promo_lock_until` | M3 `live` + ExecGrant | 与动作执行同事务 |

## 4. `reconcile_status` 状态机（余额行级）

```
NORMAL ──任一 RECON 出现 DRIFT──▶ DRIFT ──人工处置 + 连续 2 次全 OK──▶ NORMAL
   ▲                                                                  │
   └──────────────── 评审会可通过的「回退演练」专用路径 ◀───────────────┘
```

- `NORMAL`：允许账本写入。
- `DRIFT`（写库值 = `'DRIFT_FROZEN'`）：**拒绝所有账本写入**；只允许对账查询与 `RECONCILE_FIX` 流水。
- 解冻：人工确认后按窗口重跑 RECON_1/2/3 + 守恒自检，**连续 2 次**全 `MATCH` 才回到 `NORMAL`（与 §4.1 降级总闸同构滞回）。
- 对账结论**不另建表**：状态写回 `s1_stock_lot_balance.reconcile_status`，明细进 `s1_stock_reservation_ledger(op_type='RECONCILE_FIX')`。

## 5. 取消与冲销

- `RELEASE` 与 `TRANSFER_REVERT` 是**唯一两种「反向」操作**，其余操作不可就地编辑（账本只增不改）。
- 数量写错只能通过「对冲流水 + 修正」两步处理，禁止 `UPDATE ... SET physical_qty=...` 直改。
- `DEDUCT` 之后发现异常（回单撤销）：走人工冲销，生成 `RECONCILE_FIX` 流水并强制一次全量对账，**不得**静默回滚。

## 6. 与 M1b/M3 的边界

- M1b（轴四影子）**不写账本**：影子卡只留痕，`executable=false`，`MANUAL_ONLY`。
- M3 才允许 `SYSTEM_*` 动 `reserved_*`；在此之前 `TTL_RELEASE` 等动作一律 `dry_run`。
- 期初回填（`ON_HAND = wv_stock.base_goodscount` 快照）需单独评审：时点、幂等键、是否允许在 `DRIFT` 状态执行。

## 7. 待评审会裁定

1. `IN_TRANSIT` 是否需要预留列（当前 I-1 规定恒 0）；
2. 守恒校验是否要允许「超发负库存」的历史脏数据一次性豁免（建议不允许，走人工修正）；
3. `TRANSFER_*` 是否需要独立的 `transfer_group_id` 以保证双边原子性可审计；
4. 解冻的「连续 2 次」是否按对账作业次数还是按自然日计。
