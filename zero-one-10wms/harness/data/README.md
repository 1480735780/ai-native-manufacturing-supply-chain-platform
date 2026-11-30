# harness/data —— 退出证据回放批次

本目录存放 TBD-1 / TBD-3 的**脱敏真实业务数据批次**。批次是「证据输入」，不是「断言」：闸门不通过的批次一律不得用来改功能状态。

## 目录结构

```
harness/data/<batch-id>/
├── manifest.json        # 必填，provenance 与哈希
├── raw.csv              # 脱敏后的行数据（UTF-8，表头固定）
└── raw.csv.sha256       # raw.csv 的 sha256，便于人工复核
```

## manifest.json 必填字段

| 字段 | 含义 |
|---|---|
| `batchId` | 批次号，与目录名一致 |
| `sourceDb` | 源库（库名@主机:端口），建议附环境标签 |
| `windowStart` / `windowEnd` | 抽取窗口（`windowEnd` 不含） |
| `extractedAt` / `extractedBy` | 抽取时间与执行者 |
| `approvalRef` | 授权依据（工单/审批单/用户指令编号） |
| `sqlSha256` | 抽取 SQL 的 sha256 |
| `columns` | 列清单，必须覆盖 `replay_backtest.py` 的 `REQUIRED_COLUMNS` |
| `rowCount` | 行数，必须与 `raw.csv` 实际行数一致 |
| `csvSha256` | `raw.csv` 的 sha256，不一致即整批拒绝 |
| `desensitizeScriptSha256` | 脱敏/导出脚本的 sha256 |
| `redactions` | 已做的脱敏动作说明 |

## 硬规则

1. **只接受真实业务数据**：`entity_id` / `entity_key` / `biz_key_raw` / `note` 出现 `PROBE`、`TEST-`、`F030-SEED`、`F002-FIX`、`DEV_` 前缀 → 整批拒绝（`[REJECTED]`，exit 2）。
2. **不得补造预测值**：`predicted_duration_sec` 必须由离线模型回算后随批次提供；缺列或缺值只会进缺口报告，不会被写入 `agent_s1_backtest_samples`。
3. **哈希即证据**：改了 `raw.csv` 就必须重算 manifest，否则闸门报「批次被改动」。
4. **写入需显式开关**：`replay_backtest.py --write --dsn ...` 且三道硬门槛（跨度 ≥14 天、峰值日 ≥2、显式扫描 ≥70%、三桶各 ≥100 且 MAPE ≤0.20）全部达标才写库。

## 现有批次

| 批次 | 来源 | 结果 |
|---|---|---|
| `F036-testenv-ops-20261128` | 测试环境 `zo_wms.wm_ops_state_event`，2026-11-28 单日 10 行 | **拒绝**：含 `TEST-*` / `PROBE-*` 探针行；即使忽略污染，跨度 1/14 天、峰值日 0/2、显式扫描 0.50/0.70、三桶样本 0/100 |

## 生产只读采样（待授权）

授权到位后用 `harness/tools/prod_sampling.py`，配置见 `harness/data/prod-ro.example.json`：

```bash
# 口令只走环境变量，配置文件里只写变量名
export WMS_PROD_RO_DB_PASSWORD=...        # PowerShell: $env:WMS_PROD_RO_DB_PASSWORD='...'

# 1) 预检：验证账号确实只读 + 计算候选窗口的峰值日/显式扫描占比
python harness/tools/prod_sampling.py preflight --config harness/data/prod-ro.json --candidates 4

# 2) 预检 GO 后导出（entity_id 自动哈希；出现探针行直接拒绝）
python harness/tools/prod_sampling.py extract --config harness/data/prod-ro.json --batch-id TBD1-prod-20261115
```

预检判定：

- **账号闸门**：用 `SHOW GRANTS` 检查当前账号的完整授权；只接受直接授予的 `USAGE` / `SELECT`。出现库级/表级/列级写权限、角色授权、`GRANT OPTION` 或其它特殊权限即 `[REFUSED]`（exit 2），不以「工具本身只发 SELECT」代替账号权限校验；
- **窗口闸门**：`GO` 需同时满足 `spanDays>=14`、`peakDays>=2`、`explicitRatio>=0.70`，否则 `NO-GO`（exit 3）。`extract` 会再次检查配置窗口，未通过预检直接拒绝，且批次目录已存在时拒绝覆盖；
- **仓库边界**：预检与导出都按配置的 `warehouse` 过滤 `wm_ops_state_event.warehouse_code`，不会把其它仓库数据标成本仓库；
- **分桶 ≥100 与 MAPE** 需要导出后由 `replay_backtest.py` 判定。

已用 dev 库实测两条路径：`root` 账号因完整授权含非只读权限被 `[REFUSED]`（exit 2）；临时 `SELECT`-only 账号通过闸门并给出 `NO-GO`（`rows=10 spanDays=1 peakDays=0 explicitRatio=0.5`，exit 3）。

## 重新生成

```bash
python zero-one-10wms/harness/tools/extract_ops_batch.py \
    --batch-id F036-testenv-ops-20261128 \
    --window-start 2026-11-28 --window-end 2026-11-29
python zero-one-10wms/harness/tools/replay_backtest.py \
    --batch zero-one-10wms/harness/data/F036-testenv-ops-20261128
```

生产只读采样批次沿用同一结构，`approvalRef` 填审批单号，`extractedBy` 填执行账号（脱敏）。
