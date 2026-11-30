# 附录 F 修订草案（2026-11-30，M2 冻结评审输入）

> 状态：**草案，未改设计文档**。设计文档 `zero-one-10wms/wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md` 的 §6.6 附录 F 保持原样，等评审会裁定后再折入（届时升 v2.4）。
> 依据：`harness/evidence/M2-freeze-pre-review.md` 的 F-1~F-4 跨项发现；所有列名以真实库 `zo_wms@192.168.89.128` 的 `information_schema` 为准（本轮用只读账号 `wms_s1_ro` 复核，2026-11-30）。
> 目的：让评审会能在**真实字段**上判 1/3/6 组，而不是对着错列名判「无法验证」。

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
| `wm_in_qm_i`（收货入库） | `cus_code` | `goods_id` | `pro_data` | `bin_id` | `base_goodscount` | `im_notice_id` | 有 `bin_sta`、F-030 补的 `pro_source`（效期来源） |
| `wm_to_up_goods`（上架） | `cus_code` | `goods_id` | **`goods_batch`**（另 `goods_pro_data`） | `bin_id` / `ku_wei_bian_ma` | `base_goodscount` | `wm_to_up_id` | 有 `goods_batch`（批次沿用；dev 13 行全为 `TEST-UP-0-*`，该列全 NULL） |
| `wm_to_down_goods`（下架/移位） | `cus_code` | `goods_id` | `goods_batch` | **`bin_id_from` / `bin_id_to`** | `base_goodscount` | `order_id` | 有 `goods_qua`、`order_type_code` |
| `wm_om_qm_i`（任务） | `cus_code` | `goods_id` | `pro_data` | `bin_id` | `base_goodscount` | `om_notice_id` | `bin_sta`（N=已分配未上架 / Y=已上架）、`wave_id`、`tin_id` |
| `wv_stock`（在库） | `cus_code` | `goods_id` | **无** `goods_batch`（只有 `goods_pro_data`） | `bin_id` / `ku_wei_bian_ma` | `base_goodscount`（+ `goods_qua` 原始量） | — | 批次只能靠 join 收货/任务表的 `goods_batch`；dev 实测 6/6 全 unmatched，见 §三 |
| `wm_notice_conf`（回单） | `cus_code` | —（在 `hd_data` JSON 内） | — | — | —（在 `hd_data` 内） | `wm_notice_id` | 数量在 `hd_data` JSON 里，**不是独立列** |
| `md_goods`（商品） | `shp_bian_ma`（客户侧编码） | **`shp_bian_ma`** | — | — | `chl_shl`（换算率）/ `chl_kong_zhi` | — | **没有 `goods_id`**，join 键只能是 `shp_bian_ma` |

## 二、修订后的 7 类操作触发点（附录 F 表 2）

按真实列名重写「触发点」与「余额变动」两列的**源字段**（动作语义本身不改）：

| 操作 | 触发点（真实列） | 余额变动 |
|---|---|---|
| `PUTAWAY` | `wm_to_up_goods` 新增行（`wm_to_up_id` + `goods_batch` + `bin_id`） | 批次 `ON_HAND` 增 |
| `ALLOCATE` | `wm_om_qm_i.bin_sta` 由 N 占用（`om_notice_id` + `wave_id`） | `RESERVED` 增、`ON_HAND` 不变（**不扣实物**） |
| `RELEASE` | `wm_om_qm_i` 行释放（`om_notice_id`） | `RESERVED` 减 |
| `TRANSFER_OUT` + `TRANSFER_IN` | `wm_to_down_goods` 一行同时给出 `bin_id_from` / `bin_id_to` | 同批在两个储位间搬运，`ON_HAND` 总量不变 |
| `TRANSFER_REVERT` | 上行撤销单 | 反向搬运 |
| `DEDUCT` | `wm_notice_conf` 新增行（`wm_notice_id`），数量解析 `hd_data` | `ON_HAND` 减 |
| S1 四动作 | M2 才启用；M1a 全部 `dry_run`/影子 | 只读/影子，**不写账本** |

**已核实的两条正面事实**（预审 A 项，保留）：
- `TaskConfirmServiceImpl.batchConfirmTask` 只 `set("bin_sta","Y")` + 追加 `COMPLETED` 事件，**不写账本** → 不得在此重复 ALLOCATE；
- `ReceiptServiceImpl.addReceipt`（实体 `wm_notice_conf`）是**唯一 DEDUCT 终态点**，`ManyReceiptsServiceImpl`（`wm_om_notice_h`）不混记。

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
   该语义必须评审会裁定（见 §四 新增行），裁定前 RECON_2 不得作为漂移熔断触发项。

3. **污染标记列 = `id`，且 `order_id` 在作业表全为 NULL**。
   dev 实测：`wm_to_up_goods.id` = `TEST-UP-0-*`、`wm_to_down_goods.id` = `TEST-DOWN-0-*`，
   两表的 `order_id` / `wm_to_up_id` **全为 NULL**；`wm_to_down_goods` 46 行里 42 行是 `TEST-DOWN-0-*`。
   后果有二：
   - 回放闸门（`harness/tools/replay_backtest.py`）对这两张表的污染识别必须查 **`id`** 列，不能查 `order_id`；
   - RECON_3（在途）用 `NOT EXISTS wm_notice_conf` 按 `order_id` 关联，在 dev 上恒为「全部在途」，
     **没有区分度**，该口径只能等生产只读数据后取证。

## 四、留给评审会裁定的四项（本草案不替人决定）

| # | 待裁 | 现状与影响 |
|---|---|---|
| 1.1 | **双键定义**：`pallet_id` 取 `bin_id` 还是 `ku_wei_bian_ma`？ | 附录 F 写「禁止混用 `bin_id`」，但真实库两个都存在：`wv_stock` 同时有 `bin_id` 与 `ku_wei_bian_ma`（`wm_to_up_goods` 也两个都有）。账本余额键取哪个，决定回填与对账的聚合口径。**建议**：余额键 = `(warehouse, cus_code, goods_id, goods_batch, bin_id)`（`bin_id` 是物理储位主键），`ku_wei_bian_ma` 作为展示/业务编码冗余列 |
| 2.1 | `PUTAWAY`/`TRANSFER_*` 的触发点范围 | `S1EventType.Action` 全仓 13 处引用已枚举（COMPLETED 5、ASSIGNED 2、STARTED 3、REVERTED 1 + 测试 2）。5 条 COMPLETED 路径里哪些真对应账本 PUTAWAY，需评审圈定（预审已列具体文件与行号） |
| 6.1/6.2 | 对账容忍度与漂移熔断阈值 | 见 `M2-reconciliation-sql-draft.sql` 的 §四建议值；容忍度直接决定 `reconcile_status='DRIFT_FROZEN'` 的触发面 |
| 6.3 | **`chl_shl` 的业务语义**（新发现，需与 6.1/6.2 一并裁定） | 附录 F 假定 `goods_qua × chl_shl = base_goodscount`。dev 实测 6 行只有 2 行成立，4 行 DRIFT 集中在 `chl_shl=50` 的 RL001；同单位比较 `goods_qua = base_goodscount` 则 6/6 成立。**裁定前 RECON_2 只告警不熔断** |

## 五、本草案未做的事

- 未改设计文档 §6.6 原文（等评审会裁定后一次性折入 v2.4）。
- 未建任何表、未写迁移、未写 M2 实施代码；DDL 草案另见 `M2-ledger-ddl-mysql-draft.sql`（**MySQL `zo_wms`，未纳入迁移目录，不会被执行**）。
- 未锁定 `PUTAWAY`/`TRANSFER_*` 的完整触发点链路（j6 入库/移位链路长，需评审指定范围后专项核对）。
