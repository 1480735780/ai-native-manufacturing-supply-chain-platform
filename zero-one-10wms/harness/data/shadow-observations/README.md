# 影子期观测文件（TBD-3 取证）

每天一份 `<YYYY-MM-DD>.json`（**本地时区日期**），由 `harness/tools/shadow_observe.py capture` 生成；
`index.json` 登记每份文件的 sha256 与当天关键结论（`usable` / `degraded` / `shadowStatus` / `continuity`）。

## 每日运行

```bash
# 1) 取管理员令牌并写入网关 Redis 校验键（令牌不入库，放在根 .runtime_tmp/ 下）
python .runtime_tmp/f031_admin_token.py

# 2) 抓当日观测
python harness/tools/shadow_observe.py capture \
  --base-url http://127.0.0.1:10001 \
  --token-file .runtime_tmp/f027-admin-token.txt \
  --warehouse W01 \
  --out-dir harness/data/shadow-observations \
  --dsn postgresql://postgres:123456@127.0.0.1:5432/ragent   # 缺省取 WMS_AGENT_DB_URL

# 3) 校验（文件未改、四份快照齐全）
python harness/tools/shadow_observe.py verify --out-dir harness/data/shadow-observations
```

退出码：`0` 成功；`2` 鉴权或端点不可用；`3` 观测不完整（缺快照 / 当日快照断档）或被篡改。

## 文件契约

| 字段 | 含义 |
|---|---|
| `guard` | `GET /agent/s1/runtime/guard`，含 `degraded` / `recoveredAt` / 阈值 / 近 15 分钟样本 |
| `feed` | `GET /agent/s1/drawer/feed` 的摘要：`cards` 总数 + `cardsByState` 聚合 + `serverNow` |
| `metrics` | `GET /agent/s1/metrics/daily?days=2` 的摘要：行数、最新日期、`channelMapping` |
| `shadow` | `GET /agent/s1/audit/shadow-window?days=7`，TBD-3 连续 7 天影子的当前判定 |
| `exitEvidence` | `GET /agent/s1/backtest/exit-evidence`，TBD-1 退出证据；403/404 时记 `null` |
| `continuity` | 当日快照连续性：`checked` / `count` / `expected` / `missingRatio` / `lastSnapshotAt` / `gapMinutes` / `reason` |
| `usable` | 四份快照齐全、当日未降级、**且当日快照连续**（最近一拍 ≤30 分钟、缺拍 ≤10%）才算 `true` |
| `reasons` | 不可用或需重跑的具体原因 |

## 注意

- 观测**只作事实留痕**，不做判定：TBD-3 是否通过看 `shadow.status`，TBD-1 看 `exitEvidence.status`。
- 降级日（`usable=false`）不能算进「连续 7 天影子」，需在降级解除后重跑该日窗口。
- 断流日（`continuity.checked=false` 或 `gapMinutes` 超限）同样不能算：`usable` 现在会在
  「四端点都通、但 tick 已经停了几小时」时判 false，不再出现「链路通即算可用」的假绿。
- 卡片明细不在本文件，查 `wms_agent.agent_s1_cards`；抽检明细查 `agent_s1_audit_samples`。
