# M2 触发点只读影响面清单（D2 交付物，2026-11-30）

> 状态：**冻结前材料，未实施**。本清单是 D2「先出 j6/j7 五条路径只读影响面清单，核对后终签」的直接交付物。
> 方法：只读源码 + 只读数据库探针，**未改任何业务代码**，未落任何迁移。
> 依据：设计文档 §6.6 附录 F（7 类操作与触发点）、§3.1(2)（账本 DDL）、§6.1（全局锁序）。
> 关联：`harness/plans/M2-interface-contract-draft.md`（触发点契约）、`harness/plans/M2-ledger-ddl-mysql-draft.sql`、
> `harness/plans/M2-state-machine-draft.md`、`harness/plans/M2-reconciliation-sql-draft.sql`、`harness/evidence/M2-freeze-pre-review.md`。
> 行号以 2026-11-30 的 `main` 为准，实施时须复核。

## 0. 结论速览（评审会可直接照此终签）

| # | 路径 | 表 | 业务语义 | 是否落账本 | 建议归类 |
|---|---|---|---|---|---|
| ① | `WmToDownGoodsServiceImpl:422` / `:439`（跃迁钩子 `:461-519`） | `wm_to_down_goods` | 下架明细**结果更新**（数量/状态跃迁） | **是** | `TRANSFER_OUT` 侧触发点（**2026-11-30 21:1x 更正，21:5x 精确化**：`:503` 是事件构造链里的 `.action(...)` 行（`builder()` 起于 `:500`），真实 UPDATE 在 `:422`/`:439`） |
| ② | `ReceiptServiceImpl:169` | `wm_notice_conf` | 回单**新增** | **是** | `DEDUCT` 唯一落点 |
| ③ | `ManyReceiptsServiceImpl:215` | `wm_om_notice_h` | 回单**状态跃迁**（`om_sta`） | **否**（暂不落） | 待定「回单完成」字面量白名单后再判 |
| ④ | `LoadCheckServiceImpl:132` | `wm_om_notice_h` | 复核完成（`OM_STA_REVIEWED`） | **否** | 内部状态推进 |
| ⑤ | `TaskConfirmServiceImpl:141` | `wm_om_qm_i` | 出库任务确认（`bin_sta='Y'`） | **否** | 出库任务确认（§6.6 明写不得重复 `ALLOCATE`） |

**额外结论（不在 5 条之列，但影响 D2 终签）**

- `PUTAWAY` 唯一落点已锁定：j6 `ToShelvesServiceImpl.batchShelf`（写 `wm_to_up_goods`）。
- `ALLOCATE` 仓内**有真实写入点**（W1）：`POST /task-confirm/wave` → `WmOmQmIServiceImpl.genWave:55-77` → `WmOmQmIMapper.xml:5-12`
  `update wm_om_qm_i set wave_id=?, bin_sta="N"`（波次生成 = 任务行进入「未上架/待下架」占用态）→ M2 可同事务埋点；
  **仓外插入**（无 `INSERT INTO wm_om_qm_i`，行由上游 ERP 写入，初值 `bin_sta='I'`）只能靠**小时级对账作业**按
  `wm_om_qm_i (bin_sta IN ('N','I'))` 汇总同步 `allocated_outbound_qty`。
  **2026-11-30 21:1x 更正**：本行原记「本仓没有写入点」**不成立**（原判据只 grep 了 `insert into wm_om_qm_i`，漏掉 MyBatis XML 的 `update`）。
- `RELEASE` / `TRANSFER_REVERT` **有载体但语义未闭合**：删除路径共 3 条载体 W2/W3/W4（详见 §2.3）；
  `TRANSFER_REVERT` 侧（W4 硬删）**缺权威撤销原因**且**不回填 `wm_to_up_goods`** → 载体在、语义缺，评审会需裁定是否补原因字段。
- 全仓 `Action.REVERTED` **只出现在计数 SQL 里**，没有任何业务代码写它 → 撤销链路无流水。

## 1. 五条 `COMPLETED` 路径逐条影响面

### ① `WmToDownGoodsServiceImpl:422` / `:439`（跃迁钩子 `:461-519`）—— 下架明细结果更新

- **更正（2026-11-30 21:1x）**：本节原记 `:503`，那是**事件构造链**里的 `.action(S1EventType.Action.COMPLETED)` 行（`S1OpStateEvent.builder()` 起于 `:500`），不是 UPDATE 语句；两个 `update*` 方法体分别在 `:416`（`modifyAdPick`）/ `:432`（`modifyAdPickList`）。
  真实写点为 **`:422` `modifyAdPick`（单条 → `updateByGoodsAndOrder`）** 与 **`:439` `modifyAdPickList`（批量 → `updateBatchByGoodsAndOrder`）**，
  二者共用跃迁钩子 `appendDownPickEvents`（`:461-519`）。→ **Q1 的答案：① 是 `TRANSFER_OUT` 落点，但有两条 Java 写入口。**

- 文件：`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/service/impl/WmToDownGoodsServiceImpl.java`
- 事件字段：`stage=DOWN_PICK`、`entity=WM_TO_DOWN`、`entityType` 来自实体注解。
- 实体表：`wm_to_down_goods`（`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/entity/WmToDownGoods.java:23` `@TableName("wm_to_down_goods")`）。
- 写事件条件：**`goods_quaok` / `down_sta` / `base_goodscount` 三者任一真实跃迁**；三者全等则跳过（`WmToDownGoodsServiceImpl.java:491-496`）。
- 事件内容：`entityId=row.getId()`、`orderId=row.getOrderId()`、`cusCode=row.getCusCode()`、`bizSeq="ds=…|qk=…"`、`totalQty=parseDecimal(afterBaseGoodscount)`。
- 影响面判断：这是「下架动作完成后，明细行被回填实数与状态」，**属于移位出库的来源侧结果**，对应附录 F 的 `TRANSFER_OUT`；**不是 `DEDUCT`**（`DEDUCT` 的语义是货真正离仓，由回单承担）。
- 同文件的两处**刻意不埋点**（必须写进评审结论，否则 M2 会漏冲销）：
  - `WmToDownGoodsServiceImpl.java:188-194` `batchUpdateDownGoods`（批量更新）不写事件；
  - `WmToDownGoodsServiceImpl.java:196-211` `downGoods` / `removeDownGoods`（**硬删** `wm_to_down_goods`，同时 `wm_om_qm_i` 删除见 `zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/resources/mapper/WmToDownGoodsMapper.xml:23`）不写事件。
- 注释给出的理由：删除行无法配对、缺少权威撤销原因。
- **M2 缺口（2026-11-30 21:1x 更正）**：硬删/撤销路径**有载体（W4，见 §2.3）但语义未闭合** ——
  缺权威撤销原因字段，且硬删 `wm_to_down_goods` **不回填 `wm_to_up_goods`**（账面漂移）。候选方案（评审会 Q3 裁定）：
  1. 在 `WmToDownGoodsServiceImpl.removeDownGoods` 内补写 `wm_ops_state_event`（`Action.REVERTED` 或新增动作码），并补记原因；
  2. 或先以「撤销只能人工对账处置」落地，`TRANSFER_REVERT` 流水在 M2 第一版留空并显式记 `INSUFFICIENT`（**当前建议**）；
  3. 无论哪条，撤销后不回填上架侧数量这一漂移源必须进对账登记。
  **在裁定前，不得声称「7 类操作已闭合」。**

### ② `ReceiptServiceImpl:169` —— 回单新增（`DEDUCT` 唯一落点）

- 文件：`zero-one-10wms/wms-java/wms-j8-exportmana/src/main/java/com/zeroone/star/exportmana/service/impl/ReceiptServiceImpl.java`
- 事件字段：`stage=RETURN_RECEIPT`、`entity=WM_NOTICE_CONF`。
- 实体表：`wm_notice_conf`（`zero-one-10wms/wms-java/wms-j8-exportmana/src/main/java/com/zeroone/star/exportmana/entity/Receipt.java:15` `@TableName("wm_notice_conf")`）。
- 埋点范围：**只在新增时写** —— `ReceiptServiceImpl.java:87-94` `addReceipt` 与 `ReceiptServiceImpl.java:112-130` `importExcel`（逐行 insert 后各写一次）。
- 明确不埋点：`ReceiptServiceImpl.java:98-101` `updateReceipt`、`ReceiptServiceImpl.java:105-107` `deleteReceipt`。
- 影响面判断：与附录 F「回单新增是库存真正离仓的唯一终态时点 `DEDUCT`；更新/删除不埋点」**完全一致** → 评审可直接确认 ② 为 `DEDUCT` 落点，幂等键 `DEDUCT:wm_notice_conf:<wm_notice_id>`。

### ③ `ManyReceiptsServiceImpl:215` —— 回单状态跃迁（`wm_om_notice_h`）

- 文件：`zero-one-10wms/wms-java/wms-j8-exportmana/src/main/java/com/zeroone/star/exportmana/service/impl/ManyReceiptsServiceImpl.java`
- 事件字段：`stage=RETURN_RECEIPT`、`entity=WM_OM_NOTICE`。
- 实体表：`wm_om_notice_h`（`zero-one-10wms/wms-java/wms-j8-exportmana/src/main/java/com/zeroone/star/exportmana/entity/ManyReceipts.java` `@TableName(value="wm_om_notice_h")`）。
- 埋点范围：**更新 `om_sta` 的跃迁**（`ManyReceiptsServiceImpl.java:151-181` `updateListManyReceipts`，按 `id` 升序固定加锁、只对 `om_sta` 变化的行写事件）。
- 类注释（`ManyReceiptsServiceImpl.java:136-144`）明确：「代码库无回单完成字面量，只断言状态跃迁，不断言已回单完成」。
- 影响面判断：**不能直接当 `DEDUCT` 触发点** —— 状态跃迁既可能是「已完成」也可能是「取消/退回」，且缺少字面量白名单。
- 评审会需裁的一个子项（本清单新提）：**「回单完成」的 `om_sta` 字面量白名单**。
  - 若能确定白名单 → ③ 在白名单命中时才写 `DEDUCT:wm_om_notice_h:<id>`，与 ② 双路并存；
  - 若不能确定 → ③ 只作为状态推进事件，**不落账本**，`DEDUCT` 只认 ②。
  - 无论哪种，`wm_om_notice_h` 与 `wm_notice_conf` **不可混记**（两表语义不同，见 ② 的 `wm_notice_conf`）。

### ④ `LoadCheckServiceImpl:132` —— 复核完成

- 文件：`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/service/impl/LoadCheckServiceImpl.java`
- 事件字段：`stage=LOAD_RECHECK`、`entity=WM_OM_NOTICE`；表 `wm_om_notice_h`。
- 行为：把 `om_sta` 置 `OM_STA_REVIEWED`（复核完成）。
- **新增事实（2026-11-30 21:1x 跨栈核查）**：`LoadCheckMapper.xml:5-16` 的复核是**一条 JOIN UPDATE**：
  `UPDATE wm_to_down_goods a JOIN wm_om_notice_h b ON a.order_id=b.om_notice_id SET a.goods_quaok=?, b.om_sta='复核完成'`
  → **同一条 SQL 同时写「实际完成数量」与「终态」** → 这是 `DEDUCT` **原子性最好的锚点**（路 A，见 Q2 白名单草案）。
  它**不是** `TRANSFER_OUT`（复核不改库位/托盘，只补写数量与状态）。
- 影响面判断：**复核状态推进本身不落 `TRANSFER_OUT`/`TRANSFER_IN`**；但作为 `DEDUCT` 的路 A 锚点，**建议纳入终签范围**（Q2）。
- 可复用的价值：可作为 TBD-3 抽检样本的「已复核」信号（抽检框里优先取已复核单），但与账本无关。

### ⑤ `TaskConfirmServiceImpl:141` —— 出库任务确认

- 文件：`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/service/impl/TaskConfirmServiceImpl.java`
- 事件字段：`stage=TASK_CONFIRM`、`entity=WM_OM_QM_I`；表 `wm_om_qm_i`。
- 行为：`batchConfirmTask`（`TaskConfirmServiceImpl.java:127-147`，`@Transactional`）只做 `wrapper.in("id", ids).set("bin_sta", BIN_STA_CONFIRMED)`（`'Y'`），**已 `'Y'` 的行跳过**。
- 影响面判断：**出库任务确认，不是分配时点** → **不落账本**。
- 约束：§6.6 明写「此处不得重复触发 `ALLOCATE`」；同文件 `TaskConfirmServiceImpl.java:86` / `:112` 的 `ASSIGNED`（派工）同样不落账本。

## 2. 五条路径之外的必要落点（终签必须一起看）

### 2.0 `bin_sta` 枚举**分表写死**（防 F-039 开发把出库 `I`/`N` 写反 · 2026-11-30 21:4x）

> `wm_om_qm_i`（**出库**任务表）与 `wm_in_qm_i`（**入库**验收表）**同名列 `bin_sta`、字母语义不同**。
> F-039 开发**必须按表取枚举**，不得照搬另一张表的映射。权威证据：`harness/evidence/M2-write-point-check-2026-11-30.md` §5（分表写死版）。

**出库任务表 `wm_om_qm_i`（j7-outgoodsmanage）**

| 值 | 语义（写死） | 产生方式 | 证据 |
|---|---|---|---|
| `I` | **未分波次 / 待拣货初值**（仓外 INSERT 写入，**本仓无写入点**） | 上游 ERP / 外部系统 | 仓内只有读：看板 `WmOmQmIServiceImpl:40`（`pick` 口径）、W2 删除条件 `WmOmQmIMapper.xml:19` `and bin_sta="I"`；全仓 `update … set bin_sta='I'` **0 命中** |
| `N` | **已分波次 / 待下架**（占用生效态） | 仓内 W1 | `WmOmQmIMapper.xml:7` `waveGen` → `set wave_id=#{WaveId}, bin_sta="N"`（`WmOmQmIServiceImpl.genWave:55-77`，入口 `POST /task-confirm/wave`）；看板 `cur_pick` = `bin_sta='N'`（`WmOmQmIServiceImpl:76`） |
| `Y` | **已确认下架**（终态；**不是「已上架」**） | 仓内 W5 | `TaskConfirmServiceImpl:61` `BIN_STA_CONFIRMED="Y"`、`:134` `set("bin_sta","Y")`（入口 `POST /task-confirm/confirm-task`）、`:58` 注释「取 `Y` 表示该行已确认下架」；`S1OutboundOpsService:165-167` 守卫「已是 Y 不能再上报作业开始」 |

**入库验收表 `wm_in_qm_i`（j6-stockln / j3-daycheck / j1-dashboard）**

| 值 | 语义（写死） | 产生方式 | 证据 |
|---|---|---|---|
| `N` | **未上架 / 待上架** | 仓内写入 | `AcceptServiceImpl:91` `acceptDTO.setBinSta("N")`；`ToShelvesServiceImpl:167` `toShelves.setBinSta("N")`；看板 `WmInQmIServiceImpl:41` `to_up` = `bin_sta='N'`；巡检 `NoUpMapper.xml:100` `bin_sta='N' OR IS NULL` |
| `I` | **上架中**（**本仓无写入点**，仅展示/口径） | 上游或本仓未覆盖流程 | `NoUpMapper.xml:64` 三态「N=未上架 / I=上架中 / Y=已上架」；`NoUpMapper.xml:78`「上架中 'I' 不计入」未上架口径；前端 `GoodsReceivePage.vue:109`、`receied-unlisted-stock/index.vue:52`、`received-unsold/index.vue:62` 映射 `I → 上架中` |
| `Y` | **已上架**（终态） | 仓内写入 | `ToShelvesServiceImpl:302` `updateWrapper.set("bin_sta","Y")`（`batchShelf:259-308`，同事务写 `wm_to_up_goods` = **PUTAWAY 落点**）；`:86` 查询排除 `Y`；`:266` 跳过已上架行 |

**两表对照（写反高发点）**

| 字母 | 入库 `wm_in_qm_i` | 出库 `wm_om_qm_i` | 冲突提示 |
|---|---|---|---|
| `N` | 未上架 / **待上架** | 已分波次 / **待下架** | 方向相反 |
| `I` | **上架中** | **未分波次初值** | **同字母异义** |
| `Y` | **已上架** | **已确认下架** | 同字母、方向相反 |

- **待下架区间 = `bin_sta IN ('N','I')`**（出库口径）：`S1OpsQueryMapper:36,43`、`S1OpsSnapshotVO:43`、视图 `wv_today_stock_move` 同口径 → 与 M2 账本 `allocated_outbound_qty` 同源，可直接对账。
- **出库 `I` 与 `N` 不可互换**：W2（`POST /task-confirm/del`）**只删 `bin_sta='I'`** → 已分波次（`N`）的任务**没有取消入口**（除 W3/W4 级联硬删）。
- C++ 栈 `bin_sta` **0 命中** → 不参与两表状态机。

### 2.1 `PUTAWAY` 唯一落点（已锁定）

- 文件：`zero-one-10wms/wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/service/impl/ToShelvesServiceImpl.java:257-299` `batchShelf(List<String> ids)`（`@Transactional`）。
- 幂等：先 `wmToUpGoodsMapper.selectCount(new QueryWrapper<WmToUpGoods>().eq("wm_to_up_id", item.getId()))` 查重 → **天然幂等键 `wm_to_up_id`**（账本幂等键 `PUTAWAY:wm_to_up_goods:<id>` 与之同源）。
- 字段映射（D1 的直接证据）：
  - `up.setKuWeiBianMa(item.getBinId())` → **`ku_wei_bian_ma` = 库位**（源 `wm_in_qm_i.bin_id`）；
  - `up.setBinId(item.getTinId())` → **`bin_id` = 托盘**（源 `wm_in_qm_i.tin_id`）；
  - `up.setGoodsBatch(item.getGoodsBatch())`、`up.setGoodsProData(item.getProData())`；
  - `up.setBaseGoodscount(baseInGoodscount 或 qmOkQuat)`、`up.setGoodsQua(qmOkQuat 或 imQuat)`。
- 事务后续：把 `wm_in_qm_i.bin_sta` 置 `'Y'`。
- 注意：实体 `ToShelves` 的 `@TableName` 是 **`wm_in_qm_i`**（收货质检行），不是独立上架表。

### 2.2 `ALLOCATE`：仓内有写点，仓外插入走对账（**2026-11-30 21:1x 更正**）

- **更正**：本节原标题「`ALLOCATE` 在本仓无写入点」**不成立**。原判据 `grep "insert into wm_om_qm_i"` 全仓 0 命中，
  只证明了「没有 insert」，却漏掉了 MyBatis XML 里 `update wm_om_qm_i` 的写法。跨栈核查证据：
  `harness/evidence/M2-write-point-check-2026-11-30.md` §1。
- **仓内写点 W1（可同事务埋点）**：
  - `zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/resources/mapper/WmOmQmIMapper.xml:5-12` `waveGen`
    → `update wm_om_qm_i set wave_id=#{WaveId}, bin_sta="N", update_by=#{username}, update_name=#{realname}, update_date=#{updateTime}`
  - 服务：`WmOmQmIServiceImpl.java:55-77` `genWave`；入口：`POST /task-confirm/wave`（`TaskConfirmController.java:74-79`）。
  - 语义：**波次生成 = 任务行进入「已分波次 / 待下架」占用态**（出库 `bin_sta` 置 `'N'`，看板 `cur_pick` 同口径；**别与入库表 `wm_in_qm_i` 的 `N`=未上架 混用**，见 §2.0）→ 即占用生效时刻。
- **仓外写点（不可埋点）**：仓内确无 `INSERT INTO wm_om_qm_i`；任务行由**上游 ERP / 外部系统**插入（`iom_notice_item` 关联 `wm_om_notice_i.id`，初值 `bin_sta='I'`）。
  → 该部分只能靠**小时级对账作业**按 `wm_om_qm_i (bin_sta IN ('N','I'))` 聚合同步 `allocated_outbound_qty`（与 `wv_today_stock_move` 待下架口径同源）。
- 影响面判断：**仓内同事务埋点 + 仓外对账兜底，两条并存**（评审会 Q4 裁定项，建议按此签）。
- 另需澄清：`zero-one-10wms/wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/service/impl/AcceptServiceImpl.java:91` 的 `acceptDTO.setBinSta("N")` 写的是 `wm_in_qm_i`（收货质检），**不是 `ALLOCATE`**。
- 另需澄清：`S1OutboundOpsService.startOps` 读取 `wm_om_qm_i` 但属 `STARTED` 语义，**不等于分配**，不得当 `ALLOCATE`。

### 2.3 `RELEASE` / `TRANSFER_REVERT`：载体存在，语义未闭合（**2026-11-30 21:1x 更正**）

- **更正**：原标题「无埋点载体」**不成立** —— `wm_om_qm_i` 的删除路径共 3 条载体（证据：`harness/evidence/M2-write-point-check-2026-11-30.md` §1）：

  | 载体 | 入口 | 语句 | 释放语义 |
  |---|---|---|---|
  | W2 | `POST /task-confirm/del` | `WmOmQmIMapper.xml:13-20` `delete ... where id in (...) and bin_sta="I"` | 取消**未分波次任务**（出库 `I` = 未分波次初值，**不是「上架中」**——「上架中」是入库表 `wm_in_qm_i` 的 `I`，见 §2.0）；**`bin_sta='N'`（已分波次待下架）的行无删除入口** → 非完整释放路径 |
  | W3 | `POST /out-goods-manager/remove` | `WmOmNoticeHServiceImpl.java:115` `wmOmQmIMapper.delete(... om_notice_id)`（级联删明细与单头） | 按单号撤销出库通知单 |
  | W4 | `POST /outgoodsmanage/wm-to-down-goods/down-goods`、`GET .../delete-down-goods` | `WmToDownGoodsMapper.xml:15-21` / `:22-25` 硬删 | 硬删下架明细/任务 |

- **语义缺口（仍然成立）**：① 删除行无法再作配对样本；② **无权威撤销原因**（`WmToDownGoodsServiceImpl.java:196-211` 注释自述「没有权威的『撤销原因』可供落 REVERTED 语义」）；
  ③ W4 硬删 `wm_to_down_goods` **不回填 `wm_to_up_goods`** → 撤销后账面与实物可能漂移，须在 M2 对账中显式登记。
- `Action.REVERTED` 在全仓只出现在 `zero-one-10wms/wms-java/wms-common/src/main/java/com/zeroone/star/project/s1/event/S1OpsStateEventWriter.java:185` 的**计数 SQL** 里（用于推导 `attempt_seq`），没有任何业务代码写它（此条不变）。
- 结论：`RELEASE` 流水**可闭合**（载体明确）；`TRANSFER_REVERT` 在 M2 第一版**仍需显式记为未闭合**（缺原因字段 + 不回填库存），不得靠「事件表有 REVERTED 计数」反推存在业务写入。

### 2.4 其它只读确认（用于排除误挂）

- `STARTED` 只有 `zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/s1/service/S1OutboundOpsService.java:111-` `startOps` 写；守卫：`bin_sta='Y'` 拒绝再上报开始（`:165-167`）、`entityType × stage` 交叉校验（`:145-152`）→ **不是 `ALLOCATE`，不落账本**。
- `S1GrayHoldService` 明确不写业务主表也不写 `wm_ops_state_event`（`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/s1/service/S1GrayHoldService.java:34`）→ M1a 受理端点与账本无关。
- 在途口径实现：`zero-one-10wms/wms-java/wms-j7-outgoodsmanage/src/main/java/com/zeroone/star/outgoodsmanage/s1/mapper/S1OpsQueryMapper.java:49-62` 用 `NOT EXISTS (SELECT 1 FROM wm_notice_conf c WHERE c.wm_notice_id = d.order_id)` 判未回单 → 与 RECON_3 一致。
- 库存视图 `wv_stock`（`zero-one-10wms/wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/entity/WvStock.java`）**没有 `goods_batch`**（只有 `goods_pro_data`）→ 批次级余额不能只靠库存视图，须以 `wm_to_up_goods.goods_batch` 为准。

## 3. 终签时需要评审会回答的问题（本清单收敛为 5 条 · 2026-11-30 21:1x 已补核查结论）

| # | 问题 | 核查结论（2026-11-30，证据 `harness/evidence/M2-write-point-check-2026-11-30.md`） | 评审会需拍板的点 |
|---|---|---|---|
| Q1 | ① 是否作为 `TRANSFER_OUT` 的唯一触发点？ | **是，但有两条 Java 写入口**：`:422`（单条 `modifyAdPick`）/ `:439`（批量 `modifyAdPickList`），共用跃迁钩子 `:461-519`；原记的 `:503` 是事件构造链里的 `.action(...)` 行（`builder()` 起于 `:500`）不是 UPDATE。另有 T3 复核路径也写 `goods_quaok`（属 `DEDUCT` 路 A，不属移位） | 确认「① 为 `TRANSFER_OUT` 落点（双入口同钩子）」+ 确认 T3 归 `DEDUCT` 路 A |
| Q2 | ③ 的「回单完成」`om_sta` 白名单能否给出？ | 白名单草案已出：`harness/plans/M2-om-sta-whitelist-draft.md`。本仓可证据化终态**只有 `复核完成`**；「已发运/已回单」在代码与 dev 库**均无证据**（dev `wm_om_notice_h` **0 行**，无法反推枚举） | 确认「默认拒绝 + 配置化白名单」；确认 `复核完成` 为白名单第 1 项（方案 A）；**上游需提供** `om_sta` 完整枚举表及「已发运/已回单」对应字段 |
| Q3 | `RELEASE` / `TRANSFER_REVERT` 补埋点还是显式未闭合？ | `RELEASE` **有 3 条载体**（W2 `delMission` / W3 `removeNoticeH` / W4 硬删）→ 可闭合；`TRANSFER_REVERT` 载体有（W4）但**缺权威撤销原因**且**硬删不回填 `wm_to_up_goods`**（账面漂移）→ 语义未闭合 | 确认 `RELEASE` 在 W2/W3/W4 补埋点；确认 `TRANSFER_REVERT` 第一版留空 + 显式 `INSUFFICIENT` + 漂移源进对账登记 |
| Q4 | `ALLOCATE` 读取入口补写还是只做期初回填与对账？ | **既有结论更正**：仓内**有**写点 **W1**（`POST /task-confirm/wave` → `waveGen` 置 `bin_sta='N'`）；仓外**无 insert**（行由上游插入，初值 `bin_sta='I'`） | 确认「仓内同事务埋点（W1）+ 仓外小时级对账兜底」两条并存 —— 仓内部分**无需等 S3**，与评审「不强造假入口」的方向不冲突 |
| Q5 | 渠道映射验收线**分两档**（初版导入 vs TBD-3 切硬预留）是否认可？ | 两个数字**不冲突**，出处不同、阶段不同：**≥95%** = 业务交回**初版映射规则表**的**准入线**（进影子模式；出处：原型 v3.1 冷启动 Modal `channel_code ≥95%`，v2.3-rc1 §7 第 3 条登记为待同步）；**≥98% / ≥99%** = **TBD-3 从影子切硬预留的退出线**（v2.3-rc1 §4.2，200 单分层抽检 + 连续 7 天影子）。「80 单高门槛 → 允许错判 0」在两档中**数学同源**（80 单 ≥99% 本就 = 0 错判） | 确认「两档并存」并**把 v2.3-rc1 §7 第 3 条的「待同步」改读为两档口径**；外发清单已按此拆成 §7.1 / §7.2，见 `M2-outbound-01-channel-mapping-rulesheet.md` §7 与 `s1-channel-mapping-acceptance.md` §5.0 |

## 4. 未做与边界

- 本清单**未改任何业务代码**，未落任何迁移，未建任何账本表。
- 行号基于 2026-11-30 `main`；实施前须按实际分支复核。
- 只读探针结果见 `harness/evidence/M2-freeze-pre-review.md` 与 `harness/plans/M2-reconciliation-sql-draft.sql` 实测记录。
