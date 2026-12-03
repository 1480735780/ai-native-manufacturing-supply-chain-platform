# wms-agent 局部规则

> 只在本目录内工作时读本文件。跨栈契约、状态机与流程见 `../AGENTS.md`、`../architecture.md`、`../process.md`。
> 本栈是 WMS 问数 / 巡检 Agent 服务（ADR-001/013/015），Python 3.14 + FastAPI。

## 目录地图

| 路径 | 职责 |
|---|---|
| `app/main.py` `app/config.py` `app/contracts.py` `app/security.py` `app/service_token.py` | 入口、配置、契约、鉴权与服务令牌 |
| `app/agent/` | `react.py`（推理环）`service.py` `trace.py` |
| `app/llm/` | `provider.py` `openai_compatible.py` `mock.py`（离线可复现） |
| `app/routers/` | `health.py` `query.py` `tools.py` |
| `app/s1/` | S1 状态机：`axes.py` `state_machine.py` `exec_grant.py` `card_service.py` `lifecycle.py` `tick.py` `tick_runner.py` `repository.py` `ops_source.py` `router.py` |
| `app/s2/` | S2 证据 Manifest：`manifests.py`（纯函数）`manifest_store.py`（PG）`manifest_tool.py`（`python -m app.s2.manifest_tool` capture/verify） |
| `app/scan/` | 巡检：`config.py` `worker.py` `scheduler.py` `service.py` `repository.py` `metrics.py` `metrics_rollup.py` `retention.py` `maintenance.py` |
| `app/storage/` | `store.py`（抽象）`postgres.py` `memory.py` |
| `app/tools/` | `registry.py` `adapter.py` `gateway_client.py` `sanitizer.py` |
| `config/scan.yaml` | 巡检阈值、词表、分档策略 |
| `tests/` | pytest 用例（69 个 `test_*.py`） |

## 标准命令

```bash
cd wms-agent
uv run pytest                          # 全量（当前基线 757 passed / 12 skipped）
uv run pytest tests/test_s1_tick.py    # 单文件
uv run uvicorn app.main:app --port 11200
```

```bash
cd zero-one-10wms
./init.sh --agent     # 依赖与关键文件自检
```

- **Python 3.14**：`D:\DownloadPackage\environment\python.exe`（`requires-python = ">=3.14,<3.15"`）。
- **uv**：`C:\Users\a\.local\bin\uv.exe`（**不在 PATH**，需写绝对路径）。uv 缓存被 `init.sh` 固定在 `.uv/cache`（见 `../init.sh:606`），`.venv` 与 `.uv` 都在仓库内 —— `pyproject.toml` 的 `norecursedirs` 已排除，**不要**把 `.venv` / `.uv` 提交或读入上下文。
- PowerShell 控制台是 **GBK**：Python 脚本输出中文需 `sys.stdout.reconfigure(encoding="utf-8")` 或设 `PYTHONIOENCODING=utf-8`，否则 `UnicodeEncodeError`。

## 本栈硬约束

1. **LLM 默认 mock**：`WMS_AGENT_LLM_PROVIDER=mock`，离线可复现；换真实 provider 必须显式配 `WMS_AGENT_LLM_API_KEY`，**禁止**把密钥写进代码或 `.env` 提交。
2. **存储后端**：`WMS_AGENT_STORE_BACKEND=postgres`，schema 固定 `wms_agent`；`psycopg` 未安装时 trace 自动降级为内存存储（降级必须显式记录，不得当作 PG 已验证）。
3. **服务令牌**：`WMS_AGENT_SERVICE_TOKEN_URL` / `SERVICE_API_KEY` / `SERVICE_KEY_ID`；令牌有 TTL 与刷新偏移，调用方需处理失效重取，**不得**缓存过期令牌。
4. **S1 ExecGrant**：与 Java 侧**同算法跨语言验签** —— HMAC + `kid` 轮换（`WMS_AGENT_S1_EXEC_GRANT_CURRENT_KID` / `PREVIOUS_KID`）+ 一次性 `jti` 防重放。改签名字节必须**同步**改 Java `wms-common/.../s1/authorize/` 并跑两侧测试。
5. **S1 状态机 23 条边**：改边必须同步 `app/s1/state_machine.py` 与对应测试，并核对 Java 侧 Day0 流水的四条出路。
6. **tick 调度**：`WMS_AGENT_S1_TICK_ENABLED` 默认 **false**；启用前必须确认预算（`TICK_BUDGET_SECONDS`）、心跳与租约参数，**M3 live 未放行**，不得对生产库开 tick。
7. **巡检配置**：`config/scan.yaml` 是阈值与词表的事实源；温度/预警判定依赖它，改阈值要同步 `tests/test_scan_*.py`。
8. **SQL**：一律参数化（psycopg 占位符），禁止字符串拼接。

## 验证与证据

| 层 | 手段 | 允许标签 |
|---|---|---|
| 静态 | `uv run pytest` 全量 | `static_pass` |
| 行为 | 单元/集成用例（757 passed / 12 skipped） | `unit_pass` |
| 系统 | 服务启动 + 网关 `agent-route` + 真实 PG + 真实 LLM | `e2e_pass` |

- **跨栈集成点**：`init.sh --agent` 会检查网关 `application.yaml` 含 `agent-route`、`nacos-config/system.yaml` 含 `agent:`、`.env.example` 含 `WMS_AGENT_STORE_BACKEND=postgres`。改动这些文件后必须重跑 `--agent`。
- 证据写入 `../feature_list.json` 的 `evidence`（正文已外置到 `../harness/evidence/<ID>.md`），摘要写 `../PROGRESS.md`。
