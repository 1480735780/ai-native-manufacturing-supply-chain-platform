# zero-one-10wms 项目规则

> 本文件是**目录页**：只给全局契约与路由，具体栈的规则在各自的局部 AGENTS.md。
> 父仓库 `../AGENTS.md` 管仓库关系与提交红线；全局行为契约在用户级 `SOUL.md`。
> 深层细节按需加载，不在此重复。

## 项目概览

- 产品：仓储管理系统（WMS），覆盖基础资料、入库、库内、出库、盘点、计费、报表等仓库履约流程。
- 技术栈：Java（Spring Cloud Alibaba / Spring Boot 2.3 / MyBatis-Plus）、C++（oatpp / CMake）、Vue3（Vite / Element Plus / Pinia）、Python 3.14（FastAPI，WMS 问数/巡检 Agent）、MySQL、Redis、PostgreSQL、Nacos、RocketMQ、FastDFS。
- 当前阶段：功能补齐与运行时验证并行；配置类功能多为静态完成，C++/端到端运行证据仍不足。

## 目录结构与局部规则

| 路径 | 职责 | 局部规则 |
|---|---|---|
| `wms-java/` | Java 微服务（22 模块：common/domain/apis/gateway/oauth2/login + j1~j8 业务） | `wms-java/AGENTS.md` |
| `wms-cpp/` | C++ oatpp 微服务（lib-* + c1~c8 业务 + arch-tests） | `wms-cpp/AGENTS.md` |
| `wms-frontend/` | Vue3 前端（`src/apis/` 接口层、`src/views/` 页面、文件路由 + `definePage`） | `wms-frontend/AGENTS.md` |
| `wms-agent/` | Python FastAPI 问数/巡检 Agent 服务 | `wms-agent/AGENTS.md` |
| `documents/` | 需求、数据库、编码规范、环境搭建、版本计划 | — |
| `nacos-config/` | Nacos 配置样例 | — |
| `harness/` | `evidence/<F-ID>.md` 功能证据正文、`progress-archive/` 历史归档 | — |
| `.dsh-scratch/` | 编码探测、静态校验等辅助脚本（不提交业务代码） | — |

## 全局硬约束

1. C++ c7/c8 源码 UTF-8 与 GB18030 混存、行尾多为 CRLF；改文件前逐文件探测并原样保持。
2. 前端只经 `src/apis/` 访问后端；字典页统一走 `use-dict-page.ts` + `DictPage.vue` 工厂；导出兼容 201。
3. C++ 变更须经 MSVC + CMake + Ninja 编译链接验证；未完成真实 MySQL/Redis 运行时端到端联调前，`verification_level` 记 `static_pass` 并在 evidence 注明 `runtime_unverified`（依据是编译链接已过、运行时未验，不是缺少编译器），**不得简写为「通过」**。
4. 不覆盖、不 stash、不 checkout 用户既有改动；提交只暂存本轮明确路径。
5. 资金、库存过账、PLC 指令、权限边界的改动必须有运行时或端到端证据；否则记 `runtime_unverified` 或 `blocked`。
6. 不删除或削弱测试来制造通过；不把日志、密钥、临时推断写入 `MEMORY.md`。

## 标准命令

```bash
cd zero-one-10wms
./init.sh --quick          # 环境、状态文件、Git 基线、关键文件检查 + 防膨胀门禁
./init.sh --cpp            # C++ 模块注册与词条重复键静态检查
./init.sh --agent          # Agent 依赖与关键文件自检
./init.sh --frontend       # 前端生产构建
./init.sh --java <module>  # Java 单模块编译
./init.sh --java-test      # 巡检前置 Java 门禁测试
./init.sh --verify         # Java 编译 + 前端构建 + C++ 静态检查（较慢）
```

> 本机无 `bash` 时用 Git Bash（`D:\DownloadPackage\environment\Git\Git\bin\bash.exe`）打开本目录执行；PowerShell 不能直接运行 `.sh`。

## 完成定义

功能从 `in_progress` 改为 `passing` 前，必须同时满足：

1. 用户可见行为已实现，范围只限该功能。
2. `feature_list.json` 中的 `verification` 步骤已实际执行。
3. 验证结果写入 `evidence`（正文外置在 `harness/evidence/<ID>.md`，JSON 内只留指针）。
4. 项目仍能按 `init.sh` 的标准路径启动或构建。
5. `PROGRESS.md` 已更新，下一步和剩余风险明确。

没有证据时不得写 `passing`。

## 状态文件与 WIP

| 文件 | 职责 |
|---|---|
| `feature_list.json` | 机器可读功能状态（唯一事实源）；同一时间只能有一个 `in_progress` |
| `harness/evidence/<ID>.md` | 功能级验证步骤/证据/备注全文 |
| `PROGRESS.md` | 当前状态、阻塞、下一步（**热路径，≤80 行**） |
| `harness/progress-archive/` | 逐轮历史归档，按需检索，不要整目录读入 |
| `.workbuddy-ai/memory/MEMORY.md` | 稳定事实、已验证命令、明确决策 |

开工顺序：读本文件 → 读 `PROGRESS.md` → 读 `feature_list.json` → 看 `git log --oneline -5` → 跑 `./init.sh --quick` → 只选一个最高优先级功能；进入某个栈前**必须**读该栈的 `AGENTS.md`。

## 深链接

- 架构、模块地图、工程硬约定：`architecture.md`
- 开工/收尾、Git 守卫、审计链、异常处理：`process.md`
- 强制能力探针：`../enforcement-capability.md`
- 数据库脚本与需求：`documents/02、项目需求/`
- 编码规范：`documents/03、编码规范/`
