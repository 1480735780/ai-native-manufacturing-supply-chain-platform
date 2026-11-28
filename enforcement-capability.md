# 强制能力探针（enforcement-capability）

> 本文件回答一个问题：**当前仓库有哪些「机器强制」的能力，哪些只是「流程约定」？**
> 事实源是仓库现状，不是历史计划。变更本文件前先实测，复验方法见 `zero-one-10wms/process.md` §12。
> 最后实测：**2026-11-28**，父仓库 `AIWMSproject`，分支 `main`，HEAD `7d19e44`。

## 结论：当前为 **B 档**

| 层 | 机制 | 状态 | 强制强度 |
|---|---|---|---|
| Git 层 | `core.hooksPath` + `pre-commit` / `post-checkout` | **未落地**（`.githooks/` 不存在，`core.hooksPath` 未设置，`.git/hooks/` 下无自定义钩子） | 无强制，靠流程 |
| 会话层 | `SessionStart` / `PreToolUse` 项目级 hook | **未落地**（仓库内无 `.claude/` 等 hook 目录） | 无强制，靠流程 |
| 固定流程层 | `zero-one-10wms/init.sh` + `process.md` 四守卫时机 + 审计链 JSONL | **已落地并每日运行** | 半强制：靠会话纪律 |

**因此：按 B 档执行——不宣称 A 档。** 所有"必须"类约束目前由 `init.sh` 检查与人工复核保障。

## 已落地的强制点（B 档底座）

| 强制点 | 实现 | 拦截什么 |
|---|---|---|
| 关键文件存在性 | `init.sh` `check_key_files()` | 关键文件被删/改名 |
| 状态文件可解析 | `init.sh` `check_json()`（python→py→node 三级兜底） | `feature_list.json` 语法损坏 |
| 单仓结构守卫 | `init.sh` `check_git()` | `zero-one-10wms` 退化为 `160000` gitlink |
| 工具链齐备 | `init.sh` `check_tools()` | 缺 bash/mvn/node 等硬依赖 |
| 权限声明齐备 | `.dsh-scratch/check-resource-permissions.mjs` + `resource-permission-baseline.json` | 新端点漏 `@ResourcePermission`（`newUndeclared`） |
| 前端契约检查 | `.dsh-scratch/check-vue.js` | 页面与接口契约漂移 |
| 审计链 | `init.sh --snapshot` 追加 `.wms-harness-state/history.jsonl` | 静默漂移（可发现，非可阻止） |
| 证据不变量 | `.dsh-scratch/check_feature_list.py` | passing 无 evidence、id 重复、priority 不连续 |

> `.dsh-scratch/check_feature_list.py` 当前**已失败**（断言 `len(in_progress)==1`，而现状是 0 条 in_progress、队列已清空）——属既有状态，非回归。`init.sh` 未调用该脚本。

## 明确不防什么

- **不防 `--no-verify` 与 git plumbing**：hook 挡不住绕过路径，所以四个守卫时机（开工 / 暂存前 / 提交前 / 疑似干扰后）必须人工复核。
- **不防本地有意篡改**：审计链是发现机制，不是安全签名；`prev_hash` 断链只报告并停止，不自动重建。
- **不防外部进程切分支改 HEAD**：靠 reflog 与提交图裁定权威侧，只读摆证据，由用户拍板。
- **不防 Agent 自行降低验证强度**：靠"没有证据不得写 passing"这条人工红线。

## 升级到 A 档的复验方法

见 `zero-one-10wms/process.md` §12：

1. **SessionStart 标记实验**：最小项目级 hook 向 `<STATE_DIR>` 写标记 → 通过则第 1 项成立。
2. **PreToolUse deny 实验**：matcher 用 `*`，脚本读 stdin 的 `tool_input.command`，含 `HARNESS_EXP_DENY_PROBE` 返回 deny；执行探针命令应被阻断 → 通过则第 2 项成立。
3. **双过 → A 档**；只过第一个或都不过 → 保持 B 档。

复验后**必须**同时更新本文件与 `zero-one-10wms/process.md` §12，不凭记忆宣称档位。

## 相关文件

- 流程、Git 守卫、审计链、异常处理：`zero-one-10wms/process.md`
- 状态机与完成定义：`zero-one-10wms/AGENTS.md`、`zero-one-10wms/feature_list.json`
- 证据正文：`zero-one-10wms/harness/evidence/<ID>.md`
