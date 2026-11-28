# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-11-28
- 登记队列：**26 条全部结项** —— 24 条 `passing`、2 条 `blocked`（F-002 运行时不可用、F-004 环境缺失），**当前无 in_progress**。
- 门禁基线（全绿）：Java `./init.sh --java-test` 32 类 249 tests；Python 带真实 PG 757 passed / 12 skipped；前端全量 vitest 105 passed / 10 failed（10 个失败与开工前基线逐条相同，均为依赖真实 HTTP 的既有用例）；`./init.sh --quick` 40 PASS / 0 FAIL；权限 baseline 349/349 + 2 个已声明端点。
- 已通过项（逐条证据见 `harness/evidence/<ID>.md`）：
  - harness：F-001、F-005（static_pass）、F-013（e2e_pass）。
  - AI-Agent 问数：F-006/F-007/F-011/F-012/F-013（e2e_pass）、F-008/F-009/F-010（unit_pass）。
  - 异常巡检：F-014/F-015/F-016（e2e_pass）。
  - S1 M0：F-017（e2e_pass）。
  - S1 M1a：F-018（e2e_pass）；F-019~F-025（unit_pass）、F-026（**e2e_pass**，真实浏览器验收）—— PG 迁移地基 / ExecGrant 与 23 边状态机 / 三轴引擎与 tick 冻结 / 卡片落库与抽屉 feed / tick 运行链路 / 灰区挂起受理端点 / `/zc-check/**` 鉴权加固 / 前端形态 B 右侧抽屉。
  - 传统队列：F-002 储位管理四页（**blocked**：8103 无 C++ 服务，前端仍 25 例 unit_pass，后端 `static_pass + runtime_unverified`）、F-003 商品明细只读页（**e2e_pass**，真实浏览器 + j5 真实返回）。
- 运行时底座：本机 `192.168.101.91`；虚拟机 `192.168.89.128` 提供 Nacos 8848 / Redis 6379 / MySQL 3306（**PG 5432 未起**）；本机原生 PostgreSQL 16.15 @5432（库 `ragent`）。
- 工具链实测：Python 3.14.7 = `D:\DownloadPackage\environment\python.exe`；uv 0.13.1 = `C:\Users\a\.local\bin\uv.exe`（不在 PATH）；JDK17 = `D:\DownloadPackage\environment\jdk-17.0.20.1+1`（PATH 上的 java 是 JDK8，不能用于 Spring Boot 3）；mvn = `D:\DownloadPackage\Maven\apache-maven-3.6.3-bin\apache-maven-3.6.3\bin\mvn.cmd`；Git Bash = `D:\DownloadPackage\environment\Git\Git\bin\bash.exe`（不在 PATH）。
- Git：父仓库 `main`，**单仓模式**（`zero-one-10wms/*` 全部为 mode 100644 普通文件，无 gitlink）；历史嵌套仓库 `zero-one-10wms/.git` HEAD `7ef08d8` 不作为提交目标。
- 标准路径：启动 `cd zero-one-10wms && ./init.sh --quick`（Git Bash）；验证 `--quick` → `--cpp` → 按功能 `--java <module>` / `--frontend` / `--verify` / `--agent`。

## 当前阻塞

- **F-002（blocked）**：储位管理依赖的 C++ `wms-c3-chuweiguanli` 本机无 8103 监听、无 cmake/MSVC；2026-11-28 复核经网关调用三个列表端点均 **500**（路由已登记、下游不可达）。前端四页仍由 25 例 vitest 支撑。
- **F-004（blocked）**：本机无 cmake/MSVC，C++ 只能 `static_pass + runtime_unverified`；2026-11-28 已取得部分运行时证据（Nacos/MySQL/Redis/PG 可用，gateway+login 真实登录 200，j7/j5 启动并按角色返回真实数据），仅差 C++ 编译与启动。
- **生产上线待办（与 dev 收口无关）**：业务确认 prod 温度词表/阈值/间隔；518 接口角色矩阵落库后开启 `deny-unregistered`；prod 独立凭据初始化与轮换；定时巡检 / 失败恢复 / 监控 / 保留期观察。

## 下一步

- 登记队列无未收口项，**下一步需用户指定**：补齐 C++ 工具链解 F-002/F-004，或登记新条目（M1b dev 影子 / M1a 硬化项：`psycopg-pool`、能力开关种子、真实角色数据）。
- **M1b 仅限 dev 影子；M2（库存账本架构）待独立冻结；M3 live 未放行——三者均不得开工。**

## 本轮 harness 重构（2026-11-28）

- 开工热路径瘦身：feature_list.json 161.7 KB → 18.0 KB（证据外置到 `harness/evidence/`）；PROGRESS.md 141.6 KB → 本文件，历史归档到 `harness/progress-archive/`。
- 规则层下沉：四栈局部 AGENTS.md 建于 `wms-java/` `wms-cpp/` `wms-frontend/` `wms-agent/`；父根与子仓 AGENTS.md 退回目录页。
- 冲突修正：`architecture.md` gitlink 决策、`MEMORY.md` 的 `git add -A` 口径、`enforcement-capability.md` 死链均已修复。
- 防膨胀门禁：`init.sh --quick` 新增体积告警（AGENTS.md / PROGRESS.md / feature_list.json 越限即 `[WARN]`）。
- 检索面治理：`.gitignore` / `.ignore` 补齐 `.venv/`、`.uv/`、`node_modules/`、`pytest-of-*/` 等（父根与子仓各一份 `.ignore`）；`wms-agent/pyproject.toml` 增 `norecursedirs`，pytest 收集面收敛到 `tests/`——对拍默认配置收集数 769 = 769（= 757 passed + 12 skipped），无用例丢失。

## 本轮真实浏览器验收（2026-11-28）

- 环境修复：10001 网关（陈旧 46h，端口在听但全部请求挂起）与 11200 Agent（陈旧 45h，早于 F-022 router，feed 直连/经网关均 404）经用户批准重启后恢复；同轮启动 j7（10710）、j5（10510）与前端 vite（3000）。
- 真实链路取证：服务令牌 → 网关 → j7 → MySQL → 轴引擎 → PG 的真实 tick 落卡（第 1 拍 created=1、第 2 拍 replayed=1 幂等、第 3 拍 STALL_SUP）；`S1LifecycleScheduler` 在真实 deadline 后把卡从 `PENDING_ACTION` 推进到 `FALLBACK_TRIGGERED`；`GET /agent/s1/drawer/feed` 返回 1 张卡与后端 `serverNow`。
- 浏览器取证（`agent-browser` + 真实 Chrome 158，截图在 `harness/evidence/assets/`）：F-026 抽屉渲染该真实兜底卡（标题「管理层 · 异常熔断抽屉」+ `management` 徽标 + `P1 R2` + 「兜底 已超时」+ 页脚服务器时间）；F-003 商品明细页渲染 j5 真实 3 行数据。
- 未覆盖与边界：登录表单带行为验证码，浏览器会话用真实 `/auth/oauth/token` 取得的令牌注入 `localStorage.token` 建立（该令牌同时写入网关校验键 `admin:token`）；四类非管理层角色本环境无账号，仍只有 vitest 证据；F-002 三端点经网关实测 500，如实记 blocked。
