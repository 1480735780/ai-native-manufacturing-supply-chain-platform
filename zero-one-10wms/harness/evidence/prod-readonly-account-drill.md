# 生产只读账号授权演练（2026-11-30）

> 目的：在拿到生产只读账号之前，先用**同一套授权语句**在 dev 库跑通完整链路，
> 确认「DBA 建号 → 采集闸门放行 → 窗口闸门判定 → 闸门不过则拒绝导出 → 数据库层面拒写 → 删号」
> 每一步都成立，避免生产窗口到期才发现授权形态不对。
> 演练脚本：`.runtime_tmp/m2_ro_drill.py`（一次性脚本，不入库）；授权语句入库于
> `harness/tools/prod_readonly_grants.sql`。

## 演练环境

| 项 | 值 |
|---|---|
| 库 | `192.168.89.128:3306/zo_wms`（dev，与生产同构但非生产数据） |
| 演练账号 | `wms_s1_ro`@`%`，口令为随机十六进制，用完即删 |
| 授权形态 | 与 `prod_readonly_grants.sql` 的 Tier A 完全一致 |
| 采集工具 | `harness/tools/prod_sampling.py`（口令经环境变量 `WMS_DRILL_RO_PASSWORD` 注入） |

## 六步实测结果

| # | 步骤 | 结果 | 证据 |
|---|---|---|---|
| 1 | 按参考 SQL 建号并授权 | **OK** | `SHOW GRANTS FOR 'wms_s1_ro'@'%'` = `GRANT USAGE ON *.*` + `GRANT SELECT ON zo_wms.wm_ops_state_event`（恰好两行，与闸门预期一致） |
| 2 | `preflight` 只读闸门 | **OK** | `[READONLY] 直接授权=['SELECT','USAGE']`，未被拒绝 |
| 3 | `preflight` 窗口判定 | **OK**（判定 NO-GO 属正确） | 配置窗口 2026-11-15~11-29：`rows=10 spanDays=1 peakDays=0 explicitRatio=0.5`；4 个候选窗口全部 `go=False` → `[VERDICT] NO-GO`，exit 3 |
| 4 | `extract` 拒绝导出 | **OK** | `[REFUSED] 配置窗口未通过预检，拒绝导出：{…}`，exit 2，**批次目录未生成**（不会留下半份批次） |
| 5 | 只读账号可读 | **OK** | `SELECT COUNT(0) FROM wm_ops_state_event` = 10 行 |
| 6 | 数据库层面拒写 | **OK** | 尝试 INSERT → `OperationalError (1142): INSERT command denied to user 'wms_s1_ro'@'192.168.89.1' for table 'wm_ops_state_event'` |
| 7 | 收尾 | **OK** | `DROP USER 'wms_s1_ro'@'%'`；临时配置与批次目录已删除 |

## 结论

1. **不需要额外开发**：DBA 按 `prod_readonly_grants.sql` 建号并注入口令环境变量后，
   `preflight` → `extract` → `replay_backtest.py` 全链路可直接使用。
2. **只读是被双重保证的**：工具侧 `SHOW GRANTS` 校验（形态不对就拒）+ 数据库侧真实权限
   （写操作返回 1142），不是「靠工具自觉只发 SELECT」。
3. **dev 仍是 NO-GO**，与预期一致：dev 的 `wm_ops_state_event` 只有 10 行、1 天、无峰值日、显式 0.5，
   且含 `TEST-*`/`PROBE-*` 行 —— 换生产账号后必须重新预检，不能沿用 dev 结论。
4. 授权形态必须满足：只允许 `USAGE` + **直接授予**的 `SELECT`；库级 `zo_wms.*`、角色、
   `GRANT OPTION`、任何写权限都会被闸门拒绝。

## 未覆盖

- 未在真实生产库执行（需生产账号 + 审批单号）。
- 采集成功路径（导出 CSV + manifest + sha256）由单元测试
  `harness/tools/tests/test_prod_sampling.py::ExtractTest` 覆盖（打桩窗口报告），
  真实数据导出待生产窗口到位后执行。
- `extract` 对生产库探针行的拦截（`PROBE`/`TEST-` 前缀整批拒绝）在 dev 用真实批次
  `F036-testenv-ops-20261128` 验证过（拒绝 + 缺口报告）。
