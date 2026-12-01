# 前端 M3 执行台设计（审核台 / 执行台 / 恢复台）

> 状态：**设计稿，未实现**。前端栈规则要求资金/库存/权限改动必须有浏览器 e2e 证据，
> 本机当前没有可用的后端链路，因此本文件不产出任何“已验证”结论，只固定界面契约，
> 让后续实现不必再猜字段。
>
> 后端接口层已就位：`wms-frontend/src/apis/s1/index.js`（F-075，`static_pass`）。

## 1. 三个台的职责（不允许合并成一个列表）

| 台 | 回答的问题 | 数据来源 | 关键约束 |
|---|---|---|---|
| 审核台 | 这张卡片该不该执行？ | `ops-snapshot` 的 `cards` | 只读；不提供任何“直接执行”按钮 |
| 执行台 | 执行了什么、是演练还是真写？ | 动作端点回执 + `idempotency` 查询 | 回执必须经 `describeExecution()`，**禁止**用 HTTP 200 判定成功 |
| 恢复台 | 出事了怎么收？ | `MANUAL_CHECK` 的 Outbox 行、`PARTIAL_FAILED` 执行 | 只有人工动作，没有自动重试 |

## 2. 审核台字段

| 字段 | 来源 | 说明 |
|---|---|---|
| 卡片号 / 类型 | `card_id` / `card_type` | 9 类卡片决定展示哪套指标 |
| 轴 / 仓库 | `axis` / `warehouse` | 轴四影子期间必须显示“影子”标签 |
| 状态 | `state` | 23 条迁移的当前态；终态只允许规则 23 撤销 |
| 升级等级 | `escalation_level` | 1/2 的区别是“上级接管”还是“已回退自动执行”，显示文案不能混 |
| 证据完整性 | `evidence_complete` | false 时禁止展示“可执行” |
| SLA | `sla_minutes` | 超时要标红；`TTL_NOTICE` 无分钟 SLA |
| 快照摘要 | `snapshot_summary` | 只显示事实，不显示模型解释 |

## 3. 执行台字段

每个动作一张卡，必须同时显示：

1. 动作码（`actionCode`）与票据信息（`executionId` / `jti` / `idempotencyKey`）；
2. **执行档位**：`describeExecution(vo)` 的文本与颜色（演练=warning，已执行=success）；
3. 幂等键，可点击跳到 `fetchIdempotency(service, key)` 查该键的落地状态；
4. 账本变化（若是 TTL/转移类）：`releasedQty` / `lockedQty` / 两笔转移键（`:out` / `:in`）；
5. 失败时的 `errorCode`（`*_EXCEEDS_*` / `NOT_CANCELLABLE` / `ALREADY_COMPENSATED`）。

**禁止**：把 `executed=false` 的演练回执渲染成绿色成功；把 `deduped=true` 的复用回执说成“又执行了一次”。

## 4. 恢复台字段

| 场景 | 数据 | 可做的人工动作 |
|---|---|---|
| Outbox 卡在 `MANUAL_CHECK` | `manual_evidence`（形如 `LEASE_EXPIRED:owner-B:...`）、`fencing_token`、`retry_count` | `RETRY_ONCE`（必须重新填 `manual_evidence`）、`ABANDON` |
| 执行卡 `PARTIAL_FAILED` | `agent_s1_execution_steps` 的成步/败步 | 触发 `/compensate`，或转 `PENDING_ACTION` 由人工处置 |
| 对账冻结 `DRIFT_FROZEN` | `s1_stock_lot_balance.reconcile_status` | 只读；解冻走人工确认后连续两次对账正常 |

`fencing_token` 必须在恢复台可见：它每次抢占都 +1，是判断“这条回执是不是上一任 worker 写的”的唯一依据。

## 5. 放行前置（不满足就别做页面）

1. M3 逐动作 live 未放行，前端只能展示演练回执——**页面文案必须默认按演练写**；
2. A1（灰区/清货桶口径）未定，灰区转移的按钮应禁用并给出原因；
3. `s1.m3.write-enabled` 是全局总闸，页面上要有只读指示，不能让运维误以为前端能开它。

## 6. 验收（等有后端环境后逐条做，缺一条就不能记 `e2e_pass`）

1. 演练态：任意动作返回 `stage=M3_DRY_RUN_NO_WRITE`，页面显示“演练（未写账本）”，账本查询不变；
2. 真写态（测试环境置 `write-enabled=true`）：TTL 释放后 `available_unallocated_qty` 真增加、`reserved_high_qty` 真减少；
3. 幂等：同键二次提交，页面显示“幂等回放”，账本只变一次；
4. 补偿：撤销已派工单后 `status=CANCELLED`，再次撤销显示“已撤销过、本次未执行”；
5. 恢复台：`MANUAL_CHECK` 行执行 `RETRY_ONCE` 后 `fencing_token` +1，`ABANDON` 后不再发送；
6. 权限：以 `s1_ldr` 登录点击 j7 动作必须 403，且页面不得把 403 渲染成“系统异常”。
