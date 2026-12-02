# S1 tick 断流取证（2026-12-02 09:40 起）

> 只读取证记录。所有结论都标注了取证方式；**没有**拿到服务令牌，所以「令牌失效」目前是**最可能的解释**，不是已证结论。

## 1. 事实

| 观察 | 数值 | 来源 |
|---|---|---|
| 快照最后一条 | `2026-12-02 09:40:00`（此后 0 条） | `wms_agent.agent_s1_snapshots` |
| 断流前的节奏 | 每小时 12 条、整 5 分钟槽位（00:00~09:40 连续） | 同上，按小时聚合 |
| tick 租约 | `fencing_token` 从 888（16:15）→ 900（17:15），`updated_at` 每个 5 分钟槽位刷新 | `wms_agent.agent_s1_tick_leases` |
| 常驻进程 | pid 64932，启动于 **2026-11-30 19:15:14**，未重启过 | 进程表 |
| 网关 | `10001` 正常；`GET /outbound/s1/ops-snapshot` 不带令牌返回 **401**（`缺少 Authorization: Bearer 凭证`），不是 503 | 本地 HTTP 探针 |
| j7 outgoodsmanage | `10710` 正常；直连同一路径同样 **401** | 同上 |
| login | `10200` 正常；`POST /login/service-token` 对假 key 返回 `{"code":401,"message":"服务 API Key 无效"}` | 同上 |
| Java 进程 | 全部启动于 11-29/11-30，**09:40 前后没有任何服务重启** | 进程表 |
| `agent_s1_tick_runs` | 0 行（旧代码，F-110 上线前不记账） | PG |

## 2. 推理

1. 租约每个 5 分钟槽位都在推进 ⇒ **tick 循环活着**，不是线程卡死、也不是调度器没开。
2. 循环活着但近 7.5 小时一条快照都没有 ⇒ 每一拍都在 `save_snapshot` **之前**退出。
   旧代码在该区间只有三种出口：`ops_source_unavailable:*`、`error:<类名>`、`budget_exceeded`（以及 `lease_held_by_other_worker`，但那与租约在涨矛盾）。
3. 网关、j7、login 现在都在线且返回结构正确 ⇒ **下游没有挂**（也排除了 09:40 发生服务重启）。
4. 因此问题落在「agent 这一侧取数时缺一个有效凭证」：`OpsSnapshotSource` 需要服务令牌，令牌有 TTL；09:40 那一拍用的是仍有效的缓存令牌，之后刷新失败就会一直失败。

**最可能的根因**：常驻进程缓存的 S1 服务令牌在 09:40 后过期，而刷新被 login 判为无效（key 被轮换/停用），于是每拍都在取数前失败。

这仍待验证——验证只需要一次带 key 的探针：

```powershell
D:\DownloadPackage\environment\python.exe zero-one-10wms\harness\tools\s1_tick_probe.py --warehouse W01
```

退出码含义：`0` 通且快照新鲜 / `1` 换令牌失败（⇒ 根因确认为 key）/ `2` 调 ops 失败（⇒ 网关/j7）/ `3` 字段缺口 / `4` 链路通但旧进程停滞。

## 3. 恢复步骤

1. 在启动 11200 的那个终端里先跑上面的探针，**留下退出码**；
2. 用 `24e78d6` 之后的代码重启 11200（同一终端，`WMS_AGENT_S1_TICK_ENABLED=true` 保持）；
3. 过一分钟查最近五拍，`reason` 会把真实原因写下来：

```sql
SELECT tick_at, status, reason, duration_ms, fetch_ms, eval_ms, persist_ms, snapshot_saved
FROM wms_agent.agent_s1_tick_runs ORDER BY tick_at DESC LIMIT 5;
```

4. 若 `status='ok'` 且 `snapshot_saved=true`，今晚 22:00 的影子采集可继续累计到第 3/7 天；若仍是 `skipped`/`failed`，把 `reason` 贴回来即可对症（不含任何密钥）。

## 4. 对验收窗口的影响

- 影子窗口按「日历天 + 该天可用样本」计，**今天 09:40 之后的缺口不会自动补回**，满窗时间相应顺延。
- 判定归属要说清（2026-12-02 复核纠正）：**当日快照连续性由 `shadow_observe.py` 判**（F-111 起 `usable` 要求最近一拍 ≤30 分钟、缺拍 ≤10%），`shadow_coverage.py` 只读 `index.json` 里的 `usable` 做窗口聚合。修复前它只看「四端点非空 + 未降级」，**今天这种断流日会被记成 `usable=true`**——所以不能拿 12-02 当有效样本凑 7 天。
- A7 的 15s 预算 P50/P95 从重启后的第一拍开始积累；重启之前的历史不可补（旧代码不记账，日志也没落盘）。
