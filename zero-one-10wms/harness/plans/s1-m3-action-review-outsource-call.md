# 逐动作评审卡：`OUTSOURCE_CALL`（S1 M3 首个真实写动作）

> 用途：M3 逐动作安全评审的**输入材料**。评审人只需读这一页 + 卡片引用的证据文件，
> 就能回答三个问题：这个动作会改什么、改错了怎么退、现在凭什么说它是安全的。
> 本卡不构成放行结论——`s1.m3.write-enabled` 与 `s1.m3.enabled-actions` 两个键仍由评审会后改。

- 建档：2026-12-02（F-098）
- 动作码：`OUTSOURCE_CALL`
- 端点：`POST /outbound/s1/outsource-dispatch`（正向）、`POST /outbound/s1/outsource-dispatch/compensate`（补偿）
- 归属模块：`wms-j7-outgoodsmanage`
- 当前状态：**dry_run**（`s1.m3.write-enabled=false`，`s1.m3.enabled-actions=[]`）

## 1. 这个动作改什么

| 项 | 内容 |
|---|---|
| 写入的表 | `s1_outsource_dispatch`（S1 侧**新表**，2026-11 随 M3 前置迁移件建立） |
| 影响行数 | 正向：每次执行插 1 行（`status='DISPATCHED'`）；补偿：条件更新 1 行为 `CANCELLED` |
| 触达的既有业务表 | **无**。不动 `wm_om_notice_h`、`wm_to_down_goods`、库存、账本、C++ 计费 |
| 不可逆性 | 可逆：补偿端点做 `WHERE status='DISPATCHED'` 的条件更新；已 `CANCELLED` 视为幂等成功，其它状态终态失败，绝不硬改 |
| 失败后果 | 最坏是「一张派工单没派成 / 多派了一张又撤掉」；不会造成库存或账务错账 |

## 2. 为什么选它当第一个写动作

文档 §6.5 把它明确划给 `wms-j7-outgoodsmanage` 且「不动 C++ 计费」，落点是本侧新表。
写它不需要猜任何 legacy 表的状态取值语义（`GRAY_HOLD` 要猜 `wm_om_notice_h` / `wm_to_down_goods`
的挂起状态取值），失败后的清理路径是一条可逆更新。换句话说：**失败后果有界**，适合当第一个被
协议测试打穿的靶子。

## 3. 已就位的门（评审时逐条勾）

| # | 门 | 实现 | 证据 |
|---|---|---|---|
| 1 | 声明式资源权限 | `@ResourcePermission(roles = {"ckjl","gly"})` | F-052 |
| 2 | 角色硬校验 + 服务令牌白名单 | `@S1HardAuthorize(roles = {"ckjl","gly"}, allowServiceToken = true)` | F-052 |
| 3 | 一次性 ExecGrant（验签 + 范围哈希 + 事务内消费 jti 防重放） | `S1HardAuthorizeAspect` + `S1ExecGrantReplayGuard` | F-064、F-058 |
| 4 | 幂等门闩（撞键回放缓存响应 / 在途 409 / 终态 409） | `idempotencyServiceName = "j7"`，键 `outbound:{exec}:{wave}`，补偿键 `comp:{exec}:{seq}` | F-064、F-053 |
| 5 | 总闸 `s1.m3.write-enabled` | 默认 `false` ⇒ 全链路照走、不落库 | F-052、F-097 |
| 6 | 逐动作白名单 `s1.m3.enabled-actions` | 默认空 ⇒ 即便总闸打开也仍是 dry_run | **F-097** |
| 7 | 数据库异常语义 | `DataAccessException` → 503 + 固定文案（不回传 SQL 片段） | F-090 |
| 8 | 上界硬约束 | `max-headcount=200`、`max-duration-hours=12.00`、`max-unit-price=500.00` | F-052 |

## 4. 开 live 之前必须由评审会回答的问题

1. **费用口径**：`estimated_cost = headcount × duration_hours × unit_price` 会进计费对账。
   上界三值（200 人 / 12 小时 / 500 元）是代码默认值，业务是否认可？超上界当前是
   `S1TerminalFailureException`（不可重试），是否需要改成「转人工审核」？
2. **谁可以触发**：`allowServiceToken = true` 意味着巡检 Agent 的服务令牌能直接调它。
   评审是否接受「Agent 在 dry_run 通过后自行切 live」，还是必须人工点击？
3. **补偿窗口**：`DISPATCHED → CANCELLED` 目前没有业务时间窗（派工后一年也能撤）。
   是否需要「超过 N 小时不允许补偿，只能人工走外包单」？
4. **重复派工**：同一 `execution_id` 第二次正向派工被 `DuplicateKeyException` 拒绝
   （唯一的 `execution_id` 约束）。若业务允许一次执行多次派工，需要改成
   `(execution_id, wave_id, seq)` 复合唯一键——这属于表结构调整，必须在 live 前定。
5. **审计留存**：`created_by` 写操作人，但 dry_run 阶段没有行可查。是否需要在
   `s1_idempotency_record` 之外单独留一份「dry_run 演练记录」供审计回溯？

## 5. 现在凭什么说它在线下是安全的

- **dry_run 分支已被反复打穿**：`S1OutsourceCallServiceTest` 23 例（含 dry_run 仍计算费用与派工单号、
  claims 缺失即拒、范围二次校验、上界拒绝）、`S1OutsourceCallMySqlIT` 真库用例。
- **幂等与并发**：`F-064` 的 HTTP 侧协议测试覆盖「票据 → 幂等 → 业务写 → 回放」与并发撞键 409。
- **放行闸本身有测试**：`S1M3PropertiesTest` 10 例钉住「只开总闸 / 只登记动作 / 两个都开」三种组合。
- **数据库异常不泄露**：`S1ExceptionAdviceTest` 断言 503 响应体不含 `SELECT`。

## 6. 放行动作（不是代码动作）

```yaml
s1:
  m3:
    write-enabled: true            # 总闸
    enabled-actions: [OUTSOURCE_CALL]   # 逐动作白名单
```

两步必须一起做、且同步 `nacos-config/system.yaml`（`s1_config_parity.py` 会拦缺失）。
只改一个键的效果：只开总闸 ⇒ 仍是 dry_run；只登记动作 ⇒ 仍是 dry_run。

回滚同样两步：`enabled-actions: []`（立刻停写，不必动总闸），必要时再把 `write-enabled` 关回 `false`。

## 7. 未验证边界（评审时请当作缺口读）

1. 未在真实 Nacos 上加载过 `enabled-actions`（Spring relaxed binding 对空列表的行为未实测）。
2. 未跑真实 HTTP 端到端（网关 → 鉴权 → 票据 → 幂等 → 写）的 live 分支——live 分支只在单测里
   用 Mock 打过，真库 IT 走的是 dry_run 与补偿的条件更新。
3. 未做压测：并发 100 个同 `execution_id` 的派工只由唯一键兜底，没有排队与背压。
4. 计费对账侧（C++）完全没有联调，`estimated_cost` 目前只是一列数字。
