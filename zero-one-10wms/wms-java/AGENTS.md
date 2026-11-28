# wms-java 局部规则

> 只在本目录内工作时读本文件。跨栈契约、状态机与流程见 `../AGENTS.md`、`../architecture.md`、`../process.md`。

## 模块地图（以 `pom.xml` 的 `<modules>` 为准）

| 分组 | 模块 |
|---|---|
| 公共 | `wms-common`（工具/异常/返回结构/权限注解/S1 授权）、`wms-domain`（DTO/VO/Mapper）、`wms-apis`（Feign 契约）、`wms-doc` |
| 入口 | `wms-gateway`（路由+鉴权）、`wms-oauth2`、`wms-login` |
| 业务 | `wms-j1-dashboard` `wms-j1-sysmanager` `wms-j2-sysmgr` `wms-j2-message` `wms-j2-notice` `wms-j2-msgmw` `wms-j2-ws` `wms-j3-sysmanager` `wms-j3-daycheck` `wms-j4-baseConfig` `wms-j5-basezl` `wms-j6-stockln` `wms-j7-outgoodsmanage` `wms-j8-othermana` `wms-j8-exportmana` |

## 标准命令

```bash
cd wms-java
mvn -o -pl <module> -am compile -DskipTests   # 单模块编译（离线）
mvn -o -DskipTests compile                      # 全 reactor 编译
mvn -o -pl wms-common,wms-j3-daycheck -am test  # 门禁测试类见 init.sh:383
```

- **必须 JDK 17**：`D:\DownloadPackage\environment\jdk-17.0.20.1+1`。PATH 上的 `java` 是 JDK 8，**不能**用于 Spring Boot 3。
- Maven：`D:\DownloadPackage\Maven\apache-maven-3.6.3-bin\apache-maven-3.6.3\bin\mvn.cmd`。
- 编译一律带 `-o`（离线），避免联网拉依赖导致门禁漂移。

## 本栈硬约束

1. **成功码 `10000`**；分页返回 `pageIndex / pageSize / total / pages / rows`。C++ 侧 `JsonVO` 成功码是 `0`，导出兼容 `201`。
2. **DTO 动态更新**用 `API_DTO_FIELD_DEFAULT`；`API_DTO_FIELD` 第 5 参数才是真默认值。未传字段不得被默认值覆盖。
3. **权限声明用 `@ResourcePermission`**（`wms-common/.../security/ResourcePermission.java`）：
   - `roles` 是**任一即可**（OR），**不是数据范围**；仓库/租户/本人范围仍须业务层校验。
   - `allowPublic=true` 只表示拟匿名，**必须**另行评审并显式加入网关 `white-paths`，不能只凭注解绕过认证；且不能同时声明 `roles`。
   - 注解本身**不改数据库、不刷网关缓存、不自动放行**。新增接口必须同时完成资源登记 + 缓存刷新。
   - 运行时以网关资源角色配置为准；删除、导出、财务、权限管理接口必须人工评审。
4. **跨服务调用**走 `wms-apis` 契约或网关，不直接写别的服务的数据表。
5. **S1 ExecGrant**：HMAC 验签 + `kid` 轮换 + 一次性 `jti` 防重放；验签与切面消费顺序由 `wms-common/.../s1/authorize/` 保证，改动必须跑 `S1ExecGrant*` 三个测试类。
6. **契约用测试锁住**：对外 DTO 的字段集合用 Jackson 序列化测试锁定（如 `GoodsContractTest`）；改动 DTO 字段必须同步改测试与前端。

## 验证与证据

| 层 | 手段 | 允许标签 |
|---|---|---|
| 静态 | `mvn -o ... compile` | `static_pass` |
| 行为 | 门禁测试类（`init.sh --java-test`，当前 32 类 249 tests 全绿） | `unit_pass` |
| 系统 | 服务启动 + 网关路由 + 真实接口 | `e2e_pass` |

- `init.sh --java-test` 会先删 `target/surefire-reports/*.xml` 再跑，防止被过滤掉的测试类借用旧报告造「假通过」；新增门禁测试类要同步加进 `init.sh:383` 的 `test_filter` 与报告存在性校验列表。
- 涉及资金、库存过账、权限边界的改动必须有运行时或端到端证据，否则只能记 `runtime_unverified` / `blocked`。
- 证据写入 `../feature_list.json` 的 `evidence`（正文已外置到 `../harness/evidence/<ID>.md`），摘要写 `../PROGRESS.md`。
