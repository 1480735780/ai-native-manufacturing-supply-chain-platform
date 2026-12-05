# A5 / R4 上游补列请求书（`channel_code` 与 `unit_cost_ref`）

> 状态：**待上游交付**（本仓不 ALTER 共享表）
> 对应会签项：`harness/plans/s1-open-signoffs.md` A5、`harness/plans/M2-data-source-remediation-tracking.md` R4 与「货值口径」
> 实测日期：2026-12-05（dev `zo_wms`）

---

## 0. 为什么本仓只写请求、不动手

`wm_om_notice_h` 与 `md_goods` 是**共享表**（上游 OMS/ERP 与主数据侧所有），`migrate_s1_channel_mapping.sql:9-11` 已写明「本迁移不 ALTER 上游表」。所以这里给的是**可执行到 DBA 手上的变更单**，不是本仓要跑的迁移。

配套的验收工具已在仓内，列一落就能一条命令判定「能不能用」，不用等下一轮开发。

---

## 1. 现状实测（2026-12-05）

| 表 | 列数 | 目标列 | 行数 | 表内回填源 |
|---|---|---|---|---|
| `wm_om_notice_h` | 35 | `channel_code` 不存在 | **0** | `wm_plat_io` 也是 0 行，推不出渠道 |
| `md_goods` | 54 | `unit_cost_ref` 不存在 | 3 | 54 列里**没有任何** price/cost/value/amount 类列 |

结论：两列都**无法由本仓回填**——既没有列，也没有源数据。必须上游给值，否则「建了列也全是 NULL」，反而是更坏的状态（看起来有了、算出来还是 0）。

---

## 2. 要求一：`wm_om_notice_h.channel_code`

| 项 | 要求 |
|---|---|
| 列名 | `channel_code` |
| 建议类型 | `VARCHAR(32) NULL`（与 `s1_channel_mapping.channel_code`、`ba_platform.platform_code` 同宽） |
| 建议位置 | `order_type_code` 之后（`AFTER \`order_type_code\``），便于人工核对 |
| 注释 | `销售渠道码（上游 OMS 下发；NULL 表示未映射，P1 轨不命中）` |
| 来源 | 上游 OMS/ERP 订单头 |
| 回填 | **必须由上游提供历史映射**；不得用 `store_code`/`om_plat_no` 猜（两者语义不同，猜错会让渠道规则命中错渠道） |
| 索引 | 首期不加；若 P1 轨查询按渠道过滤再议 |

**验收标准**

1. 列存在且类型为 `varchar(32)`；
2. 生产样本非空率 ≥ 95%（先在 dev 装上量再判）；
3. 值域与 `s1_channel_mapping.channel_code` 的已登记渠道一致，无新造码。

**验收命令**

```powershell
python harness/tools/channel_mapping_gate.py     # 其中 upstream.r4.channel_code 由 BLOCKED 转 PASS
```

未达标期间的行为（现状，不得改）：P1 轨永不命中，一律落 P2~P5 业务映射轨；全未命中落 `UNKNOWN`。

---

## 3. 要求二：`md_goods.unit_cost_ref`

| 项 | 要求 |
|---|---|
| 列名 | `unit_cost_ref` |
| 建议类型 | `DECIMAL(18,6) NULL`（金额类与 `wm_bin_reservation`/账本口径同精度；最终以主数据确认为准） |
| 注释 | `参考单位成本（主数据；NULL 表示未知，账本不得当 0 参与冻结判定）` |
| 来源 | 主数据 / 业务方 |
| 回填 | 需业务提供初始值；无初始值时**保持 NULL**，不要填 0——0 会被账本当成真实成本 |
| 约束 | 建议 `CHECK (unit_cost_ref IS NULL OR unit_cost_ref >= 0)` |

**验收标准**

1. 列存在且为数值类型；
2. 非空率 100%（`--min-fill 1.0`）；若业务只肯给一部分，可先用 `--min-fill 0.95` 观察，但**冻结判定不得在非 100% 时引用该列**；
3. 无负值。

**验收命令**

```powershell
python harness/tools/s1_a5_value_column_gate.py                 # 期望 PASS，exit 0
python harness/tools/s1_a5_value_column_gate.py --min-fill 0.95 # 过渡期观察
```

退出码：`0` 达标 / `4` 列已落但数据不达标 / `2` 列未落（BLOCKED，不是达标）/ `3` 缺依赖 / `1` 连接失败。

---

## 4. 落地顺序与回滚

1. 上游发布列（`ADD COLUMN`，允许 NULL，无默认值）→ 立即跑两条验收命令，此时应为 `FAIL`/`BLOCKED` 的中间态（列在、数据没填）。
2. 上游灌初始值 → 再跑命令到 `PASS`。
3. 本仓随后才允许：P1 轨启用、货值参与冻结判定。**两步之间不得提前放开**。

回滚：`DROP COLUMN`（仅在上游变更窗口内执行；本仓无回滚动作）。

---

## 5. 责任与 SLA（待填）

| 项 | 责任方 | 期望日期 |
|---|---|---|
| `channel_code` 列 + 历史回填 | 上游 OMS/ERP + DBA | 待定 |
| `unit_cost_ref` 列 + 初始值口径 | 主数据 + 业务方 | 待定 |
| 验收命令与判定口径 | 本仓（已交付） | 2026-12-05 |

---

## 6. 引用

- 会签：`harness/plans/s1-open-signoffs.md` A5
- 跟踪：`harness/plans/M2-data-source-remediation-tracking.md` R4 / 货值口径
- 工具：`harness/tools/channel_mapping_gate.py`、`harness/tools/s1_a5_value_column_gate.py`
- 证据：`harness/evidence/F-141.md`
