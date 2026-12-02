# M2 数据源整改跟踪（R4 / R6 / 货值口径 / 渠道映射装载）

> 归属：M2 阶段退出前置项第 3 项「数据源整改跟踪」。
> 事实源：设计文档 v2.3-rc1 §3.1(2)、§6.6 附录 F §4.2；M2 冻结会签 D5/Q2；`PROGRESS.md`。
> 本文只记**可核对的事实**与**可执行的验收判据**，不记推测。
> 最后核对：2026-12-01（F-047 落表后）。

## 0. 一句话结论

四条整改项里，**只有 R6 在本仓内可闭环且已在 F-047 闭环**（建表 + 判定器 + 真库 IT）；
其余三条**依赖外部责任方**，本仓能做的是「不阻塞地退化为已知安全值」+ 给出可执行的验收 SQL。
把这三条当成「已完成」是本阶段最大的误判风险：缺列不补齐，
轴四的渠道判定与货值口径永远只能吃 `UNKNOWN` / 空值，而系统不会报错。

## 1. 整改项台账

| 编号 | 缺什么 | 证据（实测） | 责任方 | 本仓当前退化行为 | 完成判据 | 状态 |
|---|---|---|---|---|---|---|
| **R4** | `wm_om_notice_h.channel_code` 列不存在 | 真库 35 列实测无该列；`migrate_s1_channel_mapping.sql:9-11` 已写明「本迁移不 ALTER 上游表」 | 上游 OMS/ERP + DBA | 渠道映射轨 P1 永不命中，一律落到 P2~P5 业务映射轨；全未命中 → `UNKNOWN`；`UNKNOWN` 不得进高门槛预留（I-5） | 列存在且 OMS 透传；抽样单 `channel_code` 非空率 ≥95% | **未闭环** |
| **R6** | `md_om_sta_whitelist` 只有草案、未建表；`S1DeductLedgerHook` 用常量桶兜底 | F-047 前：表不存在、常量桶 1 条 ALLOW + 6 条 DENY；**2026-12-01 复核：dev `zo_wms` 里该表仍不存在**（本仓只交迁移脚本，无自动执行入口），故线上实际走的仍是常量兜底 | 本仓（已闭环）+ 业务方（维护枚举） | 已改为「查表 → 表空/不可读回退常量桶」。种子 7 行与常量桶逐字一致，**行为不变** | 表存在 + 种子 7 行 + `S1OmStaWhitelistMySqlIT` 9 个用例全绿（临时 schema 内已验） | **已闭环（表侧）；枚举扩充与建表执行待业务** |
| **货值口径** | `md_goods.unit_cost_ref` 列不存在 | 真库 54 列实测无该列 | 主数据 + 业务方 | 货值类计算只能吃 0/空，不得参与冻结判定与门槛判定（否则账本会被无知价误冻） | 列存在、有初始值、来源口径书面确认 | **未闭环** |
| **渠道映射装载** | `s1_channel_mapping` **在真库根本不存在**（迁移件从未执行）；即使在，也是 0 行且 Python/Java 均无引用 | 2026-12-01 门禁工具实测：`zo_wms` 里 `s1%` 表只有 `s1_exec_grant_used`，`s1_channel_mapping` / `md_om_sta_whitelist` 均不存在；`harness/plans/M2-outbound-01-channel-mapping-rulesheet.md` 是外发清单，未回收 | 业务方（规则集）+ DBA（执行迁移）+ 本仓（门禁） | 所有单据渠道 = `UNKNOWN`；初版导入门禁（一致率 ≥95%、`UNMAPPED` ≤10%）已可执行但**当前结论是 `BLOCKED`**（见 §7） | 迁移执行 + 规则集回收并装载；§3 的 4 条覆盖率 SQL 全部达标 | **未闭环（阻塞 M3 硬预留）** |
| **R7（F-081 新增）** | **M2 账本表未落地**：`s1_stock_lot_balance` 在 `zo_wms` 里不存在 | 2026-12-02 实测 `information_schema.TABLES` → `table_exists = 0`；直接 `SELECT ... FROM s1_stock_lot_balance` 报 `(1146, "Table 'zo_wms.s1_stock_lot_balance' doesn't exist")`。同类：`s1_stock_reservation_ledger`、`migrate_s1_m3_exec_safety.sql` 里建的幂等/执行表也只在测试临时 schema 里存在 | DBA / 部署方（本仓只交迁移脚本，无自动执行入口） | **对账作业与账本写点在真实 `zo_wms` 上无法运行**；`GET /stock/s1/reconcile/status` 会以 500 暴露该错误（这是有意的 fail-loud，不是隐藏） | 5 个 `migrate_s1_*.sql` 在 `zo_wms` 全部执行成功，且 `./init.sh --s1-gates` 的冻结状态查询返回行而非 1146 | **未闭环（阻塞影子窗口与 M3 前置的可运行验证）** |
| **R8（F-083 新增）** | **PG 服务库不存在**：agent 服务连的 `wms_agent` 数据库在本机根本不存在 | 2026-12-02 实测 `psycopg.connect(.../wms_agent)` 报 `database "wms_agent" does not exist`；只有 pytest 自建的 `wms_agent_scan_test` 存在（16~24 张 `agent_s1_*` 表，取决于跑过哪些迁移） | DBA / 部署方（本仓只交 `app/scan/migrations/V001~V022`，无执行入口） | 服务以 `WMS_AGENT_STORE_BACKEND=postgres` 启动后写快照/卡片/执行时会抛 `UndefinedTable`，与代码缺陷难区分 | `python harness/tools/s1_pg_schema_preflight.py` 对服务 DSN 返回 `READY`（当前：测试库 24/24 就绪，服务库连不上） | **未闭环** |

## 2. R6 的闭环记录（本仓唯一可复核项）

- 迁移件：`documents/02、项目需求/数据库/migrate_s1_md_om_sta_whitelist.sql`
  - `warehouse_code + om_sta` 为主键；`effect ∈ {DEDUCT_ALLOW, DEDUCT_DENY}`；
  - `INSERT IGNORE` 幂等，重复执行不产生重复种子；
  - 种子 7 行 = 1 条 ALLOW（`复核完成`，证据 `LoadCheckServiceImpl:56` / `LoadCheckMapper.xml:13`）
    + 6 条 DENY（`已删除`/`作废`/`已作废`/`取消`/`已取消`/`已驳回`，与改造前常量桶逐字一致）。
- 判定器：`S1OmStaWhitelistResolver`
  - 硬拒绝集合是**代码常量、不可配置**：作废类即使在表里被错配成 `DEDUCT_ALLOW` 也不扣减（D3 0 容忍）；
  - 优先级：仓库专属行 > 全局行；同层级 DENY > ALLOW；
  - `DEDUCT_ALLOW` 行必须填 `require_qty_src`，留空则整行不生效；
  - 表空 / 表不可读（R6 未落地、误删、库异常）→ 回退常量桶 + WARN，**不回退成全放行也不全拒绝**。
- 钩子：`S1DeductLedgerHook.afterReviewed` 改走 `whitelistAllows(...)`，两参构造保留给单测（等价改造前行为）。
- 验证：`S1OmStaWhitelistResolverTest` 19 例（脱库）+ `S1OmStaWhitelistMySqlIT` 9 例（真 MySQL 8.0.20，
  临时 schema `s1_om_sta_it` 用完即 DROP，并断言 `zo_wms` 里没有多出该表）。

### R6 仍需业务回答（不回答则永远只能维持 7 行种子）

来自 `harness/plans/M2-om-sta-whitelist-draft.md` §5，一字未变：

1. `复核完成` 是否等同于「实物已离库」（方案 A 是待会签的临时认定）；
2. `om_sta` 的完整枚举在哪维护（本仓代码里只出现过 `计划中`/`复核完成`/`已删除` 三个字面量）；
3. `已发运` / `已回单` / `已装车` / `已完成` 是否真实存在于 `om_sta`，对应哪个字段；
4. 作废是否有权威撤销原因字段（决定「先扣后冲正」是否永远禁止）。

## 3. 渠道映射装载的验收 SQL（可直接执行，不依赖应用代码）

前提：`s1_channel_mapping` 已装载规则集。先把 `:wh` 换成目标仓库（全局规则用 `''`）。
四条查询的语义一致：**分母 = 业务真实出现的维度值；分子 = 命中该维度映射规则的个数；未命中即 `UNMAPPED`**。

```sql
-- 0) 先核对上游到底有哪些列（R4 未落地时用于确认 channel_code 是否已补）
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME = 'wm_om_notice_h'
ORDER BY ORDINAL_POSITION;

-- 1) P2 客户维度覆盖率（分母用近 30 天真单）
SELECT COUNT(*)                                              AS total,
       SUM(CASE WHEN m.channel_code IS NULL THEN 1 ELSE 0 END) AS unmapped,
       ROUND(SUM(CASE WHEN m.channel_code IS NULL THEN 1 ELSE 0 END) * 100 / COUNT(*), 2) AS unmapped_pct
FROM (SELECT DISTINCT cus_code
      FROM wm_om_notice_h
      WHERE cus_code IS NOT NULL AND TRIM(cus_code) <> ''
        AND create_date >= DATE_SUB(NOW(), INTERVAL 30 DAY)) t
LEFT JOIN s1_channel_mapping m
       ON m.priority = 'P2'
      AND m.match_key = TRIM(t.cus_code)
      AND m.warehouse_code IN ('', :wh)
      AND (m.effective_to IS NULL OR m.effective_to > NOW(3));

-- 2) P4 仓库维度覆盖率（分母 = 当前配置的仓库集合）
SELECT COUNT(*)                                              AS total,
       SUM(CASE WHEN m.channel_code IS NULL THEN 1 ELSE 0 END) AS unmapped
FROM (SELECT DISTINCT TRIM(warehouse_code) AS wh_code FROM s1_stock_lot_balance) t
LEFT JOIN s1_channel_mapping m
       ON m.priority = 'P4'
      AND m.match_key = t.wh_code
      AND m.warehouse_code IN ('', :wh)
      AND (m.effective_to IS NULL OR m.effective_to > NOW(3));

-- 3) 规则集自检：有没有同一 (priority, warehouse, match_key) 映射到两个渠道
--    （唯一键 uk_channel_mapping 已挡，但 effective_to 换版时会并存两行，必须人工确认哪行该失效）
SELECT priority, warehouse_code, match_key, COUNT(*) AS versions
FROM s1_channel_mapping
WHERE effective_to IS NULL OR effective_to > NOW(3)
GROUP BY priority, warehouse_code, match_key
HAVING COUNT(*) > 1;

-- 4) 高门槛清单是否为空（为空则「高门槛预留不得来自 UNKNOWN」这条不变量无人可验）
SELECT COUNT(*) AS high_gate_rules FROM s1_channel_mapping
WHERE is_high_gate = 1 AND (effective_to IS NULL OR effective_to > NOW(3));
```

判据（会签 Q5 两档，**勿混用**）：

- 初版导入准入：人工核对一致率 **≥95%**（100 单抽样）、`UNMAPPED` **≤10%**；
- TBD-3 切硬预留：200 单总准确率 **≥98%**、高门槛识别率 **≥99%**（80 单时允许错判 0）。

## 4. 本仓为什么不自己补这几列

`wm_om_notice_h` / `md_goods` 是**上游与主数据的共享表**，不是 S1 私有表。
在 S1 的迁移件里 `ALTER` 它们会造成三种后果：上游下次建表/同步把列冲掉、
主数据初始化脚本与本仓迁移互相覆盖、以及「列存在但语义没人确认」——
最后这种最危险：代码会因为列存在而认为口径已就绪，实际填的是别人的默认值。
所以本仓的选择是：**缺列就明确退化**（`UNKNOWN` / 空值），并在本台账里记成未闭环，
而不是在迁移里悄悄加列。

## 5. 与其他整改项的关系

| 整改项 | 与本台账的关系 |
|---|---|
| Q5 / TBD-3 抽检协议 | 依赖 §3 的 `UNMAPPED` 率；映射未装载则抽检协议无法启动 |
| TBD-1 概率评估器 | 依赖 `UNKNOWN` 比例（I-5）；映射未装载时评估器只能看到 100% `UNKNOWN` |
| 货值冻结判定 | 明确**不使用** `unit_cost_ref`（0/空值），冻结只按数量口径 —— 见 F-046 未验证边界 |
| M3 硬预留放行 | `s1_channel_mapping` 与 R4 未闭环前，硬预留的「高门槛」判定不可信，不得切 `live` |

## 6. 复跑与核对

```bash
# 渠道映射门禁（只读；exit 0=PASS / 1=FAIL / 2=BLOCKED）
cd zero-one-10wms && python harness/tools/channel_mapping_gate.py
cd zero-one-10wms && python harness/tools/channel_mapping_gate.py --warehouse W01 --json
cd zero-one-10wms && python harness/tools/channel_mapping_gate.py --require-high-gate   # 切硬预留前的严格模式

# 门禁工具自身的单测（不连库）
cd zero-one-10wms && python -m pytest harness/tools/tests/test_channel_mapping_gate.py -q

# 白名单（R6）——脱库单测
cd zero-one-10wms/wms-java && mvn -o -pl wms-j7-outgoodsmanage -am test -Dtest=S1OmStaWhitelistResolverTest
# 白名单（R6）——真 MySQL（临时 schema 用完即 DROP）
mvn -o -pl wms-j7-outgoodsmanage -am test -Dtest=S1OmStaWhitelistMySqlIT
# 全仓巡检前置门禁
cd zero-one-10wms && ./init.sh --java-test
```

## 7. 门禁实测（2026-12-01，`zo_wms` @ 192.168.89.128）

`python harness/tools/channel_mapping_gate.py` 的真实输出：

```
渠道映射初版导入门禁（zo_wms，仓库 <全局>）

[BLOCKED] table.s1_channel_mapping zo_wms.s1_channel_mapping 不存在，先执行 documents/02、项目需求/数据库/migrate_s1_channel_mapping.sql

结论: BLOCKED（exit=2）
```

同一次复核用 information_schema 直接确认：

| 断言 | 实测 |
|---|---|
| `zo_wms` 里 `s1%` 表 | 只有 `s1_exec_grant_used`（0 行） |
| `s1_channel_mapping` | **不存在**（迁移件从未执行） |
| `md_om_sta_whitelist` | **不存在**（同上，F-047 只交脚本） |
| `wm_om_notice_h.channel_code` | 0 列命中（R4 未闭环） |
| `md_goods.unit_cost_ref` | 0 列命中（货值口径未闭环） |

这条 `BLOCKED` 不是工具缺陷，而是**事实**：渠道映射在 dev 连表都没有。`BLOCKED` 与 `FAIL` 必须分开，前者等外部（DBA 执行迁移 + 业务回收规则集），后者才是本仓要改数据。
