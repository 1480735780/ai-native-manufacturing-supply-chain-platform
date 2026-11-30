# 附录 F 修订草案（2026-11-30，M2 冻结评审输入）

> 状态：**草案，未改设计文档**。设计文档 `zero-one-10wms/wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md` 的 §6.6 附录 F 保持原样，等评审会裁定后再折入（届时升 v2.4）。
> 依据：`harness/evidence/M2-freeze-pre-review.md` 的 F-1~F-4 跨项发现；所有列名以真实库 `zo_wms@192.168.89.128` 的 `information_schema` 为准（本轮用只读账号 `wms_s1_ro` 复核，2026-11-30）。
> 目的：让评审会能在**真实字段**上判 1/3/6 组，而不是对着错列名判「无法验证」。
> **2026-11-30 评审裁定已回填本草案**：D1（并发与双键）、D2（五路径只读影响面）、
> D3（数量 0 容忍）、D4（RECON_2 主判定公式）、D5（渠道双轨）、D6（货值口径与门禁）
> —— 逐条对照见 §四；渠道与货值口径见 §六。

## 一、附录 F 表 1（键与字段映射）修订

原表按设计稿写法列的源字段名，与真实库有 4 处不符。修订对照：

| 附录 F 原写法 | 真实列名 | 涉及源表 | 说明 |
|---|---|---|---|
| `ku_wei_bian_ma`（收货/上架侧） | **`bin_id`** | `wm_om_qm_i`、`wm_in_qm_i` | 这两张表**没有** `ku_wei_bian_ma`，只有 `bin_id`；`ku_wei_bian_ma` 是储位**编码**（`md_bin` 侧），两者不能混用 |
| `goods_pro_data`（收货侧） | **`pro_data`** | `wm_om_qm_i`、`wm_in_qm_i` | 生产日期列名是 `pro_data` |
| `order_id`（收货侧） | **`om_notice_id`** / **`im_notice_id`** | `wm_om_qm_i` / `wm_in_qm_i` | 收货用 `im_notice_id`，上架用 `om_notice_id`，不可统一叫 `order_id` |
| `wm_to_down_goods.bin_id` | **`bin_id_from` / `bin_id_to`** | `wm_to_down_goods` | 下行是「从哪个储位到哪个储位」，单列 `bin_id` 不存在 |

### 修订后的表 1（建议采纳版）

| 源表 | 货主键 | 商品键 | 批次键 | 储位键 | 数量列 | 单据键 | 备注 |
|---|---|---|---|---|---|---|---|
| `wm_in_qm_i`（收货入库） | `cus_code` | `goods_id` | `pro_data` | `bin_id` | `base_goodscount` | `im_notice_id` | 有 `bin_sta`（**入库口径**：`N`=未上架待上架 / `I`=上架中 / `Y`=已上架）、F-030 补的 `pro_source`（效期来源） |
| `wm_to_up_goods`（上架） | `cus_code` | `goods_id` | **`goods_batch`**（另 `goods_pro_data`） | `bin_id` / `ku_wei_bian_ma` | `base_goodscount` | `wm_to_up_id` | 有 `goods_batch`（批次沿用；dev 13 行全为 `TEST-UP-0-*`，该列全 NULL） |
| `wm_to_down_goods`（下架/移位） | `cus_code` | `goods_id` | `goods_batch` | **`bin_id_from` / `bin_id_to`** | `base_goodscount` | `order_id` | 有 `goods_qua`、`order_type_code` |
| `wm_om_qm_i`（任务） | `cus_code` | `goods_id` | `pro_data` | `bin_id` | `base_goodscount` | `om_notice_id` | `bin_sta`（**出库口径**：`I`=未分波次初值 / `N`=已分波次待下架 / `Y`=**已确认下架**）、`wave_id`、`tin_id` |
| `wv_stock`（在库） | `cus_code` | `goods_id` | **无** `goods_batch`（只有 `goods_pro_data`） | `bin_id` / `ku_wei_bian_ma` | `base_goodscount`（+ `goods_qua` 原始量） | — | 批次只能靠 join 收货/任务表的 `goods_batch`；dev 实测 6/6 全 unmatched，见 §三 |
| `wm_notice_conf`（回单） | `cus_code` | —（在 `hd_data` JSON 内） | — | — | —（在 `hd_data` 内） | `wm_notice_id` | 数量在 `hd_data` JSON 里，**不是独立列** |
| `md_goods`（商品） | `shp_bian_ma`（客户侧编码） | **`shp_bian_ma`** | — | — | `chl_shl`（换算率）/ `chl_kong_zhi` | — | **没有 `goods_id`**，join 键只能是 `shp_bian_ma` |

## 二、修订后的 7 类操作触发点（附录 F 表 2）

按真实列名重写「触发点」与「余额变动」两列的**源字段**（动作语义本身不改）：

| 操作 | 触发点（真实列） | 余额变动 |
|---|---|---|
| `PUTAWAY` | `wm_to_up_goods` 新增行（`wm_to_up_id` + `goods_batch` + `bin_id`）；落点 `wms-j6-stockln/.../ToShelvesServiceImpl.java:257-299` `batchShelf(List<String> ids)`（`@Transactional`，按 `wm_to_up_id` 查重 → 天然幂等） | 批次 `ON_HAND` 增；幂等键 `PUTAWAY:wm_to_up_goods:<wm_to_up_id>` |
| `ALLOCATE` | **仓内写点 W1**：`POST /task-confirm/wave` → `WmOmQmIMapper.xml:5-12` `waveGen`（`update wm_om_qm_i set wave_id=?, bin_sta="N"`）；仓外插入（上游 ERP，初值 `bin_sta='I'`）在仓内**无 insert 写点** → 该部分靠**小时级对账**（`bin_sta IN ('N','I')` 聚合）（Q4 已更正，2026-11-30 21:1x） | `RESERVED` 增、`ON_HAND` 不变（**不扣实物**） |
| `RELEASE` | `wm_om_qm_i` 行释放（`om_notice_id`）——**载体已找到**：W2 `delMission`（`POST /task-confirm/del`）、W3 `removeNoticeH`（`POST /out-goods-manager/remove`）、W4 硬删（`downGoods`/`removeDownGoods`）→ 可补埋点闭合（Q3） | `RESERVED` 减 |
| `TRANSFER_OUT` + `TRANSFER_IN` | `wm_to_down_goods` 一行同时给出 `bin_id_from` / `bin_id_to`；写事件落点 `wms-j7-outgoodsmanage/.../WmToDownGoodsServiceImpl.java:422`（单条）/`:439`（批量），共用跃迁钩子 `:461-519`（`goods_quaok`/`down_sta`/`base_goodscount` 任一真实跃迁，见 `:491-496`） | 同批在两个储位间搬运，`ON_HAND` 总量不变 |
| `TRANSFER_REVERT` | 下架硬删 W4（`removeDownGoods`/`downGoods`）**有载体但语义未闭合**：刻意不写 S1 事件（缺权威撤销原因）、且**不回填 `wm_to_up_goods`**（账面漂移）；`Action.REVERTED` 仍只出现在事件计数 SQL → 第一版显式未闭合 + 人工处置（Q3） | 反向搬运 |
| `DEDUCT` | **路 A（优先）**一键复核 `wms-j7-outgoodsmanage/.../LoadCheckMapper.xml:5-16`（同一条 SQL 写 `wm_to_down_goods.goods_quaok` + `wm_om_notice_h.om_sta='复核完成'`）；既有路 `wm_notice_conf` 新增行（`wm_notice_id`），数量解析 `hd_data`，落点 `wms-j8-exportmana/.../ReceiptServiceImpl.java:169`（写点 `:87-94` addReceipt / `:112-130` importExcel；`:98-101` update、`:105-107` delete 不写）。`om_sta` **默认拒绝**、白名单见 `M2-om-sta-whitelist-draft.md`（Q2） | `ON_HAND` 减 |
| S1 四动作 | M2 才启用；M1a 全部 `dry_run`/影子 | 只读/影子，**不写账本** |

**已核实的两条正面事实**（预审 A 项，保留）：
- `TaskConfirmServiceImpl.batchConfirmTask` 只 `set("bin_sta","Y")` + 追加 `COMPLETED` 事件，**不写账本** → 不得在此重复 ALLOCATE；
- `ReceiptServiceImpl.addReceipt`（实体 `wm_notice_conf`）是**唯一 DEDUCT 终态点**，`ManyReceiptsServiceImpl`（`wm_om_notice_h`）不混记。

### 二.1 `bin_sta` 枚举**分表写死**（2026-11-30 21:4x · 防 F-039 开发写反）

> `wm_om_qm_i`（**出库**）与 `wm_in_qm_i`（**入库**）同名列 `bin_sta`，**字母语义不同**，必须按表取枚举。
> 权威证据与 file:line 见 `harness/evidence/M2-write-point-check-2026-11-30.md` §5（分表写死版）。

| 字母 | **出库** `wm_om_qm_i`（j7-outgoodsmanage） | **入库** `wm_in_qm_i`（j6-stockln） | 写反的后果 |
|---|---|---|---|
| `I` | **未分波次 / 待拣货初值**（仓外 INSERT，本仓无写入点） | **上架中**（本仓无写入点，仅展示/口径） | 把出库 `I` 当「上架中」→ 会把未分波次任务误判为已占用的下架中任务 |
| `N` | **已分波次 / 待下架**（占用生效态，W1 `waveGen` 写入） | **未上架 / 待上架** | 把出库 `N` 当「未上架」→ 占用语义反了，`allocated_outbound_qty` 口径颠倒 |
| `Y` | **已确认下架**（终态；**不是「已上架」**） | **已上架**（终态，PUTAWAY 同事务写入） | 把出库 `Y` 当「已上架」→ 实物与账面方向反了 |

- 出库待下架区间 = **`bin_sta IN ('N','I')`**（`S1OpsQueryMapper:36,43`、`S1OpsSnapshotVO:43`、视图 `wv_today_stock_move`）→ 与 M2 账本 `allocated_outbound_qty` 同源。
- 出库 `I` 与 `N` **不可互换**：W2（`POST /task-confirm/del`）只删 `bin_sta='I'` → 已分波次（`N`）无取消入口。
- C++ 栈 `bin_sta` 0 命中，不参与两表状态机。

## 三、必须写死的两条口径（评审会前先定，否则 5 组 12 项没法判）

1. **批次事实源 = 收货 `wm_in_qm_i.goods_batch`**（批次在此生成），其余表沿用同一批次号。
   2026-11-30 只读实测修正了此前「`wm_to_up_goods` 是唯一有 `goods_batch` 的表」的判断：
   `goods_batch` 在 **`wm_in_qm_i` / `wm_om_qm_i` / `wm_to_up_goods` / `wm_to_down_goods` 四张表都存在**；
   `wv_stock` 没有 `goods_batch`（只有 `goods_pro_data`），所以库存的批次维度只能回连业务表取回：
   ```sql
   -- 批次事实源视图（草案；权威源为收货 wm_in_qm_i，任务表按 goods_batch 沿用）
   SELECT s.cus_code, s.goods_id, i.goods_batch, s.bin_id, s.ku_wei_bian_ma,
          SUM(s.base_goodscount) AS qty
   FROM wv_stock s
   LEFT JOIN wm_in_qm_i i
          ON i.cus_code = s.cus_code
         AND i.goods_id = s.goods_id
         AND i.bin_id   = s.bin_id
   GROUP BY s.cus_code, s.goods_id, i.goods_batch, s.bin_id, s.ku_wei_bian_ma;
   ```
   **dev 实测：`wv_stock` ← `wm_in_qm_i` 与 ← `wm_om_qm_i` 左连接均 6/6 unmatched**（`wm_in_qm_i` 的 7 行是 F-030 自造种子、`bin_id`/`base_goodscount` 全 NULL；`wm_om_qm_i` 的 4 行是 `OM-TEST-01/02`）。
   **未匹配到批次的库存行必须显式记为「无批次」并进入对账差异**，不得静默归到某个批次；
   批次维度在拿到生产只读数据前**无法取证**，不得用 dev 数据充数。
2. **商品主数据 join 键 = `md_goods.shp_bian_ma`**，不是 `goods_id`（`md_goods` 没有 `goods_id`）。
   实测可用键是 `wv_stock.goods_id = md_goods.shp_bian_ma`（6 行全部 join 上）；`wv_stock.shp_bian_ma` 不存在。
   换算率取 `COALESCE(md_goods.chl_shl, 1)`；两处 `chl_shl` 实测值一致，但**语义存疑**：
   附录 F 的 `goods_qua × chl_shl = base_goodscount` 在 dev 6 行里只有 2 行成立（DRIFT 全在 `chl_shl=50` 的 RL001），
   而 `goods_qua = base_goodscount` 6/6 成立 → **`chl_shl` 更像包装规格换算而非基础单位换算**，
   该语义**已于 2026-11-30 由 D4 裁定**（见下段；裁定前 RECON_2 不得作为漂移熔断触发项）。
   **2026-11-30 裁定 D4**：RECON_2 主判定**保留设计公式** `goods_qua × chl_shl = base_goodscount`；
   同单位比较 `goods_qua = base_goodscount` **降为诊断项**（只记录、不改判、不单独熔断）。
   裁定后 RECON_2 可作为漂移熔断触发项，口径见 `M2-reconciliation-sql-draft.sql`（§二 D4 段）。

3. **污染标记列 = `id`，且 `order_id` 在作业表全为 NULL**。
   dev 实测：`wm_to_up_goods.id` = `TEST-UP-0-*`、`wm_to_down_goods.id` = `TEST-DOWN-0-*`，
   两表的 `order_id` / `wm_to_up_id` **全为 NULL**；`wm_to_down_goods` 46 行里 42 行是 `TEST-DOWN-0-*`。
   后果有二：
   - 回放闸门（`harness/tools/replay_backtest.py`）对这两张表的污染识别必须查 **`id`** 列，不能查 `order_id`；
   - RECON_3（在途）用 `NOT EXISTS wm_notice_conf` 按 `order_id` 关联，在 dev 上恒为「全部在途」，
     **没有区分度**，该口径只能等生产只读数据后取证。

## 四、评审裁定对照（2026-11-30，D1~D6；原「留给评审会裁定的四项」已被覆盖）

| # | 原待裁 | 裁定结论 | 落点 |
|---|---|---|---|
| 1.1 | **双键定义**：`pallet_id` 取 `bin_id` 还是 `ku_wei_bian_ma`？ | **D1 裁定**：账本余额键取 **`bin_id`**（物理储位主键），`ku_wei_bian_ma`（储位编码）仅作展示冗余列，**禁止混用**；余额键 = `(warehouse, cus_code, goods_id, goods_batch, bin_id)` | `M2-ledger-ddl-mysql-draft.sql`、`M2-state-machine-draft.md` §3.1、`M2-interface-contract-draft.md` §2.1 |
| 1.2（并发） | 账本并发控制口径 | **D1 裁定**：8 列组合主键 + `version` 乐观锁 + `FOR UPDATE` 行锁 + 全局锁序（§6.1） | `M2-ledger-ddl-mysql-draft.sql` §2、`M2-state-machine-draft.md` §3.1 |
| 2.1 | `PUTAWAY`/`TRANSFER_*` 的触发点范围 | **D2 已核查 + 2026-11-30 21:1x 跨栈核查更正**（五条 `COMPLETED` 路径只读影响面 + 证据 `harness/evidence/M2-write-point-check-2026-11-30.md`）：① `WmToDownGoodsServiceImpl.java:422`/`:439`（共用跃迁钩子 `:461-519`；原记 `:503` 是事件构造链里的 `.action(...)` 行（`builder()` 起于 `:500`）不是 UPDATE）→ `TRANSFER_OUT` 触发点；② `ReceiptServiceImpl.java:169` → `DEDUCT` 落点（`wm_notice_conf`）；③ `ManyReceiptsServiceImpl.java:215` → **暂不落账本**；④ `LoadCheckServiceImpl.java:132` → **改判为 `DEDUCT` 路 A 锚点**（T3 复核同事务写 `goods_quaok` + `om_sta='复核完成'`）；⑤ `TaskConfirmServiceImpl.java:141` → **不落账本**；`PUTAWAY` 唯一落点 `ToShelvesServiceImpl.java:257-299`；**`ALLOCATE` 仓内写点 W1 = `waveGen`（`POST /task-confirm/wave`）**，仓外插入走小时级对账；**`RELEASE` 载体 W2/W3/W4**（语义未闭合）；`TRANSFER_REVERT` 载体 W4 有但缺撤销原因、不回填 `wm_to_up_goods` | `M2-five-path-impact-list.md`（Q1~Q5 待终签）、`M2-state-machine-draft.md` §3、`harness/plans/M2-om-sta-whitelist-draft.md`（Q2 白名单草案）、**`bin_sta` 分表写死：`M2-five-path-impact-list.md` §2.0 + 本草案 §二.1 + `harness/evidence/M2-write-point-check-2026-11-30.md` §5** |
| 6.1/6.2 | 对账容忍度与漂移熔断阈值 | **D3 裁定**：**数量 0 容忍** —— 数量偏差 1 单位即 `DRIFT_FROZEN`；**禁止自动抹平**（不得写 `UPDATE ... SET physical_qty/allocated_qty`）；货值偏差不参与数量熔断 | `M2-reconciliation-sql-draft.sql` §四、`M2-state-machine-draft.md` §4 |
| 6.3 | **`chl_shl` 的业务语义** | **D4 裁定**：主判定保留 `goods_qua × chl_shl = base_goodscount`；同单位比较降为诊断项 | `M2-reconciliation-sql-draft.sql` §二 |
| （新增） | 渠道口径 | **D5 裁定**：双轨 —— P1 上游透传 `wm_om_notice_h.channel_code`（列未就位）+ P2~P5 业务映射表 `s1_channel_mapping`；全未命中 → `UNKNOWN` 且 `is_high_gate=false` | `M2-ledger-ddl-mysql-draft.sql` §4、`M2-state-machine-draft.md` §2 I-5 |
| （新增） | **渠道验收线分两档** | **Q5 待终签（2026-11-30 21:4x）**：**≥95% = 初版映射规则表的准入线（进影子模式）**，**≥98% / ≥99% = TBD-3 从影子切硬预留的退出线**（v2.3-rc1 §4.2，200 单 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档数学同源 → **不冲突，两档并存** | `M2-outbound-01-channel-mapping-rulesheet.md` §7（§7.1/§7.2）、`s1-channel-mapping-acceptance.md` §5.0 |
| （新增） | 货值口径 | **D6 裁定**：货值依赖 `md_goods.unit_cost_ref`（上游前置，M2 不擅自 ALTER `md_goods`）；硬门禁 `cost_missing_ratio < 5%`；**货值熔断与数量熔断分离** | `M2-interface-contract-draft.md` §1/§4、`M2-reconciliation-sql-draft.sql` §四 |

> 遗留待终签：**Q1~Q5**（见 `M2-five-path-impact-list.md` §3；Q5 = 渠道验收线分两档：≥95% 初版导入门禁 vs ≥98%/≥99% TBD-3 切硬预留门禁）—— 终签前不得开工 M2 实施代码。

## 五、本草案未做的事

- 未改设计文档 §6.6 原文（等评审会裁定后一次性折入 v2.4）。
- 未建任何表、未写迁移、未写 M2 实施代码；DDL 草案另见 `M2-ledger-ddl-mysql-draft.sql`（**MySQL `zo_wms`，未纳入迁移目录，不会被执行**）。
- 未锁定 `PUTAWAY`/`TRANSFER_*` 的完整触发点链路（j6 入库/移位链路长，需评审指定范围后专项核对）。
- 未给 `md_goods` 加 `unit_cost_ref` 列（D6 上游前置，M2 不擅自 ALTER）。

## 六、渠道与货值口径补记（D5 / D6）

1. **渠道双轨（D5）**：`wm_om_notice_h.channel_code` 为 P1（上游透传），当前**列未就位**；
   `s1_channel_mapping`（草案见 `M2-ledger-ddl-mysql-draft.sql` §4）为 P2~P5，列为
   `mapping_id / warehouse_code / priority / match_key / channel_code / is_high_gate /
   effective_from / effective_to / remark / created_at`，唯一键 `(priority, warehouse_code, match_key)`，
   查询索引 `idx_channel_lookup`。全未命中 → `UNKNOWN` + `is_high_gate=false`（Fail-Safe），
   `UNKNOWN` 占比进 F-037 每日 KPI（`channelMapping.unknownRatio`）。
2. **货值口径（D6）**：货值依赖 `md_goods.unit_cost_ref`；硬门禁 `cost_missing_ratio < 5%`
   （`>= 5%` 判拒绝）；货值与数量**分别熔断**——货值缺失率越限只拒绝放行，不置 `DRIFT_FROZEN`。
