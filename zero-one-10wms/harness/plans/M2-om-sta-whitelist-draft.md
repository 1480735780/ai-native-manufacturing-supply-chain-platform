# M2 `wm_om_notice_h.om_sta` 白名单草案（Q2）

> 目的：把评审要求「按 `wm_om_notice_h.om_sta` 的真实终态枚举写死白名单（仅确认已发运/已回单态才允许触发 `DEDUCT`），
> 严禁把取消/作废态误当出库扣减」落成可执行规则。
> 事实依据：`harness/evidence/M2-write-point-check-2026-11-30.md` §6（dev 库 `wm_om_notice_h` **0 行**，
> 枚举无法从数据反推；本仓只出现 3 个字面量）。

---

## 0. 总原则（Fail-Safe，默认拒绝）

1. **白名单未命中 → 不触发 `DEDUCT`**，只记一条「状态未达扣减条件」的诊断，不猜、不猜终态。
2. 白名单**配置化**，不硬编码在 Java 常量里：新增终态由业务改配置，不发版。
3. 白名单同时承担**排除法**职责：显式排除「已删除 / 作废 / 取消 / 驳回 / 退回 / 关闭」等非扣减态，
   防止未来上游新增状态时被误判为终态。
4. 状态跃迁与数量必须**同一事务**可取：`om_sta` 跃迁时能读到本次作业的完成数量（`wm_to_down_goods.goods_quaok`）。

## 1. 状态分类表（当前可证据化的部分）

| 分类 | 值 | 证据 | 是否允许触发 `DEDUCT` |
|---|---|---|---|
| **非终态（创建态）** | `计划中` | `WmOmNoticeIServiceImpl:136` `item.setOmSta("计划中")` | **禁止** |
| **终态-可扣减（本仓唯一可证）** | `复核完成` | `LoadCheckServiceImpl:56` `OM_STA_REVIEWED`；`LoadCheckMapper.xml:13` 同一条 SQL 写 `b.om_sta='复核完成'` 与 `a.goods_quaok` | **允许（白名单第 1 项）** |
| **终态-作废/删除（排除）** | `已删除` | `zowms_views.sql:47` 视图 `rp_wm_down_and_qm` 用 `om_sta <> '已删除'` 排除 | **禁止** |
| **待上游确认** | `已发运` / `已回单` / `已装车` / `已完成` 等 | 评审提到但**本仓与 dev 库均无证据** | **暂禁止**，待枚举表补齐后逐项评审加入 |

> 评审原文里的「已发运 / 已回单」目前**没有代码或数据佐证**——本仓唯一出现的终态字面量是 `复核完成`，
> `已删除` 只作为排除项出现。因此白名单草案**不能**直接把「已发运/已回单」写成允许项，
> 否则等于把未经证实的状态写成扣减依据。可行的做法见 §4。

## 2. 白名单配置草案

建议落在 `zo_wms` 的业务字典侧（与 `t_s_type` 同级，或新建专用表），字段与既有 `s1_channel_mapping` 风格一致：

```
表：md_om_sta_whitelist
  warehouse_code   VARCHAR(32)  NOT NULL DEFAULT ''   仓库
  om_sta           VARCHAR(64)  NOT NULL                出库通知单状态字面量（精确匹配，不做模糊）
  effect           VARCHAR(16)  NOT NULL                DEDUCT_ALLOW / DEDUCT_DENY
  require_qty_src  VARCHAR(32)  NOT NULL DEFAULT ''    数量来源列（当前固定 goods_quaok）
  effective_from   DATETIME     NULL
  effective_to     DATETIME     NULL
  remark           VARCHAR(255) NOT NULL DEFAULT ''
  PRIMARY KEY (warehouse_code, om_sta)
```

- 默认策略：**库里没有的 `om_sta` 一律按 `DEDUCT_DENY` 处理**（默认拒绝），白名单需要显式登记。
- `DEDUCT_ALLOW` 的行必须同时写 `require_qty_src`，避免「允许了但取不到数量」。

## 3. `DEDUCT` 触发条件（结合两路候选）

| 路 | 触发点 | 数量来源 | 状态校验 | 备注 |
|---|---|---|---|---|
| **路 A（仓内同事务）** | `LoadCheckMapper.xml:5-16` 一键复核：`UPDATE wm_to_down_goods a JOIN wm_om_notice_h b … SET a.goods_quaok=?, b.om_sta='复核完成'` | 同一条 SQL 写入的 `a.goods_quaok`（基本单位换算按 `base_unit`） | 写入前 `b.om_sta` 必须命中 `DEDUCT_DENY` 名单或为空；写入后为 `复核完成` | **原子性最好**：状态与数量同一条 SQL |
| **路 B（j8 回单）** | `ReceiptServiceImpl.java:169` 回单新增（`wm_notice_conf`，仅 `addReceipt`/`importExcel` 写） | 回查 `wm_to_down_goods.goods_quaok`（跨服务、跨事务） | 关联 `wm_om_notice_h.om_sta` 必须命中 `DEDUCT_ALLOW` | 跨服务取数，需防「回单先到、复核后到」乱序 |

- **路 A 优先**：状态与数量同事务写入，不存在乱序窗口；路 B 作为补录路径（复核缺失但回单已到的异常场景）。
- 两路都以 `uk_ledger_biz_idem` 幂等防重：`DEDUCT:<wm_notice_id>:<om_notice_item>`。
- **禁止**：任何路径只要 `om_sta` 命中 `DEDUCT_DENY`（作废/取消/删除类），**一律不扣减实物**，
  且不得用「先扣后冲正」的方式实现（`D3` 数量 0 容忍：漂移冻结，不自动抹平）。

## 4. 与评审「已发运 / 已回单」口径的衔接（不擅自写死）

评审要求「仅确认已发运/已回单态才允许触发」。本仓可证据化的终态是 `复核完成`，两者关系需要业务确认：

| 方案 | 说明 | 代价 |
|---|---|---|
| **A（推荐，需业务一句确认）** | 认定 `复核完成` ≡ 「复核完成即出库确认完成」，直接作为白名单第 1 项；「已发运/已回单」若在 `wm_om_notice_h` 上是**另一个字段或另一个单据状态**，则由上游给出映射 | 需要业务确认一次，代码侧零改动 |
| B | 等上游把 `wm_om_notice_h.om_sta` 统一成同一套枚举（发运/回单），本仓再登记白名单 | 依赖上游改造，M2 时间线不可控 |
| C | 先按 `复核完成` 实现，路 B（回单）留空，等真实枚举到位再开 | M2 第一版少一路扣减，覆盖率下降 |

**M2 第一版按方案 A 实施**，并在账本与对账中登记「白名单当前仅含 `复核完成`」这一事实（覆盖率进 KPI）。

## 5. 需要业务/上游回答（评审会可当场答）

1. `复核完成` 是否等同「出库确认完成、实物已离库」？（方案 A 前提）
2. `wm_om_notice_h.om_sta` 的完整枚举表（含作废/取消类）在哪里维护？能否给一份当前生效的取值清单？
3. 「已发运」「已回单」这两个说法对应 `wm_om_notice_h` 的哪个字段/哪个状态？是否与 `复核完成` 同义？
4. 出库通知单作废时（`removeNoticeH`，W3）是否有**权威的撤销原因**与操作人留痕？若无，M2 只记 `RELEASE` 不记 `TRANSFER_REVERT` 原因。

## 6. 未覆盖

- dev `wm_om_notice_h` 0 行 → 白名单**无法在 dev 端到端验证**，只能靠单元测试构造状态值。
- 上游插入 `wm_om_qm_i` 时的 `bin_sta` 初值是否为 `'I'` 未经真实环境证实（dev 4 行均为 `'I'`/`'N'`，且 `wave_id` 全空）。
