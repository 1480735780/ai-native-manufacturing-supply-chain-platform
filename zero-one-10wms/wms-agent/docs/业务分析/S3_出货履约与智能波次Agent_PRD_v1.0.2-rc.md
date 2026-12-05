# 零壹 AI-Native WMS · S3 出货履约与智能波次 Agent 业务分析与产品需求文档（PRD v1.0.2-rc）

## 0. 修订记录与规范术语表

### 0.1 修订记录

| 版本 | 日期 | 状态 | 变更摘要 |
| :--- | :--- | :---: | :--- |
| v1.0 | 2026-12-01 | 已归档 | 首版草案：10 步出库链路、`Evaluate/Plan → Decider → Execute` 骨架、前置三块轻量闭环与三场景灰区提案 |
| v1.0.1-rc | 2026-12-01 | 已归档 | 第一轮评审修订：补决策表与真值表、订单级剥离、分层原子性、货主隔离与 `O-7` 漏洞、取消拦截矩阵、梯度升级、`Fallback` vs `Baseline` 拆分与 M2 会签清单 |
| **v1.0.2-rc** | 2026-12-01 | **待 M2 三项会签** | 第二轮复审全量收口（R1–R10）：① **R1**：`wm_om_qm_i` 改补 3 列 `source_high_qty / source_mid_qty / source_free_qty`（带守恒约束与未收编 `NULL` 标识），避免拆拣货任务；② **R2**：`M2-SIGN-4` 如实收敛为一期二选一（路 A 复核扣 vs 路 B 回单扣），修正 §9.2 `IN_TRANSIT` 三方锁汇合；③ **R3**：开拣判据反转为安全侧（无事件按已开拣禁撤波），撤波点锁全波 active 行防半波孤儿并补写 `REVERTED`；④ **R4**：`S3-INV-03` 移回 `S3-B` 决策表作 `B-02c`（带 `单量 < min_orders`）；⑤ **`M2-SIGN-3` 降级**：无需流水表补列，改为 `op_type` + `biz_idem_key` 前缀白名单断言 + S3 异常单 1:1 释放上限；⑥ **R5–R10**：统一 `S3.DEADLINE`、D-0 补全阈值、收窄 `EXPEDITE_REPICK_IN_WINDOW`、错开仓经理升级(`T-4m`)与事前授权(`T-1m`)并设动作白名单、明确 `L_i` 未知按大额处理、打通 `C-01` 回流模块 3、吞吐目标与 `B-06` 防御兜底定值化 |

### 0.2 规范术语表

| 术语 | 规范定义 |
| :--- | :--- |
| **`S2-B` / `S3-A` / `S3-B` / `S3-C`** | 带场景前缀的唯一编号：`S2-B` 指 S2 收货验收；`S3-A` 缺货/抢货分配；`S3-B` 波次放行两难；`S3-C` 短拣与复核齐套 |
| **`deadline(order\|wave)`** | 唯一统一生死线基准：`cutoff_time - min_op_duration - safety_margin`（D-0 登记，§4.2） |
| **`deadline_alarm`** | 绑定 `deadline` 的强制唤醒闹钟，用于等待池、等攒波与催上架，到期强制重判并防重复等待循环 |
| **`hard_block`** | 确定性硬拦截（安全、温层、渠道隔离、禁拆单齐套），由领域代码一票否决，不唤醒 Agent |
| **`zero_cross_pool`** | 渠道三层漏斗禁跨池约束：普通/`UNKNOWN` 渠道仅消耗 `free`，禁止消耗或借调高/中门槛预留池 |
| **`Fallback`（安全兜底）** | 超时、熔断或降级时采用的保守处置方案，保证零越权 |
| **`Baseline`（对照基线）** | 用于指标 4 反事实对照的最强确定性策略（如 `argmin 总量化损失`），区别于 `Fallback` |
| **`Pre-Authorized Policy`** | 仓经理事先签字生效、带版本与审计留痕的场景超时默认执行预案（限白名单动作，执行确定性 `Baseline`，未签署则超时保持原态） |

---

## 1. 文档元信息、冻结状态与 M2 待会签清单

| 项目 | 内容 |
| :--- | :--- |
| **产品载体** | 零壹仓储管理系统（`zero-one-10wms`） |
| **场景编号与定位** | **S3 · 出货履约与智能波次 Agent**（全局编号体系见 [S1 PRD](./S1_每日巡检与异常自愈Agent_PRD_v1.0.md) §1.2） |
| **目标行业画像** | **电商快消混合仓**（B2B 平台入仓：京东自营 / 天猫超市强效期、整托专车、禁拆单；B2C 电商包裹：单品爆品、多品摘果播种、快递截单） |
| **核心架构骨架** | **`Evaluate/Plan（纯内存计算不写库）→ Decider（RuleDecider / wms-agent）→ Execute（幂等 + CAS + M2 账本）`** |
| **代码核验基线** | 父仓库 HEAD `4ef9a95`：`zowms.sql`、`zowms_views.sql`、`migrate_s1_stock_lot_balance.sql`、`migrate_s1_stock_reservation_ledger.sql`、`migrate_s1_day0_ops_state_event.sql`、`migrate_s1_channel_mapping.sql`、`wms-j6-stockln/.../s1/ledger/*`、`wms-j7-outgoodsmanage`（含 `WmToDownGoodsMapper.xml`、`S1OutboundOpsService`）、`wms-j8-exportmana` |
| **关联文档** | [S1 PRD v1.0](./S1_每日巡检与异常自愈Agent_PRD_v1.0.md)；[S2 PRD v1.1](./S2_入库预约与智能上架Agent_PRD_v1.1.md)；[S1 代码实施设计文档 v2.3-rc1](../implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md) §6.6 附录 F；ADR-018 |

### 1.1 分版本状态与 3 项必会签 + 1 项轻量约定清单

> [!IMPORTANT]
> 本版本为 **`v1.0.2-rc`（会签就绪版）**。以下 **3 项涉及 M2 权威账本的跨仓契约（`M2-SIGN-1` / `M2-SIGN-2` / `M2-SIGN-4`）** 经 M2 Owner 会签闭环、且 **`M2-CONV-3`** 轻量约定确认后，本文档即升级为 **`v1.1` 正式冻结**，随后进入代码实施设计文档。

| 编号 | 类别 | 待会签/确认事项 | 当前代码/DDL 缺口事实 | 拟定契约与选项 |
| :--- | :---: | :--- | :--- | :--- |
| **`M2-SIGN-1`** | **必会签** | **三池混合消耗与原池归还语义**（R1） | `S1LedgerPosting.java` 中 `ALLOCATE` 只增 `allocated_outbound_qty` 不扣 `reserved_high/mid_qty`；同一库位批次单次分配可能同时消耗 `HIGH + FREE`，单值列装不下 | ① `wm_om_qm_i` 增量补 **3 列** `source_high_qty / source_mid_qty / source_free_qty`（不拆拣货任务行，守恒和等于基本单位数量；外部未收编行默认 `NULL`）；② 明确同事务双指令组合或 `S1LedgerService` 封装复合方法 `allocateFromPools / releaseToPools`；③ 明确 TTL 过期后回 `free` 的审计字面量并统一 `S1LedgerOp` 与流水表注释 |
| **`M2-SIGN-2`** | **必会签** | **异常暂存库位回转与已复核拦截冲红** | `IN_TRANSIT` 虚拟位 `location_code='IN_TRANSIT'` 无库位粒度；无已 `DEDUCT` 后拦截退回的标准冲红原语 | ① 确认 `EXC-STAGE-*` 作为真实 `ON_HAND` 暂存库位，同事务执行 `TRANSFER_REVERT(IN_TRANSIT) + PUTAWAY(ON_HAND@EXC-STAGE-*)`；② 若 `M2-SIGN-4` 选用路 A，明确已复核拦截的冲红原语规范 |
| **`M2-SIGN-4`** | **必会签** | **一期 `DEDUCT` 扣库时点二选一 & 期初回填口径**（R2） | `S3-TBD-1` 下承运商揽货交接单尚未建模，一期无"装车交接"触点；`migrate_s1_stock_lot_balance.sql:63` 注释写按回单回填 `IN_TRANSIT` | **一期仅二选一**（须 M2/S4/S5 共同拍板）：<br>• **选项 A（路 A · `LoadCheck` 复核即扣库 + 路 B 同幂等键补录）**：流程顺、计费及时；**代价**：第 8–9 步账实不一致，S4 盘点须排除集货区，复核后拦截须冲红，须同步修订 `migrate_s1_stock_lot_balance.sql:63` 回填口径；<br>• **选项 B（路 B · `wm_notice_conf` 回单才扣库）**：第 8–9 步账实一致、复核后拦截免冲红；**代价**：回单滞后导致 `IN_TRANSIT` 积压与 S5 计费延后。<br>*演进目标*：承运商装车交接扣库归 **`S3-TBD-1` 解冻后**演进 |
| **`M2-CONV-3`** | **轻量确认**（原 `M2-SIGN-3` 降级） | **`locked_temp_qty` 归属隔离（无需流水表补列）** | 代码核验 `LOCK/UNLOCK` 与 `TTL_LOCK/TTL_RESTORE` 当前均无生产调用方，可零成本锁定口径 | 约定 **`TTL_LOCK/TTL_RESTORE` 专归 S1（`biz_idem_key` 前缀 `S1:`）**、**`LOCK/UNLOCK` 专归 S3（前缀 `S3:<REASON>:<exceptionId>`）**；在 `S1LedgerPosting.apply` 增加 `op_type ↔ 前缀` 白名单代码断言与单测；S3 每次 `UNLOCK` 1:1 绑定 `wm_short_pick_exception.id` 且释放量 `≤` 该异常单剩余冻结量，防吃掉 S1 份额 |

| 文档子模块 | 当前状态 |
| :--- | :---: |
| S3 侧业务规则（前置三闭环、三张决策表与真值表、货主隔离、取消拦截、梯度审批、指标与合成数据契约） | **✅ 评审收口完成（随会签关闭一同升 `v1.1` 冻结）** |
| 跨 M2 账本接口（`M2-SIGN-1 / 2 / 4` + `M2-CONV-3`） | **⏳ 待 M2 Owner 会签/确认** |
| 运行态挂起项（`S3-TBD-1 ~ S3-TBD-5`，见 §15） | **⏳ 挂起** |

### 1.2 一期范围与不做清单（Out of Scope）

**一期范围**：
1. 前置三块轻量确定性闭环（先独立落地并验收）：模块 1 轻量分配引擎、模块 2 轻量波次管理、模块 3 轻量短拣与复核齐套闭环（含订单取消/拦截闭环）；
2. 挂载于三模块灰区出口的 S3 Agent 改造：`S3-A`（缺货/抢货分配）、`S3-B`（波次放行两难）、`S3-C`（短拣齐套救急），按「影子期 → 人工确认期」推进。

**一期明确不做**：
- 高门槛预留池跨池借调（严守 `zero_cross_pool`，高门槛池仅等 S1 轴四 TTL 自动释放）；
- 在途临界效期赌发（归 S1 轴四；S3 仅在分配入口按渠道允收门槛做硬过滤）；
- 重型运筹黑盒（不上 OR-Tools / 遗传算法 / 3D 装箱 / 全局线性规划）；
- 独立打包台、称重硬件对接、电子面单打印、承运商揽货交接单与车次排班（归 `S3-TBD-1`）；
- 库存盘亏/盘盈调账（归 S4；S3 仅做原位冻结留痕）；
- 跨货主（不同 `cus_code`）库存挪用、白名单之外的事前授权、未经事前授权的超时自动动作、自动外发客户消息；
- LLM 自造单号/库位/波次组合、LLM 心算金额与效期、`wms-agent` 直连 MySQL；
- 以合成数据结果宣称业务价值或作为 live 放量依据。

---

## 2. 业务背景、10 步全链路与领域边界

### 2.1 电商快消仓出货履约的 3 个核心低效场景

1. **缺货 / 多单抢货人工扯皮**：高违约金禁拆单大单与可拆单散客争抢有限合规现货时，基础分配只能先到先得或报缺货；调度与运营需跨多页与群聊核对库存、在途卸货、拆单运费与罚则，耗时 20~30 分钟且易误截单。
2. **快截单未凑满波 / 急单撞 WIP 凭经验拍脑袋**：截单逼近但未达经济波次规模，早放浪费拣货人工、晚放撞复核高峰整批违约；急单插队难以快速权衡合波、急单小波与顺延草稿波的综合损益。
3. **短拣无同级现货时跨部门喊话卡死整车**：实拣不足且货架无替代位时，拣货、班组长、入库月台、调度与运营来回沟通在途上架进度、拆单可行性与踢单损益，拖延整车发运。

### 2.2 10 步出库全链路与分工

**出货履约**为 10 步主链；**智能波次**是其中承上启下的拣货作业调度策略。全链路 7 步为纯确定性执行，仅在步骤 2、3、5/7 三处商业两难灰区挂载 Agent（注：`DEDUCT` 主锚点选步骤 7 路 A 还是步骤 10 路 B 以 `M2-SIGN-4` 会签结论为准）：

```mermaid
flowchart LR
    P1["1.接单审单<br/>(确定性)"] --> P2["2.库存批次分配<br/>(确定性+S3-A灰区)"]
    P2 --> P3["3.波次策略调度<br/>(确定性+S3-B灰区)"]
    P3 --> P4["4.放行派工<br/>(确定性)"]
    P4 --> P5["5.拣货下架<br/>(确定性+短拣上报)"]
    P5 --> P6["6.二次播种<br/>(确定性)"]
    P6 --> P7["7.复核齐套<br/>(确定性+S3-C灰区/路A候选)"]
    P7 --> P8["8.打包称重贴标<br/>(确定性/TBD-1)"]
    P8 --> P9["9.集货装车<br/>(确定性)"]
    P9 --> P10["10.承运交接回单<br/>(确定性/路B候选)"]

    P2 -.->|"GRAY: 缺货/抢货"| AG_A["S3-A Agent"]
    P3 -.->|"GRAY: 未满波/撞WIP"| AG_B["S3-B Agent"]
    P7 -.->|"GRAY_PENDING: 短拣齐套"| AG_C["S3-C Agent"]
```

### 2.3 五条工程化硬边界

1. **确定性识别，异步参谋**：同步单单准入 `< 300ms`（P95）不等大模型；常规 80%~90% 单据与全部 `hard_block` 由确定性代码处置。
2. **候选集由代码生成，LLM 仅排序与解释**：LLM 不得生成或篡改订单号、库位、批次与波次组合；金额与耗时全部由后端确定性代码算出；只有 1 个合法解时方案数为 1。
3. **Agent 只输出 Proposal，严禁直写业务表**：一切写回经领域服务 + 4 级单向锁序 + `preconditionHash` CAS 重验完成。
4. **受控只读工具，禁止自由 SQL**：跨表取数全走白名单只读工具，结论经 `snapshotToken` 回链至原始单据与 `config_hash`。
5. **分级熔断、人授权执行、强基线反事实对照**：降级不降低责任边界；Agent 价值必须通过对比最强确定性 `Baseline`（而非弱 `Fallback`）证伪。

### 2.4 跨场景限界上下文

| 关联域 | 职责边界与协同契约 |
| :--- | :--- |
| **`wms-j7-outgoodsmanage`** | 出货履约核心域：分配引擎、波次主模型与放波、短拣闭环、复核齐套、取消拦截 |
| **`wms-j6-stockln`（M2 账本）** | 权威库存账本域：S3 严禁另建平行库存表，统一调用 M2 账本（受 `M2-SIGN-1/2/4` 与 `M2-CONV-3` 约束） |
| **`wms-j8-exportmana`** | 波次导出与回单域：`wm_notice_conf` 承担路 B `DEDUCT` 扣库或同幂等键补录 |
| **`wms-agent`** | 灰区编排与提案域：受控只读取证、Proposal 生成、审批与回链；不直连 MySQL |
| **S1（巡检自愈）** | 未放行前分配/组波 + 放行后局部短拣齐套归 S3；放行后全仓停摆、跨工序调岗、全仓切线/改配车次/外包、在途拒收灰区归 S1。S3 放波优先读 S1 轴二净有效产能 $R_k^{\text{net}}$ |
| **S2（入库上架）** | S2 供给 `pro_source` 与特采隔离标；`S3-C` 催上架仅发协作单，不越权写 S2 表 |
| **S4（盘点调优）** | S3 短拣原位 `LOCK` 产生线索供 S4 盘点；盘亏调账归 S4；若 `M2-SIGN-4` 选路 A，S4 循环盘点须排除集货待发区 |
| **S5（计费洞察）** | S3 产出履约、拆单运费、短拣损耗流水供 S5；S3 经济账单价经 S0（ADR-018）同源取自 S5 校准策略 |
| **既有 `app/scan` & `/agent/query`** | S1~S5 全部完工前旧 `app/scan` 照常兜底；问数 Agent（`/agent/query`）通过新增 L0 只读工具承接波次/预留池/短拣追问，永不写回 |

---

## 3. 现有系统缺口诊断与前置改造优先级

### 3.1 代码核验缺口总表（基线 `4ef9a95`）

| 编号 | 核验事实 | 处置要点 | 优先级 | 依赖 |
| :--- | :--- | :--- | :---: | :--- |
| **D-0** | `wm_om_notice_h` 缺 `channel_code`、`cutoff_time`、`allow_split`；旧表数量/日期/保质期多为 `varchar` | 建立 D-0 判据注册表（§4）+ 新增 `wm_om_fulfill_ext` + 统一解析规范化层 | **P0** | — |
| **O-1** | 仓内无 `INSERT INTO wm_om_qm_i` 分配链路；`delMission` 仅删 `bin_sta='I'` | 落地模块 1 轻量分配引擎（§5.2），`wm_om_qm_i` 增量补 3 列 `source_high_qty / source_mid_qty / source_free_qty`，补齐 `cancelAllocation` | **P0** | M2-SIGN-1, D-0 |
| **O-2** | `genWave` 仅拼时间戳字符串置 `bin_sta='N'`；`wave_to_down` 仅视图；无波次主表与撤波入口 | 落地模块 2 轻量波次管理（§5.3），新增 `wm_wave_h` + `wm_wave_release_gate` | **P0** | O-1 |
| **O-3** | `WmToDownGoodsServiceImpl.removeDownGoods` 硬删不回填库存；`LoadCheck` 无禁拆单齐套门禁 | 落地模块 3 短拣与齐套闭环（§5.4），废除硬删，新增 `wm_short_pick_exception` + `EXC-STAGE-*` 暂存位 | **P0** | O-1, O-2, M2-SIGN-2 |
| **O-4** | `wm_om_qm_i.bin_sta`（`I/N/Y`）与 `wm_in_qm_i` 语义相反；`bin_id` 跨表同名异义 | 执行分表枚举写死（§3.2）；新表统一 `location_code` / `pallet_id` | **P0** | — |
| **O-5** | 外部预写 `wm_om_qm_i` 绕过渠道/效期过滤且存在 1 小时账本超卖窗口 | 落地候波前同步收编校验（§3.2）：以 `source_*_qty IS NULL` 识别未收编行，重跑硬过滤 + 同步补登 `ALLOCATE` | **P0** | O-1, M2-SIGN-1 |
| **O-6** | `om_sta` 全仓仅见 `计划中` / `复核完成` / `已删除` | 沿用 M2 Q2 `md_om_sta_whitelist`（`复核完成` 为首项）；完整枚举归 `S3-TBD-2` | **P1** | M2 Q2 |
| **O-7** | **拣货更新货主串改漏洞（连带阻塞缺陷）**：`WmToDownGoodsMapper.xml:27-50`（`updateByGoodsAndOrder`）允许 `SET cus_code = #{cusCode}`，且 `:47-49` 与 `:57-97`（`updateBatchByGoodsAndOrder`）仅按 `(goods_name, im_cus_code)` 定位行，不带主键与 `cus_code` | **P0 强制修复**：禁止 `UPDATE` 改写 `cus_code`；定位条件强制改为按主键 `id`（或 `id + cus_code`），确保货主隔离不被拣货更新击穿 | **P0** | — |
| **O-8** | 打包、称重、电子面单贴标、承运商揽货交接单与车次排班空白 | 登记为 `S3-TBD-1` | **TBD** | — |

### 3.2 `bin_sta` 分表口径与外部预写行同步收编

1. **出库任务表 `wm_om_qm_i.bin_sta` 枚举写死**：`I` = 已分配未分波次；`N` = 已分波次放行待下架；`Y` = 已确认下架。严禁复用入库表 `wm_in_qm_i` 语义。
2. **外部预写行候波前同步收编（`S3-FR-IN-01`）**：
   - 上游外部系统直接插入的 `wm_om_qm_i(bin_sta='I', wave_id IS NULL)` 其 `source_high_qty / source_mid_qty / source_free_qty` 均为 `NULL`（未收编标识），**严禁直接进入波次池**；
   - 进入模块 2 候波池前必须同步执行收编门禁：① 重跑全部硬过滤（温层、货主 `cus_code`、三层渠道漏斗、S2 特采隔离标、效期门槛与可信度）；② 在 M2 账本同步补登 `ALLOCATE`（验守恒）并回填 `source_high_qty / source_mid_qty / source_free_qty`（满足三列和等于规范化基本单位数量）；
   - 任一校验不通过立即隔离至 `DATA_MISSING` 或 `RED` 异常台，禁止组波，消除 1 小时账本漂移与超卖风险。

---

## 4. D-0 判据注册表

### 4.1 注册表规范

每个进入决策表与确定性引擎的判据必须登记来源、类型、一致性级别与缺失动作。

### 4.2 一期判据首版

| 编号与判据 | 类别 | 来源 | 一致性 | 缺失 / 不可解析动作 |
| :--- | :--- | :--- | :---: | :--- |
| `S3.CUS_CODE` 货主编码 | `SAFETY_HARD` | `wm_om_notice_h.cus_code` / `wm_om_qm_i.cus_code`（**唯一货主隔离维度**；`im_cus_code` 仅作来源单号，不参与隔离） | `STRONG` | `DATA_MISSING` |
| `S3.GOODS_TEMP` 商品温层 | `SAFETY_HARD` | `md_goods.cf_wen_ceng` | `STRONG` | `DATA_MISSING` |
| `S3.ORDER_QTY` 需求量与单位 | `SAFETY_HARD` | `wm_om_notice_i.base_goodscount` / `goods_qua` + `base_unit`（规范化为 3 位小数且 `> 0`） | `STRONG` | `DATA_MISSING` |
| `S3.LOT_EXPIRY` 批次生产日期与保质期 | `SAFETY_HARD` | `s1_stock_lot_balance.pro_data` + `md_goods.bzhi_qi`（须 `> 0`） | `STRONG` | 该批次排除出高/中门槛候选集 |
| `S3.CHANNEL_CODE` 目标渠道 | `BUSINESS_POLICY` | `wm_om_fulfill_ext.channel_code` 优先 → `s1_channel_mapping(P2~P5)` → 未命中记 `UNKNOWN` | `STRONG` | 落 `UNKNOWN`（受 `S3-INV-01` 约束仅扣 `free`） |
| `S3.CHANNEL_GATE` 渠道允收门槛 | `SAFETY_HARD` | `PolicyProvider`（渠道 × 品类，冻结 `config_hash`） | `STRONG` | 高/中门槛配置缺失则进 `DATA_MISSING` |
| `S3.S2_ISOLATION` S2 特采隔离标 | `SAFETY_HARD` | 批次属性（禁发高门槛渠道） | `STRONG` | 不可判定时保守排除出高门槛候选集 |
| `S3.LOT_TRUST` 批次效期可信度 | `SAFETY_HARD` | `s1_stock_lot_balance.lot_trust_level` | `STRONG` | `LOW` 未检短保批次排除出高门槛候选集 |
| `S3.ALLOW_SPLIT` 拆单许可 | `SAFETY_HARD` | `wm_om_fulfill_ext.allow_split` ∧ `PolicyProvider`（平台/客户禁拆白名单一票否决）；另设 `allow_line_qty_split`（默认 `false`） | `STRONG` | 缺省按 `false`（禁止拆单，Fail-Safe） |
| `S3.CUTOFF_TIME` 刚性截单时刻 | `SAFETY_HARD` | `wm_om_fulfill_ext.cutoff_time` ← 承运商/平台截单日历 ← `wm_om_notice_h.delv_data` | `STRONG` | `DATA_MISSING`（剔出自动分配/波次池） |
| `S3.DEADLINE` 统一生死线（R5） | `BUSINESS_POLICY` | 唯一基准：**`deadline(order\|wave) = cutoff_time - min_op_duration - safety_margin`**（`min_op_duration` 与 `safety_margin` 按作业形态/场景在 `PolicyProvider` 配置）；`B-01`、`C-02`、三场景 `deadline_alarm`、缓冲窗 `T_buf = deadline - buffer_offset` 与梯度升级时刻全部由此唯一基准派生 | `STRONG` | 依赖参数缺失则禁止自动放波/挂起 |
| `S3.BUFFER_OFFSET` 截单缓冲窗偏移（R5） | `BUSINESS_POLICY` | `PolicyProvider`（按仓 × 温层 × 波次形态配置，用于推导 `T_buf = S3.DEADLINE - buffer_offset`） | `STRONG` | 缺失禁止自动组波 |
| `S3.URGENT_LOSS_THRESHOLD` 急单延误损失门槛（R5） | `BUSINESS_POLICY` | `PolicyProvider`（元；与 `S3.IS_URGENT_ORDER` 联动） | `STRONG` | 缺失则仅按 `order_priority` 与平台标签判定 |
| `S3.IS_URGENT_ORDER` 高优急单判据 | `BUSINESS_POLICY` | 确定性规则：`order_priority = URGENT` ∨ 平台极速/当日达标签 ∨ `L_i ≥ S3.URGENT_LOSS_THRESHOLD` | `STRONG` | 缺省按 `false`（普通单） |
| `S3.SMALL_LOSS_THRESHOLD` 小额分级授权阈值 `θ_small`（R5） | `BUSINESS_POLICY` | `PolicyProvider`（元；区分小额 B2C 与大额审批分级） | `STRONG` | 缺失或 `L_i` 不可算时**一律按大额处理**（Fail-Safe） |
| `S3.CARRIER_CODE` 承运商编码 | `MASTER_DATA` | `wm_om_fulfill_ext.carrier_code` / `wm_om_notice_h.re_member` | `STRONG` | 缺失剔出承运商分桶转人工指定 |
| `S3.LEDGER_BAL` M2 权威余额 | `RUNTIME_FACT` | `s1_stock_lot_balance`（`ON_HAND`，排除 `DRIFT_FROZEN`） | `STRONG` | 熔断行一律排除；不可用则挂起 |
| `S3.WIP_CAP` 复核/拣货 WIP 安全上限 | `RUNTIME_FACT` / `BUSINESS_POLICY` | 优先读 S1 轴二 $R_k^{\text{net}}$ 换算配额（`S3-TBD-3`）；未接入或超时则退化为 `PolicyProvider` 静态 WIP 上限 | `BOUNDED_STALE` | 超时降级静态上限并打标 |
| `S3.WAVE_POLICY` 波次经济参数 | `BUSINESS_POLICY` | `PolicyProvider`（`min_orders`、`max_orders`、`max_lines`、`min_wip`） | `STRONG` | 缺失禁止自动组波 |
| `S3.PENALTY_COST` 违约金与拆单运费 | `BUSINESS_POLICY` | `PolicyProvider`（同源复用 S1 经济账与 S5 校准单价） | `BOUNDED_STALE` | 缺失标 `UNVERIFIED`（禁用 live 批准，且分级按大额处理） |
| `S3.S2_INBOUND_ETA` 月台在途同款货预计上架 | `RUNTIME_FACT` | S2 只读接口 | `BOUNDED_STALE` | 超时/缺失不生成等补货/催上架选项 |
| `S3.SHORT_PICK_REASON` 短拣原因码 | `RUNTIME_FACT` | `NOT_FOUND` / `DAMAGED` / `EXPIRED` / `WRONG_LOT` | `STRONG` | `DATA_MISSING`（拒绝提交） |

### 4.3 缺失处理原则

1. `SAFETY_HARD` 判据缺失或不可解析 → 进 `DATA_MISSING` 挂起或排除对应候选资源，绝不降级放行；
2. 软约束（巷道前缀、SKU 聚类特征、进单速率）缺失 → 降级至“仅硬分桶 + 截单优先 + 容量上限”，记录 `SOFT_CRITERIA_MISSING`；
3. 旧表 `varchar` 数量/日期/保质期经唯一规范化适配层输出 `{value, unit, parseStatus}`。

---

## 5. 核心架构与前置三块轻量确定性闭环规格（P0 / P1 基线）

### 5.1 统一架构与最小表变更清单

全部三块模块统一采用 **`Evaluate/Plan（纯内存不写库）→ Decider（RuleDecider / wms-agent）→ Execute（幂等 + CAS + M2 账本）`**。数据库变更收敛为：**新增 4 张极薄业务表 + `wm_om_qm_i` 增量补 3 个来源池数量列**：

| 表名 | 变更类型 | 职责与粒度 |
| :--- | :---: | :--- |
| **`wm_om_fulfill_ext`** | 新增 | 订单级 1:1 扩展（关联 `wm_om_notice_h`）：`cus_code`、`channel_code`、`channel_tier`、`cutoff_time`、`carrier_code`、`allow_split`、`allow_line_qty_split`、`order_priority`、`order_profile`、`alloc_status`、`gray_proposal_id` |
| **`wm_om_qm_i`** | 增量补 3 列 | 新增 **`source_high_qty / source_mid_qty / source_free_qty`**（`DECIMAL(14,3) NULL`）：与单个拣货任务行一一对应（不向作业层拆任务行），满足守恒 `source_high_qty + source_mid_qty + source_free_qty == 规范化基本单位数量`；外部预写未收编行三列均为 `NULL` |
| **`wm_wave_h`** | 新增 | 波次主表（5 态机）：`wave_id`、`warehouse_code`、`wave_type`、`temp_zone`、`carrier_code`、`cutoff_time`、`status`、`order_count`、`line_count`、`kicked_order_count`、`config_hash`、`version` |
| **`wm_wave_release_gate`** | 新增 | 集群放波门禁（主键 `warehouse_code`，每仓 1 行），专供放波事务 `FOR UPDATE` 串行复查 WIP |
| **`wm_short_pick_exception`** | 新增 | 短拣异常表（4 态机）：关联原 `wm_om_qm_i.id`、应拣/实拣/短缺量、`remaining_locked_qty`、`reason_code`、`status`、`repick_depth`、`auto_unlock_count`、`lock_ttl_at`、`gray_proposal_id` |

---

### 5.2 模块 1 · 轻量出库分配引擎（`S3-FR-M1-*`）

- **`S3-FR-M1-01`（触发时机、吞吐定值与并发模型，R10）**：
  - 按仓库（`warehouse_code`）单线程串行执行，放弃全局线性规划，追求局部最优与强一致；
  - **4 类触发时机**：① 新出库单准入微批触发（每 1~3 秒聚合一批）；② 定时兜底扫描；③ S2 上架完成事件触发等待池重跑；④ 撤单/释放库存事件触发等待池重跑；
  - **容量与吞吐定值目标**：同步单单准入校验 `< 300ms`（P95）；按仓串行微批分配吞吐目标 **`≥ 300 订单行/秒/仓`**（大促峰值口径：单微批 200 行、P95 批次处理耗时 `≤ 650ms`，通过批内预载候选批次 + 有序批量加锁达标，代码实施阶段压测验证）。
- **`S3-FR-M1-02`（排队序与目标取舍）**：
  - 正常态排队顺序：**`cutoff_time ASC → channel_weight DESC → create_date ASC`**；
  - *设计取舍*：常规态以截单优先保整体准点率与高吞吐；仅资源不足进入 `S3-A` 灰区时，才切入延误总损失 $L_i$ 精细博弈。
- **`S3-FR-M1-03`（货主硬隔离 + 三层渠道漏斗 + 三列来源池归还，R1）**：
  - 分配与库存筛选严格限定在**同一货主 `cus_code`** 内，严禁跨货主消耗或挪用；
  - 记 `free = physical_qty - reserved_high_qty - reserved_mid_qty - locked_temp_qty - allocated_outbound_qty`；
  - 高门槛先扣 `reserved_high_qty` 不足再扣 `free`（排除 S2 特采隔离标、`lot_trust_level=LOW` 未检短保及不达 $P_{\text{high}}$ 批次）；中门槛先扣 `reserved_mid_qty` 再扣 `free`；普通/`UNKNOWN` 仅扣 `free`（`zero_cross_pool`）；
  - **混合池消耗与原池归还语义（待 `M2-SIGN-1` 会签定稿）**：同一库位批次单次分配同时消耗 `HIGH`（$q_h$）与 `FREE`（$q_f$）时，保持单条 `wm_om_qm_i` 任务行不拆行，精准记录 `source_high_qty = q_h`、`source_mid_qty = 0`、`source_free_qty = q_f`（三列和严格等于该行规范化基本单位数量），并在同事务对 M2 账本记账；释放（`cancelAllocation` / 撤挪 / 踢单）时按三列各自数量原池归还（未超 `ttl_expires_at` 的 $q_h / q_m$ 归还 `reserved_high/mid_qty`，已超 TTL 则归还 `free` 并写 `TTL_EXPIRED_TO_FREE` 审计流水）。
- **`S3-FR-M1-04`（贪心选位与分层原子性）**：
  - 贪心选位：`FEFO（pro_data ASC） → 同批单储位够拿优先 + Best-Fit → location_code ASC`；
  - **分层原子性（凑满才落单，不落半单）**：
    - `allow_split = false`（禁拆单平台/组合套装）：**整单原子**——订单全部行内存试算均凑满才统一落 `wm_om_qm_i(bin_sta='I', source_*_qty)` + M2 `ALLOCATE`（幂等键 `ALLOC:<qm_id>`）；任一行缺货则整单 0 落库直接进 `S3-A` 灰区；
    - `allow_split = true`（允许拆单）：**订单行级原子**——整行凑满才落，缺货行入 `S3-A` 灰区；
    - **行内部分满足口径**：某行需 100 仅余 80 时默认视为“凑不满”（不自动落 80）；仅当 `allow_line_qty_split = true`（默认 `false`）时，才允许 `S3-A` 生成行内拆量发 80 的候选选项。

---

### 5.3 模块 2 · 轻量波次管理与确定性组波（`S3-FR-M2-*`）

- **`S3-FR-M2-01`（5 态生命周期与订单级剥离）**：
  - 状态机：`DRAFT → RELEASED（bin_sta='N'） → PICKING → COMPLETED` + `CANCELLED` / `CANCELLED_EMPTY`；
  - **撤波与剥离边界**：
    - `DRAFT` 与**经 `S3-FR-M2-02` 判定为未开拣的 `RELEASED`** 允许**波次级撤波**（`CANCELLED`，`wm_om_qm_i` 退回 `bin_sta='I', wave_id=NULL`，撤波不撤库存分配）；
    - 已进入 **`PICKING`** 的波次，**禁止波次级撤销与整体重组**，仅允许经两条受控通道执行**订单级剥离**：① `S3-C` 的 `KICK_ORDER_PROTECT_WAVE`；② §5.5 订单取消/拦截通道；
    - 剥离时同事务更新 `wm_wave_h.order_count -= 1`、`line_count -= n`、`kicked_order_count += 1`、`version += 1`；波次进入 `COMPLETED` 判定为“全部未剥离（active）行完成下架复核”；若全部订单被剥离，波次转 `CANCELLED_EMPTY`。
- **`S3-FR-M2-02`（“已开拣”安全侧三级判据与防半波孤儿，R3）**：
  1. **一级主判（`wm_ops_state_event` 当前轮 `attempt_seq`）**：
     - 存在该波次任一行 `stage=DOWN_PICK` 且 (`action=STARTED` ∧ `start_source=EXPLICIT_SCAN` ∨ `action=COMPLETED`) → **已开拣**（禁止波次级撤波）；
     - 存在 `CREATED` / `ASSIGNED`（或仅有 `start_source=INFERRED_ASSIGN`）且无上述 `EXPLICIT_SCAN` 开拣/完成事件 → **候选未开拣**（进入二级/三级校验）；
     - **该波次在事件表中无任何记录**（例如 `s1.event.enabled=false` 或埋点缺失）→ **未知，保守按已开拣处理，禁止波次级撤波**（如现场确实未动货，仅允许拣货班组长在核实实物后经人工复核解锁通道执行）；
  2. **二级实拣防漏**：任一行存在 `wm_to_down_goods.goods_quaok > 0` → **已开拣**；
  3. **三级事务硬兜底（物理防半波孤儿）**：撤波事务对**全波所有 active 行**按有序主键执行点锁更新 **`WHERE id IN (全波active行有序id) AND bin_sta='N'`**——若任一行已变 `'Y'`（例如纸单作业绕过开始扫码直接提交完成），受影响行数 `<` 预期 active 行数，**整事务立即回滚**，绝不产生“已拣行留成孤儿、未拣行退回池”的半波状态；撤波成功时同事务补写一条 `REVERTED` 事件，下次重新放波递增 `attempt_seq`。
- **`S3-FR-M2-03`（硬分桶与三形态启发式切片）**：
  - 硬分桶 `(warehouse_code, temp_zone, cutoff_bucket, carrier_code)`；
  - 三形态分流：`B2B_BULK`（整托/专车独立成波）、`SINGLE_ITEM`（单品单件按 SKU 聚合）、`MULTI_ITEM`（按 `(巷道前缀, 首 SKU)` 排序后按 `max_orders / max_lines` 切片）；常规满波先出 `DRAFT` 草稿由调度员一键放行。
- **`S3-FR-M2-04`（集群强一致放波与点锁更新）**：
  - 外层 Redis 分布式锁防多实例定时任务空转；
  - 内层放波事务对 `wm_wave_release_gate(warehouse_code)` 执行 `FOR UPDATE`，锁内复查真实待复核/在拣 WIP，先查出待放行的 `wm_om_qm_i.id` 并按 **`id ASC` 排序**，再执行点锁更新 **`WHERE id IN (有序主键列表) AND bin_sta='I' AND wave_id IS NULL`**（规避 MySQL RR 隔离级别范围条件 gap 锁），受影响行数不符即回滚。

---

### 5.4 模块 3 · 轻量短拣与复核齐套闭环（`S3-FR-M3-*`）

- **`S3-FR-M3-01`（废除硬删 + 原位冻结 + 归属隔离 TTL，`M2-CONV-3`）**：
  - 彻底废除 `WmToDownGoodsServiceImpl.removeDownGoods` 硬删路径；现场上报 `实拣 < 应拣` 落 `wm_short_pick_exception`（`OPEN → RESOLVING → RESOLVED / ESCALATED`），并记录 `remaining_locked_qty = 短缺量`；
  - 短缺量经 M2 账本 `RELEASE + LOCK` 原位冻结（`biz_idem_key` 严格遵循 `S3:<REASON>:<exceptionId>`，与 S1 的 `TTL_LOCK/TTL_RESTORE` 隔离）并推送线索给 S4；
  - 分原因限次 TTL：`DAMAGED` / `EXPIRED` 永不自动释放仅强升级；`NOT_FOUND` / `WRONG_LOT` 到期且 S4 未接管时最多自动释放 1 次（`auto_unlock_count <= 1`），每次 `UNLOCK` 须 1:1 绑定 `wm_short_pick_exception.id` 且释放量 `≤ remaining_locked_qty`（更新后扣减至 0），从业务与账本断言双层防误放 S1 锁；二次短拣强制永久锁定并升级。
- **`S3-FR-M3-02`（限深自动补拣）**：
  - 复用模块 1 逻辑排除原异常储位执行自动补拣，限定 **`max_auto_repick_depth = 1`**；同级现货够且预计补拣完成时刻 `≤ S3.DEADLINE(wave)` 则绿区自动生成补拣任务，否则转 `S3-C` 灰区（`GRAY_PENDING`）。
- **`S3-FR-M3-03`（`LoadCheck` 复核齐套硬门禁与扣库口径，R2 / R9）**：
  - **禁拆单齐套 UI/接口硬门禁**：`allow_split = false` 订单任一行未齐套，复核台物理禁用放行按钮且后端接口 `hard_block` 拒绝提交（独立于短拣异常决策表）；
  - **温层/效期不符自动回流**：复核台扫描发现温层或效期不符时，除 `hard_block` 阻止放行外，**自动生成 `EXPIRED` 或 `WRONG_LOT` 短拣异常单**进入 `S3-FR-M3-01` 原位冻结与补拣/灰区闭环，不形成死路；
  - `allow_split = true` 订单经显式截断后，放行齐套行，短缺行转待发子单或标缺货退款；
  - **`DEDUCT` 扣库时点（以 `M2-SIGN-4` 会签二选一结论为准）**：统一使用幂等键 `DEDUCT:<om_notice_id>:<line_id>`，确保路 A（复核完成/显式截断）与路 B（`wm_notice_conf` 回单）绝不双扣。
- **`S3-FR-M3-04`（通用「已拣实物暂存/回库」能力，`M2-SIGN-2`）**：
  - 主数据配置真实 `ON_HAND` 异常暂存库位（`EXC-STAGE-*`）；
  - 凡涉及已下架实物离开原出库流程（`S3-C` 踢单或 §5.5 订单取消拦截），同事务执行 `TRANSFER_REVERT(IN_TRANSIT) + PUTAWAY(ON_HAND@EXC-STAGE-*)`（待 `M2-SIGN-2` 会签），彻底消除长期挂死在虚拟 `IN_TRANSIT` 位的幽灵货；随后明确走向：① **暂存留单**（在 `EXC-STAGE-*` 挂原单占用等待补齐次班发运）；或 ② **生成回库归位任务**放回存储位释放至可售池。

---

### 5.5 订单取消、修改与退款拦截处置矩阵（`S3-FR-CAN-01`）

| 拦截/取消发生时订单所处阶段 | 确定性处置路径 | 账本与实物动作 |
| :--- | :--- | :--- |
| **未分配 / `S3-A` 灰区挂起中** | 直接标记订单取消，关闭挂起 Proposal | 无账本写回 |
| **已分配未放波（`bin_sta='I'`）** | 调用模块 1 `cancelAllocation` | 按 `source_high/mid/free_qty` 三列原池归还（`M2-SIGN-1`） |
| **已放波未开拣（`RELEASED`）** | 从 `wm_wave_h` 剥离更新计数 + 调用 `cancelAllocation` | 同上三列原池归还 |
| **已开拣 / 复核前（`PICKING`）** | 经受控订单级剥离通道移出波次；未拣行释放占用 | 已下架实物调用 **`S3-FR-M3-04` 通用回库能力**（`IN_TRANSIT → ON_HAND@EXC-STAGE-*` → 回库归位） |
| **已复核完成（未发车 / 已发车）** | 若尚未发车且实物拦截成功：选路 A 则走冲红退库流（`M2-SIGN-2`），选路 B 则免冲红直接走 `S3-FR-M3-04` 回库；已发车则转在途拦截与 S2 退货隔离 | 已发车不改出库账，走逆向退货 |

---

### 5.6 统一系统硬不变量（代码断言守卫，R4）

以下 **3 条**为系统前置硬不变量，由分桶/账本/更新层代码断言保证（不再放入决策表；原 `S3-INV-03` 急单路由规则已移回 `S3-B` 决策表作 `B-02c`）：

- **`S3-INV-01`（渠道隔离不变量）**：`channel_code = UNKNOWN` 或普通渠道严禁动用 `reserved_high_qty` / `reserved_mid_qty`（`zero_cross_pool`），违例直接抛账本异常拒写；
- **`S3-INV-02`（硬分桶不变量）**：波次池严格按 `(warehouse_code, temp_zone, cutoff_bucket, carrier_code)` 硬分桶，物理上不存在混温层/混截单成波输入；
- **`S3-INV-04`（货主边界不变量）**：分配、挪用与拣货更新严格限定在同一 `cus_code` 内（须配合修复 `O-7`）。

---

## 6. 场景 `S3-A` · 缺货/抢货分配灰区（步骤 2，挂载模块 1 `GRAY` 出口）

### 6.1 决策单元与确定性指标

- **决策单元**：**出库订单（`om_notice_id`）**（与 `allow_split=false` 整单原子及整单暂缓动作一致）；
- 渠道净剩余效期比例（仅作硬门槛准入，不达 $P_c$ 直接排除）：$r_{\text{net}}(c) = (\text{剩余保质天数} - \text{履约与在途验收天数}(c)) / \text{总保质天数}$；
- 延误总损失 $L_i$（同源复用 S1 轴一公式，单位元）与拆单附加成本 $C_{\text{split}}$（新增运费 + 包材/作业工时），全部由后端确定性代码算出。

### 6.2 MECE 决策表（按编号顺序首个命中生效；真值表见附录 A.1）

| 编号 | 判定条件 | 结果 | 唤 Agent |
| :--- | :--- | :--- | :---: |
| **A-00** | `S3.CUS_CODE` / `S3.GOODS_TEMP` / `S3.ORDER_QTY` / `S3.CUTOFF_TIME` 任一缺失或不可解析；或高/中门槛缺少 `S3.CHANNEL_GATE` | `DATA_MISSING`：挂起补录，不放行 | 否 |
| **A-01** | 模块 1 内存试算在同货主三层漏斗内按 `allow_split` 分层原子性**全部凑满** | 🟢 绿区：落 `wm_om_qm_i(bin_sta='I', source_*_qty)` + M2 `ALLOCATE` | 否 |
| **A-02** | 模块 1 试算**凑不满**（不落半单），且存在至少 1 条合法活路（合规拆单 / S2 同货主月台在途货预计早于 `S3.DEADLINE(order)` / 同货主未放行 `bin_sta='I'` 低违约单可挪用） | 🟡 `ALLOC_CONFLICT_PENDING`：异步提案 | **是** |
| **A-03** | **兜底行**：其余所有无任何合法腾挪解的组合（物理无解） | 🔴 红区：标红缺货报警交采购/客服 | 否 |

### 6.3 灰区合法动作（严格 3 个，`zero_cross_pool` 禁借高门槛池）

| `actionType` | 含义 | 硬约束 |
| :--- | :--- | :--- |
| **`SPLIT_SHIP_PARTIAL`** | 合规拆单先发有货部分，缺货转补发子单 | `allow_split = false` 物理禁止生成；行内部分满足仅当 `allow_line_qty_split = true` 时允许 |
| **`HOLD_WAIT_REPLENISH`** | 整单暂缓入等待池，等 S2 上架后自动重跑模块 1 | 必须绑定 **`deadline_alarm`**（§6.4）；到点或 `S2-B` 验收翻车提前唤醒且禁止重复推荐同一等待项 |
| **`PREEMPT_UNRELEASED_ORDER`** | 调用 `cancelAllocation` 释放**同货主（`cus_code`）**且未放行（`bin_sta='I'`）的低违约单占用，优先保当前高违约单 | 严禁跨货主挪用；严禁动已放行（`RELEASED/PICKING`）单；同货主跨店铺须会签并脱敏（§10.2） |

### 6.4 `deadline_alarm` 与防风暴

- **`S3-FR-A-01`**：`HOLD_WAIT_REPLENISH` 绑定 `deadline_alarm = S3.DEADLINE(order)`；到期或依赖的 S2 预约取消 / `S2-B` 质检温层拒收时立即提前踢出重判，禁止死循环再次推荐等待。
- **`S3-FR-A-02`**：同仓、同货主、同 SKU、同截单档 5 分钟内多单缺货合并生成 1 张提案，执行按 `proposalId + optionId + omNoticeId` 独立幂等，单单 CAS 漂移仅该单置 `STALE`（`PARTIALLY_EXECUTED`）。

---

## 7. 场景 `S3-B` · 波次放行两难灰区（步骤 3，挂载模块 2 `GRAY` 出口）

### 7.1 决策单元与前置前提

- **决策单元**：同硬分桶候波池（已满足 `S3-INV-02` 无混温层/混截单）；
- 候选波次的具体订单列表、预计工时与 WIP 增量 100% 由模块 2 生成校验，LLM 不得拼装单号。

### 7.2 MECE 决策表（按编号顺序首个命中生效；真值表见附录 A.2，R4 / R5 / R10）

记 `Q_wip` 为当前剩余安全 WIP 配额，`min_wip` 为最小经济波次所需 WIP，`D = S3.DEADLINE(wave)`，`T_buf = D - S3.BUFFER_OFFSET`：

| 编号 | 判定条件 | 结果 | 唤 Agent |
| :--- | :--- | :--- | :---: |
| **B-00** | 候波订单缺失 `S3.CUTOFF_TIME` / `S3.CARRIER_CODE` / `S3.GOODS_TEMP` 或策略缺失 `S3.DEADLINE` / `S3.BUFFER_OFFSET` | `DATA_MISSING`：剔除出候波池，人工补齐 | 否 |
| **B-01** | **`now > D`**（已过统一生死线 `S3.DEADLINE(wave)`，物理来不及在安全边际内完成最小波次作业） | 🔴 红区：拦截报警，交 S1 轴一切线接管 | 否 |
| **B-02a** | 待波单量 `≥ min_orders`，且整批切波 WIP `≤ Q_wip`（无论是否含急单，满波优先保经济性） | 🟢 绿区：确定性生成 `DRAFT` 波次草稿，供调度一键放行 | 否 |
| **B-02c** | **含高优急单**（`S3.IS_URGENT_ORDER = true`），**单量 `< min_orders`**，且急单小波所需 WIP `≤ Q_wip`（原 `S3-INV-03` 移回表内） | 🟢 绿区：确定性直通切出急单独立小波 `DRAFT` 草稿，不等攒单 | 否 |
| **B-02b** | 无急单，待波单量 `≥ min_orders`，整批 WIP `> Q_wip`，但 `Q_wip ≥ min_wip` | 🟢 绿区：确定性按 `Q_wip` 切出最大合法 `DRAFT` 子波草稿，余单留池等待 | 否 |
| **B-03** | 无急单，时间充裕（`now < T_buf`），且（单量 `< min_orders` 或 `Q_wip < min_wip` 暂待下游消化） | 🟢 绿区静默等待：继续攒单 / 待 WIP 释放（按事件去重不重复刷直通率，见 §13.2） | 否 |
| **B-04** | 无急单，单量 `< min_orders`，已进缓冲窗（`T_buf ≤ now ≤ D`），且 `Q_wip` 够放本批小波 | 🟡 `WAVE_CONFLICT_PENDING`：发小波保 SLA vs 带闹钟等攒波 | **是** |
| **B-05a** | 无急单，已进缓冲窗（`T_buf ≤ now ≤ D`），且 `Q_wip <` 本批最小放波需求（普通波次撞 WIP 红线） | 🟡 `WAVE_CONFLICT_PENDING`：顺延未放行低赔付 `DRAFT` 波腾配额 vs 拆极小波保最急单 | **是** |
| **B-05b** | **含高优急单**（`S3.IS_URGENT_ORDER = true`），且整批/急单小波放行将突破 `Q_wip`（急单撞 WIP 红线） | 🟡 `WAVE_CONFLICT_PENDING`：切出急单小波 vs 顺延未放行低赔付 `DRAFT` 草稿波 | **是** |
| **B-06** | **防御性兜底行**（按附录 A.2 理论不可达；命中即发 P1 规则漂移告警） | 🔴 红区：标红升级调度主管/仓经理人工排波 | 否 |

### 7.3 灰区合法动作（严格 4 个）

| `actionType` | 含义 | 硬约束 |
| :--- | :--- | :--- |
| **`RELEASE_SMALL_WAVE_NOW`** | 立刻生成小波草稿并提请放行 | 放波仍须过 `wm_wave_release_gate` 行锁复查 WIP（**唯一可纳入事前授权白名单的动作**） |
| **`HOLD_WAIT_CONSOLIDATE`** | 带 `deadline_alarm`（`wake_at ≤ S3.DEADLINE(wave)`）再等 10~15 分钟攒波 | 到点自动唤醒，若 `now ≥ D` 则由 `B-01` 拦截或仅允许放小波，禁止无限续等 |
| **`INSERT_URGENT_WAVE`** | 仅把高优急单独立切为急单小波优先排入放行队列 | 须校验急单小波不破 WIP 硬顶 |
| **`DEFER_LOW_PENALTY_DRAFT_WAVE`** | 顺延尚未放行（**仅限 `DRAFT` 态**）的低违约损失波次腾出 WIP 配额 | 严禁撤回已 `RELEASED/PICKING` 波次；若顺延导致**跨截单档**，强制明示预计延误损失并须运营会签 |

---

## 8. 场景 `S3-C` · 短拣与复核齐套异常灰区（步骤 5/7，挂载模块 3 `GRAY_PENDING` 出口）

### 8.1 MECE 决策表（按编号顺序首个命中生效；真值表见附录 A.3，R5 / R6 / R9）

> 注：复核台“禁拆单订单企图不齐套强行放行”已归位至 §5.4 `S3-FR-M3-03` 的 UI/接口硬门禁；复核发现温层/效期不符会自动生成 `EXPIRED/WRONG_LOT` 短拣异常单并直接进入下表，形成闭环。

| 编号 | 判定条件 | 结果 | 唤 Agent |
| :--- | :--- | :--- | :---: |
| **C-00** | 实拣数 `< 0`、`> 应拣数`、不可解析，或缺失 `S3.SHORT_PICK_REASON` | `DATA_MISSING`：拒绝提交，提示重录 | 否 |
| **C-01** | 复核/短拣触发源为**温层或效期不符**（`EXPIRED` / `WRONG_LOT` 首次检出且尚未落短拣单） | 🔁 **拦截并自动转单**：`hard_block` 阻止复核放行，同事务自动生成短拣异常单、原位冻结并回流进入 `C-02 ~ C-04` 判定（不形成死路） | 否 |
| **C-02** | `repick_depth = 0`，同货主同温层同效期档存在现货替代位，且 **`now + repick_est_duration ≤ S3.DEADLINE(wave)`** | 🟢 绿区：原位 `RELEASE+LOCK` + 自动生成补拣任务 | 否 |
| **C-03** | 满足以下之一且存在至少 1 条合法救急活路：① `repick_depth = 0`、同级现货够但常规补拣超过 `S3.DEADLINE(wave)`；② 同级现货不足或已达二次短拣上限（`repick_depth ≥ 1`） | 🟡 `SHORT_PICK_GRAY`：原位冻结 + 异步提案 | **是** |
| **C-04** | **兜底行**：其余无任何合法救急路径（如无现货、无在途、禁拆单且独家专车无法踢单） | 🔴 红区：标红升级仓经理与运营转延误善后 | 否 |

### 8.2 灰区合法动作（严格 4 个，R6 收窄为本截单档内加急补拣）

| `actionType` | 适用条件与含义 | 硬约束 |
| :--- | :--- | :--- |
| **`EXPEDITE_REPICK_IN_WINDOW`** | **仅当同级现货存在、常规补拣超 `S3.DEADLINE(wave)` 但加急直拣仍可赶上本截单档 `cutoff_time` 时生成**：派发最高优先加急现货补拣（跳过常规批次排队直达复核台） | **严禁改配次班车次或篡改截单分桶**（不引入第三种波次剥离通道；跨车次改配留待 `S3-TBD-1` 解冻或交 S1 切线接管） |
| **`TRIGGER_S2_EXPEDITE_PUTAWAY`** | 向 S2 发起同款在途货加急上架协作任务，上架后自动补拣 | 仅发协作单不写 S2 表；绑定 `deadline_alarm = S3.DEADLINE(wave)`，到点或 `S2-B` 拒收提前唤醒禁循环 |
| **`SHORT_PICK_SPLIT_SHIP`** | 合规拆单：已拣齐部分经 `LoadCheck` 显式截断按实发走扣库，欠货转补发/退款 | `allow_split = false` 物理禁止生成；明示新增运费 |
| **`KICK_ORDER_PROTECT_WAVE`** | 经受控订单级剥离移出本波，释放未拣占用，保整波准点发运 | ① 明示被踢单预计延误损失；② 延误报备文案不自动外发；③ **已下架实物强制执行 `S3-FR-M3-04` 通用暂存/回库闭环（`EXC-STAGE-*`）** |

---

## 9. 4 级单向锁序、全事务方全景与账本对账（`S3-NFR-LOCK-*`）

### 9.1 4 级单向锁序（设计无环，须并发压测 IT 验证）

所有涉及多表写回的事务统一按如下单向顺序加锁，且事务外执行全部慢 I/O（LLM、HTTP、通知推送）：

```text
Level 0（仅放波事务持有）：wm_wave_release_gate（按 warehouse_code 行锁 FOR UPDATE）
    ↓
Level 1：wm_wave_h（按 wave_id ASC 行锁 FOR UPDATE）
    ↓
Level 2：wm_om_qm_i（先查有序主键，严格按 id ASC 点锁 FOR UPDATE / WHERE id IN (有序id) AND bin_sta=...，避免 RR 隔离级别范围条件 gap 锁）
    ↓
Level 3：s1_stock_lot_balance（按 8 列组合主键字典序升序 FOR UPDATE + version CAS）
    ↓
Level 4：wm_om_fulfill_ext / wm_short_pick_exception → 账本流水 → Proposal 状态回写
```

### 9.2 全部写入 `s1_stock_lot_balance` 的事务方全景（R2 修正）

| 事务方 | 触达层级与桶 | 锁序合规要点 |
| :--- | :--- | :--- |
| **S3 分配 / 取消 / 挪用 / 外部行收编** | Level 2 → Level 3（`ON_HAND`）→ Level 4 | 按 `wm_om_qm_i.id ASC` → 账本 8 列主键升序 |
| **S3 放波 / 撤波** | Level 0（放波）→ Level 1 → Level 2（不改账本） | 点锁有序主键 `IN` 列表更新；撤波校验全波 active 行受影响行数 |
| **S3 短拣冻结 / 补拣** | Level 2 → Level 3（`ON_HAND`）→ Level 4 | 严格自上而下，不逆序回锁 `wm_wave_h` |
| **S3 踢单回转 / `LoadCheck` 路 A `DEDUCT` / `wms-j8` 路 B `DEDUCT`** | Level 1（如剥离）→ Level 2 → Level 3（`IN_TRANSIT` 与 `ON_HAND@EXC-STAGE-*`）→ Level 4 | **三方会在同一批 `IN_TRANSIT` 行上汇合**（并非零冲突）；须统一按 8 列主键升序加锁并用短事务 + 同幂等键防双扣 |
| **S2 上架 / 物理预占** | 上架任务 → 物理预占 → Level 3（`ON_HAND`） | 不碰波次表与 `wm_om_qm_i`，仅在 Level 3 按 8 列主键升序汇合 |
| **S1 慢拍 TTL 释放** | 仅 Level 3（`ON_HAND`，按 8 列主键升序分批短事务） | 每批 ≤ 50 行，不持长锁 |
| **S4 盘点差异过账** | 盘点单 → Level 3（`ON_HAND`，按 8 列主键升序） | 不碰波次表与 `wm_om_qm_i` |

> **严谨声明**：上述全事务方在**设计上按统一锁序无环**；实际在 MySQL InnoDB Repeatable-Read 下的防死锁与 `IN_TRANSIT` 锁等待表现，须在代码实施阶段通过**多事务方并发压测集成测试（IT）**给出运行时证据。

### 9.3 强守恒对账关系

1. `Σ wm_om_qm_i(bin_sta IN ('I','N') 且已收编) 规范化基本单位数量 == Σ s1_stock_lot_balance(ON_HAND).allocated_outbound_qty`；且每条已收编行满足 `source_high_qty + source_mid_qty + source_free_qty == 规范化基本单位数量`；
2. **按操作归属强等式对账（`M2-CONV-3`）**：`Σ 未关闭 wm_short_pick_exception.remaining_locked_qty == Σ 流水表中 (op_type='LOCK' 净额 - op_type='UNLOCK' 净额)`（与 S1 `TTL_LOCK/TTL_RESTORE` 完全隔离）；
3. M2 单行守恒：`reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty ≤ physical_qty`（D3 0 容忍，偏差标 `DRIFT_FROZEN` 熔断）。

---

## 10. Proposal 治理、分级权责审批、梯度升级与 `snapshotToken`

### 10.1 Proposal 定位与状态机（R7 错开升级与事前授权时点）

Proposal 是编排对象，承载 1~3 个确定性合法 Option、`Fallback`、`Baseline` 对照快照、`snapshotToken`、`config_hash`、`rationale` 与 `preconditionHash`：

```mermaid
stateDiagram-v2
    [*] --> PENDING_APPROVAL: 候选生成 + 证据包校验通过
    PENDING_APPROVAL --> ESCALATING: 梯度催办(T-15m审批人 / T-8m主管 / T-4m仓经理)
    ESCALATING --> APPROVED: 权责审批通过(绑定optionId+preconditionHash)
    ESCALATING --> PRE_AUTH_EXEC: 达T-1m且存在白名单事前授权预案(执行Baseline)
    ESCALATING --> EXPIRED: 彻底超时且无事前授权(保持原态+P0标红仓经理)
    PENDING_APPROVAL --> APPROVED: 权责审批通过
    PENDING_APPROVAL --> REJECTED: 驳回(结构化原因)
    PENDING_APPROVAL --> VETOED: 质量安全一票否决
    APPROVED --> STALE: 写前CAS重验失败
    APPROVED --> EXECUTING: 4级锁序+CAS通过
    PRE_AUTH_EXEC --> EXECUTING: 锁内复查WIP+CAS通过
    EXECUTING --> EXECUTED: 全部成功
    EXECUTING --> PARTIALLY_EXECUTED: 部分单据漂移
    EXECUTING --> FAILED: 补偿完成/进人工恢复台
```

### 10.2 分级权责对等审批矩阵与零泄露脱敏（R8）

按 **`延误损失 L_i 阈值（S3.SMALL_LOSS_THRESHOLD / θ_small） × 订单形态`** 分级授权。**兜底规则：当 `S3.PENALTY_COST` 缺失或 `L_i` 不可算时，一律按大额处理**（且 `UNVERIFIED` 物理禁用 live 批准，双保险）：

| 场景 | 动作与分级条件 | 主决策 Owner | 强制会签 / 否决 | 强制明示与脱敏规则 |
| :--- | :--- | :--- | :--- | :--- |
| **`S3-A`** | `SPLIT_SHIP_PARTIAL`（小额 B2C，$L_i < \theta_{\text{small}}$）`[须业务方上线前书面确认由运营转调度授权]` | **调度主管**（支持同 SKU 批量勾选） | 质量一票否决 | 明示拆单新增运费 |
| **`S3-A`** | `SPLIT_SHIP_PARTIAL`（大额/B2B/$L_i$未知）或 `HOLD_WAIT_REPLENISH` | **店铺运营** | 质量一票否决 | 明示拆单运费或月台预计上架时间 |
| **`S3-A`** | `PREEMPT_UNRELEASED_ORDER`（**限同货主 `cus_code`**） | **店铺运营**（受益方） | **调度主管**强制会签；若属**同货主跨店铺**，须**被挪店铺运营会签**（仅当被挪店铺 `8min` 未响应且升级至同货主统一运营/仓经理时，方可代为裁决） | **零泄露脱敏**：对单店运营只示“可释放总量、本单避损额、货主净收益”，不露他店订单明细与私密成本 |
| **`S3-B`** | `RELEASE_SMALL_WAVE_NOW` / `HOLD_WAIT_CONSOLIDATE` / `INSERT_URGENT_WAVE` / 同截单档顺延 | **调度主管** | — | 明示工时差、WIP 预测与 `deadline_alarm` |
| **`S3-B`** | `DEFER_LOW_PENALTY_DRAFT_WAVE` 且导致**跨截单档** | **调度主管** | **店铺运营**强制会签 | 强制明示跨截单档预计延误总损失（元） |
| **`S3-C`** | `TRIGGER_S2_EXPEDITE_PUTAWAY` / `EXPEDITE_REPICK_IN_WINDOW` | **调度主管** | — | 明示预计耗时与距截单余量 |
| **`S3-C`** | `SHORT_PICK_SPLIT_SHIP` / `KICK_ORDER_PROTECT_WAVE`（小额 B2C，$L_i < \theta_{\text{small}}$）`[须业务方上线前书面确认授权]` | **调度主管**（支持批量勾选） | 质量一票否决 | 明示预计损失与 `EXC-STAGE-*` 实物归位去向 |
| **`S3-C`** | `SHORT_PICK_SPLIT_SHIP` / `KICK_ORDER_PROTECT_WAVE`（大额/B2B/$L_i$未知） | `SPLIT` 归**店铺运营**；`KICK` 归**调度主管** | `KICK` 须**店铺运营**双签；质量对效期一票否决 | 强制明示被踢单预计延误损失 + `EXC-STAGE-*` 归位去向 |

### 10.3 三级梯度升级与事前授权白名单（R7，`S3-FR-ESC-01`）

1. **梯度催办与升级（全部基于 `S3.DEADLINE`）**：
   - `T - 15min`：每 5 分钟钉钉/企微强提醒主审批人；
   - `T - 8min`：自动抄送并升级对应业务主管；
   - **`T - 4min`**：升级至**仓经理**接管（为仓经理留出 **3 分钟**独立人工介入窗口）；
   - **`T - 1min`**：若仍无人操作且存在有效 `Pre-Authorized Policy`，方触发 `PRE_AUTH_EXEC`。
2. **事前授权预案硬边界（`Pre-Authorized Policy`）**：
   - **可授权动作白名单**：一期**仅允许可逆、无跨单/跨店外部性的 `S3-B · RELEASE_SMALL_WAVE_NOW`**；**严禁**将 `KICK_ORDER_PROTECT_WAVE`、`PREEMPT_UNRELEASED_ORDER`、任何拆单动作或跨截单档顺延纳入事前授权；
   - **执行对象锁定为确定性 `Baseline`**：`PRE_AUTH_EXEC` 仅执行预案锁定的确定性 `Baseline` 动作，**不执行 LLM 排序首选**；执行前须在 `wm_wave_release_gate` 行锁内复查 `Q_wip`，超限则中止并转 `EXPIRED` 标红；
   - **未签署有效预案（默认无预案）**：彻底超时后机器严禁自动动作，保持当前安全态（挂起/草稿/扣留）并 P0 标红仓经理。

### 10.4 `snapshotToken` 证据包契约

- `STRONG`（写前必 CAS 重验）：M2 账本余额、订单与波次状态、`wm_om_qm_i` 占用态与 `source_high/mid/free_qty`、短拣单状态、S2 可上架状态；
- `BOUNDED_STALE`（带 `asOf` 过期阈值）：S1 轴二净产能 $R_k^{\text{net}}$ 与 WIP 快照、近期进单速率、罚则/运费单价、S2 预计上架耗时；
- 必查源缺失/超时/越权或 `config_hash` 漂移 → 标 `UNVERIFIED`，物理禁用 live 批准，退回人工证据卡。

---

## 11. 灰区预算、分级熔断与双轨兜底（`Fallback` vs `Baseline`）

> 预算口径 = `场景 × 仓库 × 自然日`，另设全局月度上限；并发上限按单仓、单实例、全局三层配置。

| 场景 | 同步 SLA | 异步提案预算初值 | 安全兜底 `Fallback`（熔断/超时用） | 最强确定性基线 `Baseline`（指标 4 对照用） |
| :--- | :---: | :--- | :--- | :--- |
| **`S3-A`** | `< 300ms` | `≤ 10s` / `≤ 4,500 tok` / 并发 `≤ 8` | 结构化证据卡 + 建议 `HOLD_WAIT_REPLENISH`（不自动拆/挪） | 零成本确定性选优：**`argmin 总量化成本(延误损失 + 拆单运费)`** 的合法 Option |
| **`S3-B`** | `< 300ms` | `≤ 8s` / `≤ 4,000 tok` / 并发 `≤ 6` | 保守小波草稿供调度手点（无白名单事前授权不自动放波） | 确定性动态截单启发式（按预测 WIP 与固定剩余时长门槛决策发/等） |
| **`S3-C`** | `< 300ms` | `≤ 8s` / `≤ 4,500 tok` / 并发 `≤ 8` | 原位冻结 + 齐套证据卡（不自动拆/踢） | 确定性最小量化损失且满足截单时间的合法救急 Option |

**三级熔断与恢复**：日预算 80% 告警 → **95% 优先降级 `S3-B`（回退确定性启发式）保 `S3-A/C`** → 100% 全切 `Fallback`；防抖连续 10 分钟触发、连续 15 分钟且跨 2 个采样周期渐进恢复（先 A/C 观察 30 分钟，再 B）。

---

## 12. 灰度与上线策略

1. **确定性先行**：P0/P1 三块轻量闭环（含 `O-7` 拣货更新修复与外部行同步收编）必须先于 Agent 独立上线并跑通基线（`RuleDecider` 占位）；安全/合规红线首日强制，软规则（巷道聚类、经济门槛）先 `observe-only`。
2. **Agent 接入与退出**：先接商业权衡价值最高的 `S3-A` & `S3-C`，再接 `S3-B`；严格经历 **影子期 → 人工确认期 → 真实数据对强 `Baseline` 反事实对照**；某场景连续 N 周相对最强 `Baseline` 无显著增益，则退回纯确定性规则。

---

## 13. 线上可观测指标体系（去重口径 + 前置确定性基线）

### 13.1 前置三模块纯确定性业务基线指标（Agent 上线前必立基线）

缺货率、短拣率、一次自动补拣成功率、按时截单率、人均每小时拣货行数（UPH）、`LoadCheck` 禁拆单拦截次数、已拣实物 `EXC-STAGE-*` 24h 归位闭环率。

### 13.2 7 项结果指标 + 3 项过程指标

> **去重口径**：决策单元严格按 **`对象 × 冲突/决策事件`** 去重计数；**`B-03` 静默等待的周期性重检不计入绿区分母**，避免虚刷规则直通率。有效决策单元数 = 去重绿区 + 去重灰区（剔除 `DATA_MISSING` 与红区），确保 `规则直通率 + 异常唤醒率 = 100%`。

| # | 指标 | 口径与判据 |
| :-: | :--- | :--- |
| 1 / 2 | **规则直通率 / 异常唤醒率** | 去重绿区 / 灰区占比，按 `场景 × 日类型` 建基线做漂移告警 |
| 3 | **建议采纳率（三分）** | 剔除 `EXPIRED`/`STALE`；原样 + 修改 + 驳回 = 100% |
| 4 | **Agent 相对强 `Baseline` 增益** | 同灰区 **Agent 方案 vs §11 最强确定性 `Baseline`** 的事后履约差异（`S3-A` 总履约成本更低且高门槛误发=0；`S3-B` 按时截单率×UPH 更优；`S3-C` 当班齐套抢救率与整车准点率更高且禁拆单违规=0、未归位幽灵货=0） |
| 5 | **决策时延** | `T_proposal`（P95：A≤10s / B≤8s / C≤8s）与 `T_approve` 分开统计 |
| 6 | **单次决策成本与 ROI** | 采纳净避损 ÷（Token + 人工工时 + 运维摊销） |
| 7 | **降级覆盖与降级期损失** | 降级时长、兜底采纳率、降级期违约损失 |
| **过程 3 项** | **证据完整率 / 可回链率 / `STALE` 率** | 必查源覆盖率、`snapshotToken` 可溯源率、写前 CAS 失效率 |

**前置数据质量看板**：`DATA_MISSING` 率、`varchar` 可解析率、`channel_code` 映射覆盖与 `UNKNOWN` 占比、`SOFT_CRITERIA_MISSING` 率、`B-06` 防御兜底命中次数（须为 0）。

---

## 14. 合成数据契约（开发与测试期）

- 分类管理：安全合规标准 `REAL`；商业策略 `ASSUMPTION`（`PolicyProvider`）；订单/库存/波次/短拣测试数据由固定种子确定性脚本生成，标 `SYNTHETIC`（严禁 LLM 逐行编造），必须注入脏数据（`varchar` 错乱、缺截单、禁拆单多行部分缺货、单行跨 `HIGH+FREE` 混合池分配、跨货主边界样本、外部预写 `source_*_qty IS NULL` 不合规行、二次短拣、`s1.event.enabled=false` 撤波边界）。
- 独立存放，不混入 `zowms.sql` 或现有 `zowms_test_*.sql`；基于合成数据的验证在 `feature_list.json` evidence 中严格记为 **`synthetic_pass`**，不得宣称业务价值。
- 一期最小规模：1 仓、3 温层、2 货主（含同货主 2 店铺验证隔离与脱敏）、200 库位（含 `EXC-STAGE-*`）、300 SKU、3 档渠道 + `UNKNOWN`、1,000 张混合出库单，逐格覆盖附录 A 全部真值表组合。

---

## 15. 运行态挂起项（TBD）

| 编号 | 挂起项 | 一期策略 | 解冻条件 |
| :--- | :--- | :--- | :--- |
| **`S3-TBD-1`** | 打包台、称重硬件、电子面单打印、承运商揽货交接单与车次排班（含装车交接扣库终态与跨车次改配） | 缺口登记；以截单时钟 + `LoadCheck` + 回单闭合 | 补齐打包/面单/交接单/车次模型与硬件契约 |
| **`S3-TBD-2`** | 上游 `channel_code` / `cutoff_time` 正式透传与 `om_sta` 完整枚举 | `wm_om_fulfill_ext` + `s1_channel_mapping` + `md_om_sta_whitelist` 兜底 | 上游补齐列与枚举表并核验 |
| **`S3-TBD-3`** | S1 轴二动态净产能 $R_k^{\text{net}}$ 实时对接 & 旧 `app/scan` 出货异常退位 | 未接入前用静态 WIP 上限；旧 `app/scan` 照常兜底 | S1 运行态放行且 S1~S5 完工收敛入口 |
| **`S3-TBD-4`** | S2 加急上架协同事件闭环 & S4 异常储位触发式盘点闭环 | 先落地协作待办单与人工盘点解锁台 | S2 上架任务模型与 S4 盘点上线联调 |
| **`S3-TBD-5`** | 真实企业数据接入与反事实业务价值验证 | 合成数据记 `synthetic_pass` | 接入真实数据并通过强 `Baseline` 对照 |

---

## 16. 交互形态、关键卡片草图与五角色验收标准

沿用形态 B（右侧零泄露 AI 抽屉），按 RBAC 隔离视图与按钮：

### 16.1 三张核心 Proposal 卡片结构草图

```text
┌─ [S3-A 缺货抢货 · 受益运营拍板 + 调度与被挪店会签] ── 距生死线 14m ───┐
│ 订单 OM-8801 (京东自营 · 禁拆单 · 货主 C01) 缺纯牛奶 20 箱             │
│ 证据锚点: [M2账本快照] [S2月台在途ETA] [罚则策略 v12]  ✔ VERIFIED      │
│ ---------------------------------------------------------------------- │
│ ★ 推荐 Option 1: 挪用同货主未放行低优单 20 箱 (已脱敏: 4 单, 非本店铺)  │
│   确定性算账: 保京东避损 ¥3,000 - 被挪单预计延误 ¥60 = 净避损 ¥2,940    │
│ ○ Option 2: 整单暂缓等 S2 月台补货 (预计 14:40 上架, 距生死线余 20m)    │
│ (注: 京东禁拆单，拆单选项已由规则层隐藏)                                │
│ [批准 Option 1]  [批准 Option 2]  [驳回/人工分配]  [质量一票否决]       │
└────────────────────────────────────────────────────────────────────────┘

┌─ [S3-B 波次放行两难 · 需调度主管拍板] ──── 距生死线 12m ───────────────┐
│ 分桶: W01 · 冷藏 · 16:00 顺丰 · 多品波 (当前 18 单 < 门槛 50 单)       │
│ 复核台 WIP: 当前 210 / 上限 260 (预计 15:00 进常温高峰)  ✔ VERIFIED    │
│ ---------------------------------------------------------------------- │
│ ★ 推荐 Option 1: 立刻放小波 (18 单, +18 WIP ≤ 260, 多走 8min 保截单)    │
│ ○ Option 2: 带闹钟再等 12min 攒波 (wake_at=14:52, 预计撞高峰风险高)    │
│ (事前授权: 已签 v2 · T-4m升级仓经理, T-1m无人处理则执行Baseline放小波)  │
│ [批准 Option 1]  [批准 Option 2]  [驳回]                               │
└────────────────────────────────────────────────────────────────────────┘

┌─ [S3-C 短拣齐套救急 · 调度主签 + 运营双签] ── 距生死线 11m ─────────────┐
│ 波次 BC-20261201-03 · 订单 OM-9012 (天猫超市 · 禁拆单) 短拣面膜 3 箱   │
│ 现场动作: 原位 A-01-03 已冻结(LOCK/S3) · 一次补拣无同级现货 ✔ VERIFIED │
│ ---------------------------------------------------------------------- │
│ ★ 推荐 Option 1: 踢出本单保整波准点发运 (保波内其余 14 单 ¥12,000)      │
│   确定性明示: 被踢单预计延误损失 ¥800 · 已拣 7 箱自动转入 EXC-STAGE-01  │
│ ○ Option 2: 催 S2 月台加急上架补拣 (月台预计 15m, 距生死线余 11m 高危)  │
│ [同意 Option 1 (需双签)]  [同意 Option 2]  [驳回/人工协调]             │
└────────────────────────────────────────────────────────────────────────┘
```

### 16.2 五角色核心验收标准（Given / When / Then）

| 角色 | 验收场景（Given / When / Then） |
| :--- | :--- |
| **店铺运营 / 货主** | **Given** 货主 C01 店铺 A 的京东禁拆单缺货且同货主店铺 B 有未放行低优单；**When** `S3-A` 生成提案；**Then** 抽屉不展示拆单按钮、店铺 B 订单明细已脱敏、审批须调度会签及店铺 B 确认（超时 8m 方升级货主统一运营/仓经理代裁），批准后按 `source_high/mid/free_qty` 原池释放并完成大单分配 |
| **调度主管** | **Given** 冷藏 16:00 分桶仅 18 单且进入 `T_buf`；**When** `S3-B` 推送提案并批准放小波；**Then** 放波经 `wm_wave_release_gate` 行锁复查 WIP 并按有序主键 `IN` 列表更新 `wm_om_qm_i.bin_sta='N'`，未超限成功放行 |
| **拣货/复核班组长** | **Given** 某禁拆单订单在 `LoadCheck` 尚缺 1 行未齐套，或复核扫出效期不符；**When** 班组长尝试复核完成；**Then** 缺行直接 UI/接口 `hard_block`，效期不符 `hard_block` 并自动生成 `EXPIRED` 短拣单回流模块 3 |
| **质量主管** | **Given** 某 `S3-A` 提案处于待审批态且该批次新检出效期异常；**When** 质量主管点击一票否决；**Then** Proposal 立即转 `VETOED`，订单中止分配并转隔离/人工处置 |
| **仓经理** | **Given** 某 `S3-B` 提案已签事前授权 v2 且至 `T-4m` 无人处理；**When** 升级至仓经理接管台后至 `T-1m` 仍无人操作；**Then** 系统锁内复查 `Q_wip` 通过后自动执行确定性 `Baseline`（放小波）并标红留痕；若未签事前授权或为 `S3-A/C`，则超时保持原态不自动执行 |

---

## 17. 实施衔接顺序与代码实施文档前置输入

1. **Gate 0 · 关停 3 项 M2 会签（`M2-SIGN-1 / 2 / 4`）+ 确认 `M2-CONV-3` 与小额审批授权转移**：闭环后本 PRD 升为 **`v1.1` 冻结**；
2. **Slice 0 · P0 地基与漏洞修复**：4 张极薄表 + `wm_om_qm_i` 3 列 `source_high/mid/free_qty` MySQL 迁移与独立 schema 冒烟、修复 **`O-7` 拣货更新 `cus_code` 串货漏洞**、`S1LedgerPosting.apply` 前缀白名单断言、旧表 `varchar` 规范化层；
3. **Slice 1 ~ 3 · 前置三块轻量闭环**：模块 1 分配引擎（含外部行 `source_*_qty IS NULL` 同步收编）→ 模块 2 `wm_wave_h` 波次、安全侧撤波与点锁放波 → 模块 3 短拣原位冻结、补拣、`LoadCheck` 齐套门禁与 `EXC-STAGE-*` 通用回库（含订单取消拦截）；每片配真实 MySQL 并发集成测试（IT，含 `IN_TRANSIT` 三方并发压测与 `≥ 300 行/秒/仓` 吞吐验证）；
4. **Slice 4 · 合成数据与附录 A 真值表全覆盖验收**（`synthetic_pass`）+ 建立 §13.1 确定性业务基线；
5. **Slice 5 · S3 Agent 灰区接入（先 `S3-A` & `S3-C`，后 `S3-B`）**：白名单只读工具、`snapshotToken`、分级审批、梯度催办与白名单事前授权、预算熔断、影子期 → 人工确认期；
6. **Slice 6 · 真实数据对强 `Baseline` 反事实对照与 live 评审**（`S3-TBD-5`）。

---

## 附录 A：三张决策表完整条件真值表（单测逐格断言基线）

> 每个有效输入组合**恰好命中且仅命中 1 行**；测试套件须对以下每一行构造边界用例并断言单命中。

### A.1 场景 `S3-A` 真值表（前置已满足 `S3-INV-01 / 04`）

| 判据完整 | 内存试算整单/整行凑满 | 存在合法活路(拆/等/挪) | 唯一命中行 |
| :---: | :---: | :---: | :---: |
| 否 | 任意 | 任意 | **A-00** (`DATA_MISSING`) |
| 是 | 是 | 任意 | **A-01** (绿区分配) |
| 是 | 否 | 是 | **A-02** (灰区提案) |
| 是 | 否 | 否 | **A-03** (兜底红区) |

### A.2 场景 `S3-B` 真值表（前置已满足 `S3-INV-02`，急单路由已完全收归表内）

| 判据完整 | `now ≤ D` | 有急单 | 单量 `≥ min_orders` | 进缓冲窗(`now ≥ T_buf`) | WIP 状态 | 唯一命中行 |
| :---: | :---: | :---: | :---: | :---: | :--- | :---: |
| 否 | 任意 | 任意 | 任意 | 任意 | 任意 | **B-00** (`DATA_MISSING`) |
| 是 | 否 | 任意 | 任意 | 任意 | 任意 | **B-01** (过生死线红区) |
| 是 | 是 | 否 | 是 | 任意 | 整批 WIP `≤ Q_wip` | **B-02a** (绿区满波草稿) |
| 是 | 是 | 是 | 是 | 任意 | 整批 WIP `≤ Q_wip` | **B-02a** (绿区满波草稿) |
| 是 | 是 | 是 | 否 | 任意 | 急单小波 WIP `≤ Q_wip` | **B-02c** (绿区急单独立小波) |
| 是 | 是 | 否 | 是 | 任意 | 整批超限但 `Q_wip ≥ min_wip` | **B-02b** (绿区按配额切子波) |
| 是 | 是 | 否 | 是 | 否 | `Q_wip < min_wip` | **B-03** (绿区等待 WIP 消化) |
| 是 | 是 | 否 | 是 | 是 | `Q_wip < min_wip` | **B-05a** (灰区普通波撞 WIP) |
| 是 | 是 | 否 | 否 | 否 | 任意 | **B-03** (绿区静默攒单) |
| 是 | 是 | 否 | 否 | 是 | `Q_wip` 够放小波 | **B-04** (灰区发小波 vs 等攒波) |
| 是 | 是 | 否 | 否 | 是 | `Q_wip` 不够放小波 | **B-05a** (灰区普通波撞 WIP) |
| 是 | 是 | 是 | 是 | 任意 | 整批 WIP `> Q_wip` | **B-05b** (灰区急单撞 WIP) |
| 是 | 是 | 是 | 否 | 任意 | 急单小波 WIP `> Q_wip` | **B-05b** (灰区急单撞 WIP) |
| 防御兜底（理论不可达） | — | — | — | — | — | **B-06** (红区 + P1 规则漂移告警) |

### A.3 场景 `S3-C` 真值表（前置已满足 `S3-INV-04`；禁拆强放已归 `LoadCheck` 门禁）

| 录入合法 | 首次检出温层/效期不符(未落短拣单) | `repick_depth = 0` 且有同级现货 | `now + repick_est ≤ D` | 存在合法救急活路(含加急直拣/催S2/拆/踢) | 唯一命中行 |
| :---: | :---: | :---: | :---: | :---: | :---: |
| 否 | 任意 | 任意 | 任意 | 任意 | **C-00** (`DATA_MISSING`) |
| 是 | 是 | 任意 | 任意 | 任意 | **C-01** (拦截并自动转短拣单回流) |
| 是 | 否 | 是 | 是 | 任意 | **C-02** (绿区自动补拣) |
| 是 | 否 | 是 | 否 | 是 | **C-03** (灰区含 `EXPEDITE_REPICK_IN_WINDOW`) |
| 是 | 否 | 是 | 否 | 否 | **C-04** (兜底红区) |
| 是 | 否 | 否 | 任意 | 是 | **C-03** (灰区催S2/拆单/踢单) |
| 是 | 否 | 否 | 任意 | 否 | **C-04** (兜底红区) |
