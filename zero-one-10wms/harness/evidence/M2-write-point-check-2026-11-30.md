# M2 跨栈写入点核查证据（2026-11-30）

> 目的：回应评审 2026-11-30 的核查要求 ——「Ran check `wm_om_qm_i` write points across Java, C++, and SQL procedures」，
> 并为 Q1~Q5 终签提供**可复核的写入点事实**。
> 范围：`wm_om_qm_i`（出库待下架任务）、`wm_to_down_goods`（下架明细）、`wm_om_notice_h`（出库通知单头）三张表的**写路径**。
> 方法：仓库全量 grep（Java / C++ / SQL / 视图）+ dev 库 `information_schema` 只读查询。
> 边界：**只读核查，未改任何业务代码，未写 M2 实施代码**。

---

## 0. 结论摘要（含对既有 D2 结论的更正）

| 结论 | 既有 D2 判断（2026-11-30 20:2x） | 本次核查实测 | 处置 |
|---|---|---|---|
| `ALLOCATE` 是否有本仓写入点 | **无**（`insert into wm_om_qm_i` 全仓 0 命中） | **有**：`POST /task-confirm/wave` → `update wm_om_qm_i set wave_id=?, bin_sta='N'` | **更正**：ALLOCATE 存在仓内真实写点（W1），M2 可同事务埋点；仓外插入（`bin_sta='I'`）仍需对账兜底 |
| `RELEASE` 是否有埋点载体 | **无**（`Action.REVERTED` 只在计数 SQL） | **有 3 条删除路径**：W2 `delMission`、W3 `removeNoticeH`、W4 `removeDownGoods`/`downGoods` | **更正**：RELEASE 有真实载体（删除行 = 占用释放），但「撤销原因」仍缺失（源码注释自述） |
| `TRANSFER_REVERT` 是否有载体 | **无** | W4 有（硬删 `wm_to_down_goods` + `wm_om_qm_i`），但**不回填上架侧数量** | **部分更正**：有载体、无原因、不回填库存 → 显式未闭合 |
| C++ 栈是否写这些表 | 未查 | **0 处**：`wm_om_qm_i`/`wm_om_notice_h` 在 `wms-cpp` 全栈 0 命中 | C++ 只碰 `wm_to_up_goods` / `wm_to_down_goods`（盘点调整） |
| DB 侧是否有过程/触发器写这些表 | 未查 | **7 个存储过程、0 个触发器**，无一写 `wm_om_qm_i`；`update_rp_period_in_out` 只**读** `wm_to_down_goods`/`wm_to_up_goods` | DB 侧无写入载体，Java 是唯一写方 |
| `om_sta` 真实终态枚举 | 未知（Q2 待定） | dev 库 `wm_om_notice_h` **0 行**，无法取枚举；代码内只出现 3 个字面量 | 白名单须由**上游/业务**给枚举表，本仓只能给规则与已知值 |

---

## 1. Java 栈写入点（`wm_om_qm_i`）

| # | 写入语句 | 服务方法 | HTTP 入口 | 业务语义 | 对应 M2 操作 |
|---|---|---|---|---|---|
| **W1** | `WmOmQmIMapper.xml:5-12` `update wm_om_qm_i set wave_id=#{WaveId}, bin_sta="N", update_by/update_name/update_date` | `WmOmQmIServiceImpl:55-77` `genWave` | `POST /task-confirm/wave`（`TaskConfirmController:74-79`） | **波次生成**：任务行进入「未上架 / 待下架」占用态 | **ALLOCATE**（仓内真实写点） |
| **W2** | `WmOmQmIMapper.xml:13-20` `delete from wm_om_qm_i where id in (...) and bin_sta="I"` | `WmOmQmIServiceImpl:79-89` `delMission` | `POST /task-confirm/del`（`TaskConfirmController:81-86`） | **删除任务**（仅删 `bin_sta='I'` 的行） | **RELEASE** |
| **W3** | `WmOmQmIMapper.delete(QueryWrapper.eq("om_notice_id", noticeId))`（MyBatis-Plus） | `WmOmNoticeHServiceImpl:98-119` `removeNoticeH`（`@Transactional`） | `POST /out-goods-manager/remove`（`OutManageController:712-722`） | **按单号删除出库通知单**（级联删 `wm_om_notice_i` + `wm_om_qm_i` + 头） | **RELEASE / 作废** |
| **W4** | `WmToDownGoodsMapper.xml:22-25` `delete from wm_om_qm_i where id=#{id}`；`:15-21` `delete from wm_to_down_goods where id in (...)` | `WmToDownGoodsServiceImpl:200-203` `downGoods`、`:208-211` `removeDownGoods` | `POST /outgoodsmanage/wm-to-down-goods/down-goods`、`GET /outgoodsmanage/wm-to-down-goods/delete-down-goods` | **硬删下架明细 / 下架任务** | **RELEASE / TRANSFER_REVERT** |
| **W5** | `TaskConfirMapper.xml:9/37/46-47` `UPDATE wm_om_qm_i SET bin_sta='Y'` | `TaskConfirmServiceImpl:127-147` `batchConfirmTask` | `POST /task-confirm/confirm-task` | **确认下架**（`bin_sta` → `Y`） | 出库扣减确认 |
| — | `WmOmQmI` 实体 `@TableName("wm_om_qm_i")` + `BaseMapper` | j1 `WmOmQmIServiceImpl` 仅 `selectList`（`:41/:77`）；j7 `WmOmQmIServiceImpl` 仅 `expoAll`/`selectPage` | — | **MP 通用写方法（`save`/`updateById`/`remove`）全仓无调用**（唯一 `delete(wrapper)` 即 W3） | 无额外写点 |

**仓内无 `INSERT INTO wm_om_qm_i`**：全仓 0 命中，`wm_om_qm_i` 行由**上游 ERP / 外部系统**插入（`iom_notice_item` 关联 `wm_om_notice_i.id`）。

## 2. Java 栈写入点（`wm_to_down_goods` / `wm_om_notice_h`）

| # | 写入语句 | 服务方法 | 入口 | 语义 |
|---|---|---|---|---|
| **T1** | `WmToDownGoodsMapper.xml:27-50` `updateByGoodsAndOrder`（写 `goods_quaok`/`down_sta`/`base_goodscount`…） | `WmToDownGoodsServiceImpl:414-425` `modifyAdPick`（`@Transactional`，先 `selectByGoodsAndOrderForUpdate` 读 before） | `POST /adpick/...` | **单条拣货单修改** = 下架作业真实写入点 |
| **T2** | `WmToDownGoodsMapper.xml:51-...` `updateBatchByGoodsAndOrder`（CASE WHEN 批量） | `WmToDownGoodsServiceImpl:430-442` `modifyAdPickList` | `POST /adpick/...` | **批量拣货单修改** |
| **T3** | `LoadCheckMapper.xml:5-16` `UPDATE wm_to_down_goods a JOIN wm_om_notice_h b … SET a.goods_quaok=?, b.om_sta='复核完成'` | `LoadCheckServiceImpl`（`OM_STA_REVIEWED="复核完成"`，`:56`） | `POST /zc-check/...` | **一键复核**：**同一条 SQL 同时写实际完成数量与 `om_sta` 终态** |
| **T4** | `WmOmNoticeIServiceImpl:136` `item.setOmSta("计划中")` | 创建出库通知单明细 | `POST /out-goods-manager/...` | 单据创建态（**非终态**） |
| **T5** | `WmToDownGoodsMapper.xml:5-14` `batchUpdateDownGoods`（只改 `goods_qua`/`base_goodscount`） | `WmToDownGoodsServiceImpl:191-194` | — | **单据数量维护，非作业跃迁**（源码注释明写「刻意不写 S1 流水」） |

**T1/T2 的埋点钩子**：两条路径都调用 `appendDownPickEvents(beforeRows, targets)`（`WmToDownGoodsServiceImpl:461-519`），
跃迁判定 = `goods_quaok` / `down_sta` / `base_goodscount` 三者至少一项与 before 不同（`:491-496`），
事件指纹 `bizSeq="ds=" + down_sta + "|qk=" + goods_quaok`（`:510`），`totalQty = base_goodscount`（`:511`）。
→ **TRANSFER_OUT（实物下架出库）的权威口径 = T1/T2 的跃迁**；T3 复核是「补写实际完成数量 + 置终态」。

## 3. C++ 栈

- `wm_om_qm_i`、`wm_om_notice_h` 在 `wms-cpp` 全栈 **0 命中** → C++ 不参与出库任务/通知单的写入。
- C++ 只写盘点调整相关表：
  - `wms-c4-icmanagement/dao/removal-adjustment/RemovalAdjustDAO.cpp:66` `UPDATE wm_to_down_goods SET order_id, goods_id, goods_name`
  - `wms-c4-icmanagement/dao/batch-modify-goods/DownGoodsDAO.cpp:49` `UPDATE wm_to_down_goods SET goods_qua, goods_quaok, base_unit, goods_pro_date, bin_id_from, ku_wei_bian_ma`
  - `wms-c4-icmanagement/dao/adjust-list/AdjustlistDAO.cpp:151`、`.../addition-adjustment/AdditionAdjustDAO.cpp:11` `UPDATE wm_to_up_goods ...`
- **风险提示**：`DownGoodsDAO.cpp:49` 会写 `wm_to_down_goods.goods_quaok`（实际完成数量），属**盘点调整**语义的写点，
  与 j7 的作业写点 T1/T2 同列一列 → M2 若只挂 j7 钩子，**盘点调整路径的 `goods_quaok` 变化不会被记账**，对账会出现无法解释的差额。
  → 建议 M2 把「`wm_to_down_goods.goods_quaok` 变更」纳入对账漂移项，并在账本中显式登记该口径来源差异。

## 4. DB 侧（存储过程 / 触发器 / 视图）

- `information_schema.ROUTINES`（`zo_wms`）共 **7 个存储过程**：
  `delete_jeecgDemo_createDate`、`formDataList`、`replaceOrgCode`、`update_rp_period_in_out`、`update_wm_his_stock`、`update_wm_last_day_stock`（+1，len 最短的两个 Demo 过程）。
- **无一写 `wm_om_qm_i`**；`update_rp_period_in_out` 只**读** `wm_to_down_goods`/`wm_to_up_goods`（期间收发存报表）。
- `information_schema.TRIGGERS`（`zo_wms`）→ **0 个触发器**。
- 全库只有 `zo_wms` 一个 schema 存在 `wm_om_qm_i` → **无跨库写入**。
- 仓库 SQL 侧只读引用（视图）：`wv_today_stock_move`（待下架口径 = `bin_sta IN ('N','I')`）、`rp_wm_down_and_qm`（**`om_sta <> '已删除'`**）、`wave_to_down`/`wave_to_fj`/`wave_to_zcfh`、`wv_gi_notice`、`wv_last_picking`、`wv_stock_base_stock`。

## 5. `bin_sta` 状态语义 —— **分表写死**（出库表与入库表同字母不同义，禁止混用）

> 2026-11-30 21:4x 按评审要求拆开写死。`wm_om_qm_i`（出库）与 `wm_in_qm_i`（入库）**共用列名 `bin_sta` 但三个字母的语义互不相同**，
> F-039 开发必须按表取枚举，不得照搬另一张表的映射。

### 5.1 出库任务表 `wm_om_qm_i`（j7-outgoodsmanage）

| 值 | 语义（写死） | 产生方式 | 证据 |
|---|---|---|---|
| `I` | **未分波次 / 待拣货初值**（仓外插入时的初始值，**本仓无写入点**） | 上游 ERP / 外部系统 INSERT | 仓内唯一读 `bin_sta='I'` 的是看板 `WmOmQmIServiceImpl:40`（`pick` 口径）与 W2 删除条件 `WmOmQmIMapper.xml:19` `and bin_sta="I"`；全仓 `update ... set bin_sta='I'` **0 命中** |
| `N` | **已分波次 / 待下架**（占用生效态） | 仓内 W1 生波次 | `WmOmQmIMapper.xml:7` `waveGen` → `set wave_id=..., bin_sta="N"`（`WmOmQmIServiceImpl.genWave:55-77`，入口 `POST /task-confirm/wave`）；看板 `cur_pick` = `bin_sta='N'`（`WmOmQmIServiceImpl:76`） |
| `Y` | **已确认下架**（终态，**不是「已上架」**） | 仓内 W5 任务确认 | `TaskConfirmServiceImpl:61` `BIN_STA_CONFIRMED="Y"`、`:134` `set("bin_sta","Y")`（入口 `POST /task-confirm/confirm-task`）；`:58` 注释「取 `Y` 表示该行已确认下架」；`S1OutboundOpsService:165` 守卫「已是 Y 不能再上报作业开始」 |

- **待下架区间 = `bin_sta IN ('N','I')`**：`S1OpsQueryMapper:36`、`:43`、`S1OpsSnapshotVO:43`；视图 `wv_today_stock_move` 同口径 → 与 M2 账本 `allocated_outbound_qty` 同源，可直接对账。
- **`N` 与 `I` 不可互换**：W2（`POST /task-confirm/del`）**只删 `bin_sta='I'`** 的行 → 已分波次（`N`）的任务**没有取消入口**（除 W3/W4 级联硬删）。

### 5.2 入库验收表 `wm_in_qm_i`（j6-stockln / j3-daycheck）

| 值 | 语义（写死） | 产生方式 | 证据 |
|---|---|---|---|
| `N` | **未上架 / 待上架** | 仓内写入 | `AcceptServiceImpl:91` `acceptDTO.setBinSta("N")`（收货验收受理）；`ToShelvesServiceImpl:167` `toShelves.setBinSta("N")`（上架单建行）；看板 `WmInQmIServiceImpl:41` `to_up` = `bin_sta='N'`；巡检 `NoUpMapper.xml:100` `bin_sta='N' OR IS NULL` |
| `I` | **上架中**（**本仓无写入点**，仅展示/口径） | 上游或本仓未覆盖流程 | `NoUpMapper.xml:64` 页面三态「N=未上架 / I=上架中 / Y=已上架」；`NoUpMapper.xml:78`「上架中 'I' 不计入」未上架口径；前端 `GoodsReceivePage.vue:109`、`receied-unlisted-stock/index.vue:52`、`received-unsold/index.vue:62` 均映射 `I → 上架中`；全仓 `set bin_sta='I'`（入库侧）**0 命中** |
| `Y` | **已上架**（终态） | 仓内写入 | `ToShelvesServiceImpl:302` `updateWrapper.set("bin_sta","Y")`（`batchShelf:259-308`，同事务写 `wm_to_up_goods` = **PUTAWAY 落点**）；`:86` 查询排除 `Y`；`:266` 跳过已上架行 |

### 5.3 两表对照（防写反）

| 字母 | 入库 `wm_in_qm_i` | 出库 `wm_om_qm_i` | 冲突提示 |
|---|---|---|---|
| `N` | 未上架 / **待上架** | 已分波次 / **待下架** | 方向相反：入库「等上架」，出库「等下架」 |
| `I` | 上架中 | **未分波次初值**（待拣货） | **同字母异义**：`wm_in_qm_i` 的 `I` 是上架中，`wm_om_qm_i` 的 `I` 是未分波次 |
| `Y` | **已上架** | **已确认下架** | 同字母、方向相反 —— 入库 `Y` 是终态「已入库」，出库 `Y` 是终态「已下架」 |

- C++ 栈 `bin_sta` **0 命中** → 不参与两表状态机。
- dev 库实测 `wm_om_qm_i` 共 4 行（`bin_sta='I'` 2 行 / `'N'` 2 行，`wave_id` 全 NULL，`bin_id`/`tin_id`/`base_goodscount` 全 NULL）→ **dev 无真实出库流量**，W1/W2/W3 路径在 dev 无法产生真实样本。

## 6. `om_sta` 枚举现状（Q2 输入）

- dev 库 `wm_om_notice_h` **0 行** → **无法从数据反推枚举**；`wm_notice_conf` 亦 0 行。
- 本仓出现的字面量仅 3 个：`"计划中"`（`WmOmNoticeIServiceImpl:136`，创建态）、`"复核完成"`（`LoadCheckServiceImpl:56`，T3 写入的终态）、`"已删除"`（`zowms_views.sql:47` 视图排除条件）。
- 视图 `rp_wm_down_and_qm` 用 `om_sta <> '已删除'` 排除 → **「已删除」是真实存在的状态**。
- 仓库 SQL（`zowms.sql`）与字典表（`t_s_type`）中**没有** `om_sta` 的枚举字典 → 白名单必须由上游/业务提供权威枚举表。

## 7. 未覆盖 / 限制

1. **无生产/预发环境可查**：`om_sta` 真实枚举、撤销原因字段、上游插入 `wm_om_qm_i` 的实际时机，均只能在有真实流量的环境取证。
2. `delMission` 只删 `bin_sta='I'` 的行；`bin_sta='N'` 的行**没有删除入口**（除 W3/W4 级联）→ W2 不是完整释放路径。
3. `removeNoticeH`（W3）级联删 `wm_om_notice_i` + `wm_om_qm_i` + 头，但**无撤销原因、无操作人留痕**（仅依赖 `t_s_base_user` 登录态与 DB 审计）。
4. W4 硬删 `wm_to_down_goods` **不回填 `wm_to_up_goods`**（源码未写回）→ 撤销下架后账面与实物可能漂移，属 M2 对账必须显式登记的已知缺口。
5. C++ `DownGoodsDAO` 写 `goods_quaok` 与 j7 作业写点同列，未纳入 S1 流水（j7 钩子不覆盖）——已在 §3 记为风险。

## 8. 机器复核（2026-11-30 21:5x）

本页所有 `file:line` 断言已不再靠手工抄写，而是固化成可执行断言表 + 复核器，逐条回源码比对：

| 件 | 作用 |
|---|---|
| `harness/evidence/M2-write-point-claims.tsv` | 断言表：`id / file / line / window(±行) / expect(该窗口必须出现的子串) / note`，共 **29** 条（覆盖 W1~W5、PUTAWAY、入库 `N`、`:422`/`:439`、`:461`、`:500`/`:503`、T3、`bin_sta` 两类字面量、待下架区间） |
| `harness/tools/verify_m2_claims.py` | 复核器：按 `utf-8-sig → utf-8 → gb18030` 依次试编码读源文件，窗口内匹配 `expect`；**有 FAIL 即退出码 1**，不静默通过 |

复跑命令（仓库根 = `zero-one-10wms/`）：

```bash
python harness/tools/verify_m2_claims.py           # 29 PASS / 0 FAIL
python harness/tools/verify_m2_claims.py --verbose # 附带打印命中行原文
```

**首轮 26 条断言中 5 条 FAIL，全部是材料侧口径问题（源码无误），已逐条修正：**

1. `:503` 原被写成 `S1OpStateEvent.builder()` —— 实际 `builder()` 起于 **`:500`**，`:503` 是 `.action(S1EventType.Action.COMPLETED)`；已精确化 6 处（`M2-five-path-impact-list.md` ×2、`M2-interface-contract-draft.md`、`M2-appendix-F-revision-draft.md`、`M2-test-plan-draft.md`、`M2-freeze-pre-review.md`）。
2. `:422` / `:439` 原按"方法声明行"理解会找不到 `modifyAdPick` / `modifyAdPickList` —— 它们是两条 `update*` 的**执行行**（方法体分别在 **`:416`** / **`:432`**）；已在 `M2-five-path-impact-list.md` 注明，断言改为匹配 `updateByGoodsAndOrder` / `updateBatchByGoodsAndOrder`。
3. `ToShelvesServiceImpl:266` 是 `if ("Y".equals(item.getBinSta()))` **判定行**，`continue` 在 `:267`；"`:266` 跳过已上架行"的表述成立，断言匹配 `item.getBinSta`。
4. `LoadCheckServiceImpl` 的 `OM_STA_REVIEWED` 在 **`:56`**（原断言行号写错，材料本身正确）。
5. 修完复跑：**29 PASS / 0 FAIL / 29 TOTAL**（exit 0）。

> 复核器只校验"源码里确实存在这条断言"，**不能**替代业务判断（如 `om_sta` 终态语义、`RELEASE` 是否真是业务释放）。它防的是行号/字面量漂移，不是语义误判。
