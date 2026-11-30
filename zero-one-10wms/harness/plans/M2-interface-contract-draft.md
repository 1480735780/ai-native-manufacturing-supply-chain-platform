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

- 触发点：**仓内写点 W1** = `POST /task-confirm/wave` → `WmOmQmIServiceImpl:55-77` `genWave` → `WmOmQmIMapper.xml:5-12` `waveGen`
  （`update wm_om_qm_i set wave_id=#{WaveId}, bin_sta="N", update_by/update_name/update_date`）——
  **波次生成**把任务行置为「**已分波次 / 待下架**」占用态，即占用生效时刻。
- **`bin_sta` 前置条件（出库口径，2026-11-30 21:4x 写死）**：`I`=**未分波次初值**（仓外插入）/ `N`=**已分波次待下架**（占用生效）/ `Y`=**已确认下架**。
  **与入库表 `wm_in_qm_i` 语义不同，不得混用**（入库：`N`=未上架待上架 / `I`=上架中 / `Y`=已上架）——
  权威表见 `M2-five-path-impact-list.md` §2.0、`M2-appendix-F-revision-draft.md` §二.1、`harness/evidence/M2-write-point-check-2026-11-30.md` §5。
- **仓外写点（不可埋点）**：仓内**没有** `INSERT INTO wm_om_qm_i`（全仓 0 命中），任务行由**上游 ERP / 外部系统**插入（初值 `bin_sta='I'`）。
  → 该部分只能靠**小时级对账作业**按 `wm_om_qm_i (bin_sta IN ('N','I'))` 汇总同步 `allocated_outbound_qty`（与 `wv_today_stock_move` 待下架口径同源）。
- **2026-11-30 21:1x 更正**：此前 D2 结论「`ALLOCATE` 本仓无写入点」**不成立**（该结论来自字面量 grep `insert into wm_om_qm_i`，
  漏掉了 MyBatis XML 里 `update wm_om_qm_i` 的写法）。更正后结论：**仓内可同事务埋点（W1）+ 仓外插入走对账兜底**，两条并存。
  证据：`harness/evidence/M2-write-point-check-2026-11-30.md` §1。
- 入参：`warehouse_code, location_code, pallet_id, cus_code, goods_id, qty`。
  - `location_code ← wm_om_qm_i.bin_id`（库位）；`pallet_id ← wm_om_qm_i.tin_id`（托盘）。
- 效果：余额 `allocated_outbound_qty += qty`；流水 `op_type='ALLOCATE'`。
- 幂等键：`ALLOCATE:wm_om_qm_i:<id>`。
- **禁止**：`TaskConfirmServiceImpl.batchConfirmTask`（j7 `wm-j7-outgoodsmanage`）只把 `bin_sta` 置 `'Y'` 并追加 `COMPLETED` 事件，**绝不重复触发 `ALLOCATE`**（§6.6 原文明写）。
- **禁止**：`AcceptServiceImpl:91` 的 `acceptDTO.setBinSta("N")` 写的是 `wm_in_qm_i`（收货质检行），**不是 ALLOCATE**。
- **禁止**：`S1OutboundOpsService.startOps` 读取 `wm_om_qm_i`，但其语义是「作业开始上报」`Action.STARTED`，**不等于分配**，不得当 ALLOCATE 触发点。

### 2.3 `RELEASE`（取消未下架任务 → 释放已分配量）

- 触发点：`wm_om_qm_i` 行被删除且此前 `bin_sta` 非 `'Y'`。**2026-11-30 21:1x 更正：删除路径确有 3 条载体**（原 D2「无埋点载体」不成立）：
  - **W2** `POST /task-confirm/del` → `WmOmQmIServiceImpl:79-89` `delMission` → `WmOmQmIMapper.xml:13-20`
    `delete from wm_om_qm_i where id in (...) and bin_sta="I"`（**只删 `bin_sta='I'`（未分波次初值）的行**；`'N'`（已分波次待下架）的行无此入口）。
  - **W3** `POST /out-goods-manager/remove` → `WmOmNoticeHServiceImpl:98-119` `removeNoticeH`（`@Transactional`）
    → `wmOmQmIMapper.delete(QueryWrapper.eq("om_notice_id", noticeId))` + 级联删 `wm_om_notice_i` 与单头。
  - **W4** `POST /outgoodsmanage/wm-to-down-goods/down-goods`（`downGoods`，硬删 `wm_to_down_goods`）
    与 `GET /outgoodsmanage/wm-to-down-goods/delete-down-goods`（`removeDownGoods`，`WmToDownGoodsMapper.xml:22-25` 硬删 `wm_om_qm_i`）。
- 效果：`allocated_outbound_qty -= qty`（不足则拒绝并告警，不写负数）；流水 `op_type='RELEASE'`。
- 幂等键：`RELEASE:wm_om_qm_i:<id>:<delete_seq>`。
- **仍存在的缺口（不因载体存在而消失）**：删除行无法再作配对样本，且**无权威撤销原因**（`WmToDownGoodsServiceImpl:196-211` 注释自述）
  → `RELEASE` 流水可记，**`TRANSFER_REVERT` 的原因字段仍需评审裁定（Q3）**。
- 全仓 `Action.REVERTED` 仍只出现在计数 SQL（`S1OpsStateEventWriter.java:185`），无业务代码写它 → 撤销链路无 S1 流水，M2 需自建账本流水。

### 2.4 `TRANSFER_OUT` + `TRANSFER_IN`（移位双边）

- 触发点：**j7 `WmToDownGoodsServiceImpl:422`（单条 `modifyAdPick`）与 `:439`（批量 `modifyAdPickList`）**——
  两者都写 `wm_to_down_goods` 结果（`WmToDownGoodsMapper.xml:27-50` `updateByGoodsAndOrder` / `:51+` `updateBatchByGoodsAndOrder`），
  并调用同一跃迁判定钩子 `appendDownPickEvents`（`:461-519`，跃迁 = `goods_quaok`/`down_sta`/`base_goodscount` 任一与 before 不同，`:491-496`），
  在**同一事务内**成对写两行流水（`bin_id_from` → `bin_id_to`）。
- **更正**：此前记的「`:503`」是**事件构造链**里的 `.action(...)` 行（`S1OpStateEvent.builder()` 起于 `:500`），不是 UPDATE 语句；真实 UPDATE 在 `:422` / `:439`。
  Q1 据此核实：**① 是 `TRANSFER_OUT` 的落点，但有两条 Java 写入口**（单条 + 批量），二者共用同一钩子。
- **另一条写 `goods_quaok` 的路径（T3）**：`LoadCheckMapper.xml:5-16` 一键复核
  `UPDATE wm_to_down_goods a JOIN wm_om_notice_h b ON a.order_id=b.om_notice_id SET a.goods_quaok=?, b.om_sta='复核完成'`
  → 复核**补写实际完成数量**，是 `DEDUCT` 的候选锚点（状态与数量同一条 SQL），**不是** `TRANSFER_OUT`（复核不改库位/托盘）。
- 映射：`location_code ← wm_to_down_goods.ku_wei_bian_ma`（库位）；`pallet_id ← wm_to_down_goods.bin_id_from`（托盘）。
- 效果：`ON_HAND`：源 `-qty`、目标 `+qty`；**总量守恒**（`chk_lot_qty_conserve` 兜底）。
- 幂等键：`TRANSFER_OUT:<down_id>` / `TRANSFER_IN:<down_id>`，成对出现，缺一侧即回滚。
- **不得**把 ③ `ManyReceiptsServiceImpl`（`wm_om_notice_h.om_sta` 跃迁）当移位触发点。
- **已知漂移源**：C++ 盘点调整 `wms-c4-icmanagement/dao/batch-modify-goods/DownGoodsDAO.cpp:49` 也写 `wm_to_down_goods.goods_quaok`
  （**不在 j7 钩子覆盖范围内**）→ 该路径的数量变化必须进对账漂移项并显式登记。

### 2.5 `TRANSFER_REVERT`（移位撤销）

- 触发点：未回单的 `wm_to_down_goods` 被硬删/撤销 → **W4**（`downGoods` / `removeDownGoods`，见 §2.3）。
- 效果：目标 `-qty`、源 `+qty`（与 2.4 相反）；流水 `op_type='TRANSFER_REVERT'`。
- **已知缺口（2026-11-30 更正后仍成立）**：`WmToDownGoodsServiceImpl:188-211` 的批量更新与硬删路径**刻意不写 S1 事件**
  （注释理由：删除行无法配对、缺权威撤销原因）→ **载体有（W4）、语义未闭合**：
  ① 缺权威撤销原因字段；② W4 硬删**不回填 `wm_to_up_goods`** → 撤销后账面与实物可能漂移。
  → M2 第一版建议：`TRANSFER_REVERT` 流水留空 + 显式记 `INSUFFICIENT`，并在对账中登记该漂移源（Q3 裁定项）。

### 2.6 `DEDUCT`（回单 → 真正离仓）

- 触发点（**D2 已核实的唯一落点**）：j8 `wms-j8-exportmana` `ReceiptServiceImpl.addReceipt`（`:87-94`）与 `ReceiptServiceImpl.importExcel`（`:112-130`）——**只在新增回单时写** `wm_ops_state_event`（`stage=RETURN_RECEIPT`/`entity=WM_NOTICE_CONF`）。
- 明确不埋点：`ReceiptServiceImpl.updateReceipt`（`:98-101`）、`ReceiptServiceImpl.deleteReceipt`（`:105-107`）→ 与附录 F「回单新增是唯一终态时点」一致。
- 效果：`IN_TRANSIT` 桶 `physical_qty -= qty`；流水 `op_type='DEDUCT'`。
- 幂等键：`DEDUCT:wm_notice_conf:<wm_notice_id>`。
- **禁止**：更新/删除回单不埋点（类注释已声明「新增是唯一终态时点」）。
- **Q2 白名单（2026-11-30 21:1x 已出草案）**：见 `harness/plans/M2-om-sta-whitelist-draft.md`。
  - 规则：**默认拒绝**（`om_sta` 不在白名单 → 不触发 `DEDUCT`）；白名单**配置化**（草案表 `md_om_sta_whitelist`），显式排除 `已删除`/作废/取消类。
  - 本仓可证据化的终态只有 **`复核完成`**（`LoadCheckServiceImpl:56` `OM_STA_REVIEWED`；`LoadCheckMapper.xml:13`）→ 白名单第 1 项。
  - 评审提到的「已发运 / 已回单」在本仓与 dev 库**均无证据**（dev `wm_om_notice_h` **0 行**）→ **不擅自写死为允许项**，须上游给权威枚举表。
  - **路 A（优先）**：`LoadCheckMapper.xml:5-16` 一键复核 —— **同一条 SQL 同时写实际完成数量（`a.goods_quaok`）与终态（`b.om_sta='复核完成'`）**，
    原子性最好、无乱序窗口；幂等键 `DEDUCT:<wm_notice_id>:<om_notice_item>`。
  - **路 B（补录）**：③ `ManyReceiptsServiceImpl:215` 的 `om_sta` 跃迁，**仅当**跃迁后的 `om_sta` 命中白名单才写 `DEDUCT:wm_om_notice_h:<id>`；枚举未给出前只认路 A 与 `wm_notice_conf` 一路。
  - 两表语义不同，**不可混记**（`wm_notice_conf` = 回单明细行；`wm_om_notice_h` = 出库单主表）。
  - **硬规则**：命中「作废 / 取消 / 删除」类状态**一律不扣减实物**，且**禁止「先扣后冲正」**（D3：0 容忍，漂移冻结人工处置）。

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

> 2026-11-30 D2 已把原第 1 条（五条 `COMPLETED` 路径归属）收敛为 `harness/plans/M2-five-path-impact-list.md`；
> 2026-11-30 21:1x 跨栈写入点核查后，Q1~Q5 的**事实基础已补齐**（`harness/evidence/M2-write-point-check-2026-11-30.md`），
> 其中 Q1/Q3/Q4 的既有判断**被更正**（ALLOCATE 仓内有写点、RELEASE 有载体）；第 2~4 条保持不变。

1. ~~`PUTAWAY` 的 5 条 `COMPLETED` 路径归属~~ → **已收敛**，见 `M2-five-path-impact-list.md` §3（核查结论已并入）：
   - Q1：`TRANSFER_OUT` 落点 = `WmToDownGoodsServiceImpl:422`（单条）/ `:439`（批量），共用跃迁钩子 `:461-519`；
     **待拍板**：确认双入口同钩子，且 T3 复核（`LoadCheckMapper.xml:5-16`）归 `DEDUCT` 路 A。
   - Q2：`om_sta` 白名单草案已出（`M2-om-sta-whitelist-draft.md`，默认拒绝 + 配置化）；
     **待拍板**：`复核完成` 为白名单第 1 项；**待上游提供**：`om_sta` 完整枚举表与「已发运/已回单」对应字段。
   - Q3：`RELEASE` 载体已找到（W2/W3/W4）→ 补埋点可闭合；
     **待拍板**：`TRANSFER_REVERT` 第一版留空 + 显式 `INSUFFICIENT` + 撤销不回填库存的漂移登记。
   - Q4：`ALLOCATE` 仓内写点已找到（W1 `waveGen`）；
     **待拍板**：仓内同事务埋点 + 仓外小时级对账兜底，两条并存。
   - Q5（2026-11-30 21:4x 新增）：**渠道验收线分两档** ——
     **待拍板**：确认「≥95% = 初版映射规则表准入线（进影子模式）」与「≥98% / ≥99% = TBD-3 切硬预留退出线」**两档并存**，
     并把 `S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md` §7 第 3 条的「待同步」改读为两档口径；
     落点：`M2-outbound-01-channel-mapping-rulesheet.md` §7（§7.1 初版导入 / §7.2 TBD-3 切硬预留）、`s1-channel-mapping-acceptance.md` §5.0。
2. `SYSTEM_OUT` / `SYSTEM_IN`（S1 四个动作在 `wm_ops_state_event` 里的动作码）是否也需落账本流水；
3. `TRANSFER_OUT+IN` 是否允许跨仓（当前设计只描述同仓位移）；
4. 期初回填（首次部署时 `ON_HAND = wv_stock.base_goodscount` 快照）的时点与幂等键。
