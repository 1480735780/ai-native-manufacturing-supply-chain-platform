# wms-cpp 局部规则

> 只在本目录内工作时读本文件。跨栈契约、状态机与流程见 `../AGENTS.md`、`../architecture.md`、`../process.md`。

## 模块地图（以 `CMakeLists.txt` 的 `add_subdirectory` 为准）

| 分组 | 目录 |
|---|---|
| 基础库 | `lib-common` `lib-oatpp` `lib-mysql` `lib-dy` |
| C1 | `wms-c1-bconf`（基础配置）`wms-c1-persalloc`（人员分配） |
| C2 | `wms-c2-comconfig`（企业配置） |
| C3 | `wms-c3-chuweiguanli`（储位管理）`wms-c3-kuneiguanli`（库内管理） |
| C4 | `wms-c4-icmanagement`（盘点）`wms-c4-billingconfig` `wms-c4-billingtype`（计费） |
| C5 | `wms-c5-costconfig` `wms-c5-costmanagement` `wms-c5-warningmanagement` |
| C6 | `wms-c6-areaconf` `wms-c6-staffconf` |
| C7/C8 | `wms-c7-reposity` `wms-c8-platmanag` `wms-c8-wconfig` |
| 其他 | `arch-tests`（架构与静态测试）`arch-demo` `nacos-register` |

## 标准命令

```bash
cd wms-cpp
./build.sh          # Linux/CI 环境；本机无 cmake/MSVC 时不执行
./run-back.sh       # 按模块 README 运行
./build-nodoc.sh    # 不生成文档的构建（CI 常用）
```

```bash
cd zero-one-10wms
./init.sh --cpp     # 模块注册 + zh-dict.yaml 重复顶层键静态检查
```

## 本栈硬约束

1. **编码与行尾（最容易踩）**：`wms-c7-reposity` / `wms-c8-*` 源码 **UTF-8 与 GB18030 混存**，行尾多为 **CRLF**。改文件前逐文件探测编码与行尾并**原样保持**；用 `.dsh-scratch/enc.py`、`.dsh-scratch/patchlib.py` 辅助，不要用会重写整文件编码的工具。
2. **oatpp 主键**：`executeInsert` 返回 `LAST_INSERT_ID()`，对 varchar UUID 主键表无意义；判断插入成功必须用 `executeUpdate`（受影响行数）。
3. **路由 PATH 必须以 `/` 开头**（`info->path = PATH` 原样使用）。端点唯一性按「**HTTP 方法 + 路径**」校验——同路径不同方法合法。
4. **SQL 参数化**：批量删除一律 `SQLPARAMS_PUSH` 逐个 push 占位符，**禁止字符串拼接**。
5. **词条**：`zh-dict.yaml` 同名顶层键会被 yaml-cpp 后者**静默覆盖**；新增词条前先查重复键。
6. **本机不编译**：无 cmake/MSVC 时**只做静态校验**，结果固定记 `static_pass + runtime_unverified`，**不得简写为「通过」**，也不得删除或跳过静态检查制造通过。

## 验证与证据

| 层 | 手段 | 允许标签 |
|---|---|---|
| 静态 | `init.sh --cpp`；按范围补跑 `.dsh-scratch/` 的类声明/定义、宏映射、SQL 三一致、include 解析、端点唯一性、词条存在性检查 | `static_pass` |
| 行为 | 无本机运行时 | — |
| 系统 | CI/Linux 编译 + 服务启动 + 接口 | `e2e_pass`（当前无） |

- 改 C++ 代码时，除 `init.sh --cpp` 外**还要**按改动范围跑 `.dsh-scratch/` 的静态检查并把结果写进 `evidence`。
- 证据写入 `../feature_list.json` 的 `evidence`（正文已外置到 `../harness/evidence/<ID>.md`），摘要写 `../PROGRESS.md`。
