# M2 冻结材料预审报告（无代码，仅核对）

> 时间：2026-11-30 13:40（Asia/Shanghai）
> 触发：用户 m09873「当前……可并行预审 M2 冻结材料，但不写 M2 代码」。本报告只做核对与取证，**不产生任何 M2 实现**。
> 输入：`wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md:485-520`（附录 F）、`harness/plans/M2-freeze-checklist.md`（10 组检查）、真实 Java 源码、真实 dev 库（`192.168.89.128:3306/zo_wms`）与 PG `ragent`。
> 判定口径：每项给 `A 已预审通过`（有可复现证据）/ `B 需评审会裁定`（口径或契约需人定，客观无法自动判）/ `C 缺前置条件`（依赖尚不存在的 M2 账本 DDL 或生产数据）。

## 一、跨项发现（影响多条检查）

| # | 发现 | 证据 | 影响 |
|---|---|---|---|
| F-1 | 附录 F 表 1 的列名与真实库**不一致**：`wm_om_qm_i`/`wm_in_qm_i` 用 `bin_id`、`pro_data`、`om_notice_id`/`im_notice_id`，**没有** `ku_wei_bian_ma`/`goods_pro_data`/`order_id`；`wv_stock` **没有** `goods_batch`；`wm_to_down_goods` 是 `bin_id_from`/`bin_id_to` 且无 `om_notice_id` | `information_schema.COLUMNS` 实测（6 张源表逐列） | 1.1、1.3、5.1、6.x 全部受影响，冻结前必须先改附录 F |
| F-2 | `md_goods` 主键是 `id`，**没有 `goods_id` 列、没有货值列**；`chl_shl` 在（123456789→1、0000→1、RL001→50） | `md_goods` 列清单 + 3 行样本 | 对账 2 的 join 键与换算率写法不成立；TBD-4 的 `unit_cost_ref` 仍缺 |
| F-3 | `wv_stock.kuctype` 是 GBK 字节被按 latin1 读出（`åº“å\xad˜`），按中文字面 `='库存'` 过滤会**恒 0 行** | 直查 `wv_stock.kuctype` | 6.1 的判定表达式必须改为「按 `base_goodscount` + `ku_wei_bian_ma` 聚合」，不能依赖 `kuctype` 中文字面 |
| F-4 | dev 的上游/下行作业表**没有任何真实业务行**：`wm_to_up_goods` 13 行全部 `TEST-UP-0-*`（`base_goodscount`/`goods_id`/`cus_code`/`bin_id` 全 NULL）；`wm_to_down_goods` 46 行里 42 行 `TEST-DOWN-*`（`order_id`/`goods_id`/`base_goodscount` 全 NULL） | 直查两表 + `LIKE 'TEST-%'` 计数 | 6.2、6.3、5.3 在 dev **无法取证**；生产只读采样到位前只能记「不可判」 |
| F-5 | M2 账本 DDL **完全不存在**：PG `wms_agent` 无 `s1_stock_*` 表，`schema_migrations` 停在 **V022** | `information_schema.tables` + `max(version)` | 第 2~7 组中所有「约束/幂等/守恒/回填/对账」在 M2 未开工前只能是设计评审，不能是证据评审 |
| F-6 | 正面结论：`TaskConfirmServiceImpl.batchConfirmTask` 确实只 `set("bin_sta","Y")` + 追加 `COMPLETED` 事件，**没有**账本写；`ReceiptServiceImpl.addReceipt`（`wm_notice_conf`）是唯一 DEDUCT 终态点，`ManyReceiptsServiceImpl`（`wm_om_notice_h`）不混记 | `TaskConfirmServiceImpl.java:127-147`、`ReceiptServiceImpl.java:86-94`、`S1OpsQueryMapper.java:49-62` | 2.2、2.3 可提前判 A；2.1 仍需补全 PUTAWAY/TRANSFER_* 触发点 |

## 二、10 组检查逐项预审结论

| 组 | 项 | 预审 | 依据 / 待办 |
|---|---|---|---|
| 1 键与字段映射 | 1.1 双键定义 | **B** | F-1：源头字段名需按真实库重写；`pallet_id` 到底取 `bin_id` 还是 `ku_wei_bian_ma` 需评审定 |
| | 1.2 桶枚举 | **C** | 无账本 DDL（F-5），枚举 CHECK 无载体 |
| | 1.3 单位口径 | **B** | F-2：`md_goods` 无 `goods_id`，换算率 join 键必须改 `shp_bian_ma`；是否以 `base_unit` 为唯一口径需评审确认 |
| 2 状态机完备性 | 2.1 触发点唯一 | **B** | 已核实 3 处业务点（`TaskConfirmServiceImpl:141`→COMPLETED、`AcceptServiceImpl:91`/`ToShelvesServiceImpl:167`→`bin_sta='N'`、`ReceiptServiceImpl:86-94`→DEDUCT）；`S1EventType.Action` 全仓 13 处引用已枚举：COMPLETED 5 处（`WmToDownGoodsServiceImpl:503`、`ReceiptServiceImpl:169`、`ManyReceiptsServiceImpl:215`、`LoadCheckServiceImpl:132`、`TaskConfirmServiceImpl:141`）、ASSIGNED 2 处（`TaskConfirmServiceImpl:86,112`）、STARTED 3 处（`S1OpsStateEventWriter:201`、`S1OutboundOpsService:67,130`）、REVERTED 1 处（`S1OpsStateEventWriter:185`），另 2 处在测试。账本的 `PUTAWAY`/`TRANSFER_OUT+IN`/`TRANSFER_REVERT` 需按这 5 条 COMPLETED 路径逐条判定是否触发，仍待评审圈定范围 |
| | 2.2 禁止重复 ALLOCATE | **A** | F-6：`TaskConfirmServiceImpl.java:127-147` 无账本写 |
| | 2.3 终态扣减唯一 | **A** | F-6：DEDUCT 仅 `addReceipt`（`wm_notice_conf`），与 `wm_om_notice_h` 分离 |
| | 2.4 S1 四动作边界 | **C** | 需 `chk_lot_qty_conserve` 载体；M1a 只有只读/影子，无账本 |
| | 2.5 状态机图 | **C** | 依赖 2.1/2.4 定稿 |
| 3 幂等并发冲销 | 3.1 幂等键 | **C** | `uk_ledger_biz_idem` 无 DDL（F-5） |
| | 3.2 双边原子性 | **C** | 同上 |
| | 3.3 冲销幂等 | **C** | 同上 |
| 4 守恒与不可变 | 4.1 余额非负 | **C** | CHECK 约束无 DDL |
| | 4.2 明细守恒 | **C** | 同上 |
| 5 期初回填 | 5.1 ON_HAND 回填 | **C** | 聚合键含 `goods_batch`，而 `wv_stock` 无该列（F-1）→ 需先定「以 `wm_to_up_goods` 为批次事实源」再判 |
| | 5.2 已分配回填 | **C** | `wm_om_qm_i.bin_sta` 语义存在，但目标表不存在 |
| | 5.3 在途回填 | **C** | dev 全为 `TEST-DOWN-*`（F-4），无真实在途可比 |
| | 5.4 停窗与回滚 | **C** | 无 DDL、无脚本 |
| 6 三方对账 | 6.1 对账 1 | **B** | 口径可先定：`sum(base_goodscount) BY ku_wei_bian_ma`（不能用 `kuctype`，F-3）；差异容忍度需评审 |
| | 6.2 对账 2（旁路） | **B** | 表达式与 join 键都不成立（F-2）；dev 无真实行（F-4）→ 只能评审口径 |
| | 6.3 对账 3 | **C** | dev 46 行全为 TEST，`base_goodscount` 空 → 数量恒 0 |
| | 6.4 漂移熔断 | **C** | `reconcile_status` 无载体 |
| 7 底座 B 契约 | 7.1 可售库存定义 | **C** | 公式可静态核对 §6.5；账本不存在 |
| | 7.2 影子与真实隔离 | **B** | 现状可核对：影子卡 `plans[].productionEvidence=false` 已落库（F-028/F-030）；但「调账本接口 403」需接口存在后才能取证 |
| 8 PolicyProvider | 8.1 三态定义 | **B** | `chk_s1_live_requires_ready` 已在 V019；`live` 的账本读写行为需随 M2 定义 |
| | 8.2 回滚开关 | **A-** | 能力开关一键 `disabled` 已两次实测（F-028 轴四、F-032 总闸）；「下一拍生效 + 保留历史」成立，「不写账本」待 M2 |
| | 8.3 fail-closed | **B** | M1a 已有 `DryRunHardRuleGateway` 按轴 fail-closed；账本侧需照此实现，属设计评审 |
| | 8.4 审计字段 | **B** | `policy_version`/`policy_hash`/`decision_mode` 已随卡与快照落库；`trace_id` 尚无定义 |
| 9 权限与审计 | 9.1 写权限 | **C** | 账本端点不存在；可参照 M1a 角色矩阵与 `@S1HardAuthorize` |
| | 9.2 审计不可删 | **C** | 无 DDL、无归档策略 |
| 10 迁移与灰度 | 10.1 迁移约定 | **A** | V013–V022 连续、up/down 成对、down 先 `*_backup`、`tests/test_s1_migrations.py` 已断言到 V022（4 passed） |
| | 10.2 灰度顺序 | **C** | 依赖回填与对账，全部未开工 |

统计（31 项）：**A/A- 4 项**（2.2、2.3、8.2、10.1）、**B 9 项**（1.1、1.3、2.1、6.1、6.2、7.2、8.1、8.3、8.4）、**C 18 项**。

## 三、给评审会的四项前置建议

1. **先修订附录 F（F-1/F-2）**：表 1 的列名按真实库改写（`bin_id`/`pro_data`/`om_notice_id`/`im_notice_id`、`wm_to_down_goods.bin_id_from|bin_id_to`），并明确「批次事实源是**收货 `wm_in_qm_i.goods_batch`**（批次在此生成），作业表沿用；`wv_stock` 无批次列须回连取回」；`md_goods` 的 join 键写死 `shp_bian_ma`（实测可用键为 `wv_stock.goods_id = md_goods.shp_bian_ma`）。
2. **冻结材料必须附「账本 DDL 草案（V023+）」**：否则第 2/3/4/5/6 组共 16 项只能停在设计口径，无法在评审会上判「通过」。这属于评审输入补全，不是写 M2 代码。
3. **对账口径去中文依赖（F-3）**：6.1 改写为按 `ku_wei_bian_ma` 聚合 `base_goodscount`；若坚持用 `kuctype`，先修编码或在 SQL 里显式转码，并把容忍度写进冻结材料。
4. **把「TEST-* 数据不可作证据」写成冻结前置**（F-4）：评审时凡涉及数量比对的检查，一律引用生产只读采样批次（`harness/data/` 的 manifest），不得引用 dev 的 `TEST-UP-*`/`TEST-DOWN-*`/`PROBE-*`。

## 三之二、冻结准备三件套（2026-11-30 16:20 补产出）

用户 m10126 问「还不能开工 M2 吗」后确认：**M2 实施不能开工**（冻结评审未过、M3 未放行），
但**评审输入可以补齐**。按 m10134 选定的范围产出三份草案，**均为评审会附件，不是 M2 实施代码**：

| 产物 | 文件 | 解决哪几项 | 状态 |
|---|---|---|---|
| 附录 F 修订草案 | `harness/plans/M2-appendix-F-revision-draft.md` | 1.1、1.2、1.3、2.1、2.2、2.3、6.x | 草案，待评审会裁定 4 项 |
| 账本 DDL 草案（V023+） | `harness/plans/M2-ledger-ddl-draft-V023.sql` | 2.x、3.x、4.x、5.x、9.x、10.x | 草案，**未纳入迁移目录、不会被执行** |
| 对账口径定稿 SQL | `harness/plans/M2-reconciliation-sql-draft.sql` | 6.1、6.2、10.2 | RECON_1 已实跑通过；RECON_2 口径待裁定；RECON_3 dev 不可取证；RECON_4 载体未建 |

对账 SQL 的真实库实测结论（只读账号 `wms_s1_ro`，`zo_wms@192.168.89.128:3306`）：

- **RECON_1 通过**：按 `(ku_wei_bian_ma, cus_code)` 聚合 `wv_stock.base_goodscount` → 6 行，无中文依赖；
- **RECON_2 口径存疑**：附录 F 的 `goods_qua × chl_shl = base_goodscount` 只有 2/6 成立，
  4 行 DRIFT 全在 `chl_shl=50` 的 RL001；同单位比较 `goods_qua = base_goodscount` 则 6/6 成立
  → `chl_shl` 语义须评审会裁定，裁定前只告警不熔断；
- **RECON_3 dev 无区分度**：`wm_to_down_goods.order_id` 46/46 为 NULL，`NOT EXISTS wm_notice_conf`
  恒判「全部在途」；42/46 行是 `TEST-DOWN-0-*`；
- **批次维度不可取证**：`wv_stock` ← `wm_in_qm_i` / ← `wm_om_qm_i` 左连接均 6/6 unmatched；
- **污染标记列 = `id`**（`TEST-UP-0-*` / `TEST-DOWN-0-*`），不是 `order_id`（全 NULL）。

**结论：18 项 C 里 16 项的「载体缺失」已解除（DDL 草案 + 对账 SQL + 附录 F 修订草案齐备），
但仍需评审会逐项判定为通过 —— 载体齐备 ≠ 冻结通过。** 新增待裁 4 项：1.1 双键定义、
2.1 PUTAWAY/TRANSFER 触发点范围、6.1/6.2 容忍度、6.3 `chl_shl` 语义。

## 四、未做与边界

- 未创建任何 M2 表、未写任何 M2 代码、未改附录 F 正文（等评审会；本轮只产出**修订草案**）。- 三件套草案均**未纳入迁移目录**、未被任何调度器引用、未被任何测试执行。
- `PUTAWAY`/`TRANSFER_*` 触发点未逐一锁定（j6 入库/移位链路较长，需要评审会指定范围后专项核对）。
- 生产只读数据未获取，`6.2/6.3/5.3` 的表达式即使定稿也无法立即取证。
- 补充（2026-11-30 14:20）：`S1EventType.Action` 的全部追加点已枚举（见 2.1 行），其中 5 条 COMPLETED 路径是账本 `PUTAWAY` 的候选触发点，冻结评审需逐条裁定「触发 / 不触发」。

## 五、2026-11-30 20:20 纠偏记录（外部评审 + 自查）

外部评审对本轮三件套提出 4 点质疑，逐条核实结果如下：

| # | 质疑 | 核实结论 | 处置 |
|---|---|---|---|
| 1 | `PUTAWAY`/`ALLOCATE` 触发点写反 | **口头建议错、仓库草稿对**：§6.6 附录 F L500-505 明确 `PUTAWAY`=j6 `ToShelvesServiceImpl`→`wm_to_up_goods`、`ALLOCATE`=生成待下架任务 `wm_om_qm_i(bin_sta IN ('N','I'))`，且「`batchConfirmTask` 只置 `bin_sta='Y'`，绝不重复 ALLOCATE」；`M2-appendix-F-revision-draft.md` L36-37 已按此写；错的是我在对话里给的裁定建议 | 对话层面更正；文档无需改动 |
| 2 | 账本 DDL 放 PG 而非 MySQL | **成立**：§3.1(2) 明确 `USE zo_wms`，两表归属 `wms-j6`，与 `wm_to_up_goods`/`wm_om_qm_i`/`wm_to_down_goods`/`wm_notice_conf` 同库同事务才能账实守恒 | `M2-ledger-ddl-draft-V023.sql`（PG 四表）已 stub 作废；新建 `M2-ledger-ddl-mysql-draft.sql`（MySQL 两表，逐列对齐 §3.1(2)） |
| 3 | 双键混用 `bin_id`/`ku_wei_bian_ma`、漏批次主键、`um_id` 无依据 | **成立**：PK 是 8 列 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`；`location_code`←`ku_wei_bian_ma`、`pallet_id`←`wm_to_up_goods.bin_id`/`wm_to_down_goods.bin_id_from`/`wm_om_qm_i.tin_id`；全文档 grep `um_id` 0 命中 | 已按 8 列 PK 重写；并发锁改为行级 `FOR UPDATE` + `version` 乐观锁，不用 `um_id` |
| 4 | 把 `chl_shl` 排除出对账公式会误报 | **方向成立**：§6.6 公式原文含 `COALESCE(md_goods.chl_shl,1)`，箱规≠1 时去掉必全量误报。**但事实描述不准**：实测 `md_goods.chl_shl` = 1/1/**50**（`RL001`=50）并非全为 1；6 行 `wv_stock.goods_qua` 与 `base_goodscount` **全部相等**（含 4 行 `chl_shl=50`），故设计公式 2/6 MATCH、同单位 6/6 MATCH | 对账 SQL 改为「设计公式为主判定 + 同单位比较为诊断 + 近 2 小时变更面扫描」，并写明 `chl_shl` 语义的判定方法（取 1 箱=12 瓶的已知规格生产 SKU 比对），不在语义未定时擅自改公式 |

**顺带撤销的两处设计外造物**：`agent_s1_stock_reservation`（设计无此表，预留即余额表列）与 `agent_s1_stock_reconcile_run`（设计无此表，对账结论写回 `reconcile_status`、明细进 `op_type='RECONCILE_FIX'` 的流水行）。

## 六、2026-11-30 21:1x 补充更正（跨栈写入点核查后）

> 本节更正**上面「2.1 触发点唯一」行**的两处引用，评审会以本节与 `harness/evidence/M2-write-point-check-2026-11-30.md` 为准：

| # | 原表述 | 更正后 | 证据 |
|---|---|---|---|
| 1 | `COMPLETED` 路径含 `WmToDownGoodsServiceImpl:503` | `:503` 是**事件构造链**里的 `.action(...)` 行（`S1OpStateEvent.builder()` 起于 **`:500`**）；真实 UPDATE 在 **`:422`**（`modifyAdPick` 单条）/ **`:439`**（`modifyAdPickList` 批量），共用跃迁钩子 `appendDownPickEvents:461-519` | 证据 §2 T1/T2 |
| 2 | `LoadCheckServiceImpl:132` → 不落账本 | **改判为 `DEDUCT` 路 A 锚点**：`LoadCheckMapper.xml:5-16` 一条 SQL 同时写 `wm_to_down_goods.goods_quaok` 与 `wm_om_notice_h.om_sta='复核完成'` | 证据 §2 T3 |
| 3 | （此前 D2 结论）「`ALLOCATE` 本仓无写入点」 | **不成立**：仓内写点 W1 = `waveGen`（`POST /task-confirm/wave` → `update wm_om_qm_i set wave_id=?, bin_sta="N"`）；仓外插入走小时级对账 | 证据 §1 W1 |
| 4 | （此前 D2 结论）「`RELEASE`/`TRANSFER_REVERT` 无埋点载体」 | **不成立**：删除路径 3 条载体 W2/W3/W4（W2 只删 `bin_sta='I'`；W4 硬删不回填 `wm_to_up_goods`、缺撤销原因） | 证据 §1 W2~W4 |

- 该核查为**只读**（源码检索 + dev 只读 SQL），未修改任何业务代码；7 份 M2 冻结材料已同步更正。
