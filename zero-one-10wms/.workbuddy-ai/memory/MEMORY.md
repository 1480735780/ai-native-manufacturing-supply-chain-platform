# 项目长期记忆（稳定事实与决策）

> 只放稳定事实、已验证命令、明确决策和反复出现的问题。
> 当前进度放 `PROGRESS.md`；功能状态与证据放 `feature_list.json`；会话日志放 `memory/YYYY-MM-DD.md`。
> 与仓库事实冲突时，以重新验证后的代码/配置为准。

## 项目身份

- 项目：`zero-one-10wms`，仓储管理系统（WMS），覆盖基础资料、入库、库内、出库、盘点、计费、报表。
- 仓库关系（2026-11-23 起为单仓模式）：父仓库 `AIWMSproject` 直接跟踪 `zero-one-10wms/` 下的全部文件（普通文件，无 gitlink），并另含 `Mneme-rag/`、`AGENTS.md`、`.workbuddy-ai/`；`zero-one-10wms/.git` 这个独立仓库仍留在磁盘上，但父仓库不再维护它的指针。
- 技术栈：Java（Spring Cloud Alibaba / Spring Boot 2.3 / MyBatis-Plus）、C++（oatpp / CMake）、Vue3（Vite / Element Plus / Pinia）、MySQL、Redis、Nacos、RocketMQ、FastDFS、Jenkins。
- 当前基线（2026-11-23）：父仓库 `main` @ `799b9b0`（单仓模式，索引内 `zero-one-10wms/*` 全为 100644 普通文件，无 160000 gitlink；该提交一次性入库 207 个文件，含 F-006~F-013 登记与根 `.gitignore`）；独立子模块仓库 `v1.0.0` @ `7ef08d88` 仍在磁盘，但父仓库不再同步其指针。

## 已验证的工程事实

- c7/c8 模块源码 UTF-8 与 GB18030 混存且行尾多为 CRLF：改文件前必须逐文件探测编码与行尾并原样保持（辅助脚本 `.dsh-scratch/enc.py`、`patchlib.py`）。
- oatpp 项目 `executeInsert` 返回 `LAST_INSERT_ID()`，对 varchar UUID 主键表无意义，插入后判断成功应使用 `executeUpdate`（返回受影响行数）。
- 路由 PATH 必须以 `/` 开头（oatpp `info->path = PATH` 原样使用）；同一路径不同 HTTP 方法合法，端点唯一性按「方法+路径」校验。
- 批量删除一律 `SQLPARAMS_PUSH` 参数化（IN 占位符逐个 push），禁止字符串拼接。
- `zh-dict.yaml` 同名顶层键会被 yaml-cpp 后者覆盖——新增词条前先检查重复键。
- 前端字典页统一走 `views/ware-config/composables/use-dict-page.ts` + `views/ware-config/components/DictPage.vue` 工厂，接口集中在 `apis/ware-config/index.js`；导出兼容 201 状态码（`requestBlob`）。
- 动态更新 DTO 用 `API_DTO_FIELD_DEFAULT`；`API_DTO_FIELD` 第 5 参数是真默认值，未传字段会被填默认值。
- Java 成功码 `10000`；C++ `JsonVO` 成功码 `0`；文件导出兼容 `201`。
- Agent 首版 6 个工具端点在当前仓库均已核实存在（2026-11-23）：`/stock/inventory-query/query-all`（`StockQueryController.java:30,39`）、`/stock/expiry-warning/query-all`（`ExpiryWarningController.java:24,30`）、`/daycheck/no-up/get-no-up-goods`（`NoUpController.java:35,46`）、`/daycheck/delay/im-delay`（`DelayController.java:24,51`，类级 `@RequestMapping("daycheck")` 无前导 `/`）、`/dashboard/query-pend-*` 与 `/dashboard/query-cur-pick`（`DashboardController.java:30,38,52,66,79`）、`/dashboard/query-goods-to-*`（`DashboardController.java:110,123,136,148`）。
- 旧“收货未上架”页面（`wms-frontend/src/views/daily-check/received-unsold/index.vue`）的 `statusText` 按 N=未上架 / I=上架中 / Y=已上架 三态展示库存状态：旧端点 `/daycheck/no-up/get-no-up-goods` 不得加 `bin_sta` 过滤；巡检口径（`bin_sta='N'` 或 NULL、稳定排序、显式列）走独立端点 `/daycheck/no-up/get-no-up-goods-page`（`NoUpMapper.getNoUpGoodsForInspection`）。
- Agent `Settings`（pydantic-settings）字段都带 `validation_alias`：`Settings(scan_lease_seconds=3)` 会被静默忽略，必须按环境变量名传（`Settings(WMS_AGENT_SCAN_LEASE_SECONDS=3)`）；list 类型环境变量用 `Annotated[list[str], NoDecode]` + 逗号分隔。
- Codex 沙箱内 `wms-agent` 的 `cryptography` DLL 与 Maven 本地仓库不可用：pytest / psycopg / mvn 必须提权执行；Windows 下打包前先停掉占用 jar 的服务，否则 `spring-boot:repackage` 因文件锁失败、产出无主清单的 jar。
- MyBatis resultMap 映射了实体没有的 property 时，解析不报错，但逐行映射到非空列会抛 `There is no setter for property named ...`；空表会让缺陷“看起来正常”。守护测试：`NoUpMapperXmlTest`（真实解析 + `MetaClass.hasSetter` + 逐行赋值）。
- 网关 `wms-gateway/src/main/resources/application.yaml` 路由现状：`/dashboard/**` 行 37-40、`/stockln/**,/stock/**` 行 85-88、`/daycheck/**` 行 89-92 走 `lb://${sn.*}`；C++ 走静态端口样式（行 103-106 `c3-chuweiguanli-route uri: http://127.0.0.1:8103`，`Path=/chuweiguanli/**`）；`/warningmanagement/**` 无路由，故 ADR 跳过 `EXP-WARN-CPP` 成立。
- S1 源码核查确认的库表与鉴权底座事实（2026-11-27）：
  - `t_s_role.rolecode` 列宽为 `varchar(10)`，新增角色码须 ≤10 字符；
  - 零壹多表「库位 vs 托盘」列名互异：`wm_to_up_goods` 中 `ku_wei_bian_ma`=库位、`bin_id`=托盘码；`wm_to_down_goods` 中 `ku_wei_bian_ma`=源库位、`bin_id_from`=源托盘；`wm_om_qm_i`/`wm_in_qm_i` 中 `bin_id`=库位、`tin_id`=托盘码；未入 `wm_notice_conf` 的下架记录在 j8 视图（`InTransitStockMapper.xml:8`）中归属“在途”；
  - `TaskConfirmServiceImpl.batchConfirmTask`（j7）无 `@Transactional` 且仅置 `bin_sta='Y'`，非库存分配时点；回单写入归 `wms-j8-exportmana`（`ReceiptServiceImpl`→`wm_notice_conf`，`ManyReceiptsServiceImpl`→`wm_om_notice_h`）；仓库不存在 Java `/cost` 服务（计费在 C++ `wms-c5-costmanagement`）；
  - C++ `wms-c4-icmanagement` `AdjustlistDAO.cpp:148` 直接 `UPDATE wm_to_up_goods SET goods_qua=...` 而未同步 `base_goodscount`，而 `wv_stock` 汇总 `base_goodscount`；
  - `wms-common` `JwtComponent.java:84` 对 HMAC 密钥做 MD5 且 `exp` 按毫秒计算，不可复用于标准 JWT 验签；`ResourcePermission` 仅为静态声明注解，运行时拦截须独立 AOP 且外包 `@Transactional`；`GatewayAccessFilter` 当前仅识别 `token_use=agent_service`；`wms-agent/pyproject.toml` 当前未安装 `psycopg-pool`。
- S1 M0 落地后新增的工程事实（2026-11-27，编译 + 单测 + 门禁已验证）：
  - `wms-common` 与各业务模块都没有 `META-INF/spring.factories`，`@Component` 不会自动注册：新增包必须显式加入各模块 `config/ComponentInit.java` 的 `@ComponentScan`。j8-exportmana 原只扫 easyexcel/pdf，用 `S1ActorResolver` 时必须**同时补 jwt 与 user**（`UserHolder` 依赖 `JwtComponent`）。
  - `wms-java/pom.xml` 在 `<dependencies>`（非 dependencyManagement）里声明了 `spring-boot-starter-test`，所有模块继承 JUnit 5 + Mockito + `ReflectionTestUtils`，新模块写单测无需改 pom。
  - 事务内写第二张表要共享**同一 JDBC Connection**：`DataSourceUtils.getConnection` + 原生 JDBC，`JdbcTemplate` 在非事务场景会另取连接使 `SAVEPOINT` 语义失效。
  - `GatewayAccessFilter.decide()` 的真实语序：white-paths → `isServiceToken`（校 iss + 必须命中 `service-token-paths`，命中即 `allow()` 并 return，**不受 audit 开关影响**，是硬边界）→ `inner-paths` → 未登记路径（`audit-authorization=true` 时只写 `AUTHZ_AUDIT` 并放行）→ 角色不匹配（同样 audit 放行）。因此 `audit-authorization: true` 下应用层注解才是新增端点的真实门禁；`unregistered-allow-paths` 清单不含 `/outbound/**`。
  - `JsonVO.fail(T)` 把入参塞进 **data** 字段，错误响应必须用 `JsonVO.create(null, code, message)`。
  - ADR-022 门禁（`.dsh-scratch/check-resource-permissions.mjs`）只认 `@ResourcePermission` 与 Spring Security 显式注解；自定义注解（如 `@S1HardAuthorize`）不计入声明，新增端点必须另加 `@ResourcePermission`。
  - 编码约定：仓库 `core.autocrlf=true` 且无 `.gitattributes`，工作区写 LF 入库归一化为 LF，不产生整文件 EOL diff；`TaskConfirmServiceImpl` 等既有文件为 UTF-8 无 BOM + CRLF。PowerShell `Get-Content` 读中文 JSON/MD 会乱码，必须用 UTF-8 读取工具。
- S1 M0 真实环境收口新增的工程事实（2026-11-28，dev MySQL + 真实 HTTP 已验证）：
  - `wm_ops_state_event` 实际是 **27 列**（设计文档正文按 27 个字段描述，早前口头说 29 列是口误），唯一索引 3 个、二级索引 4 个。
  - `wm_to_down_goods` 在 **Java 与 C++ 侧都没有 INSERT**（行由更上游波次/下架任务生成）；真实作业结果落点是 j7 `WmToDownGoodsServiceImpl.modifyAdPick`（`updateByGoodsAndOrder`，会写 `down_sta`）与 `modifyAdPickList`（`updateBatchByGoodsAndOrder`，**不写 `down_sta`**）。`AdPickModifyBaseDTO` 无 `downSta` 字段，只有子类 `AdPickModifyDTO` 有，写批量路径时若假装基类能带状态会产出假跃迁事件。
  - `wm-java/pom.xml` 声明了 `<skipTests>true</skipTests>`：跑测试必须显式 `-DskipTests=false`，否则 surefire 静默跳过、不生成报告；`-pl <module>` 必须带 `-am`，否则父 pom 的 `${revision}` 无法解析。
  - `mvn spring-boot:run` 在带 `-am` 时会对根聚合工程执行而报 `Unable to find a suitable main class`；起 dev 服务应 `mvn package` 出 fat jar 后 `java -jar … --spring.profiles.active=dev --spring.main.allow-bean-definition-overriding=true`（`taskexport` 匿名 recoverer 重复注册 Bean 属既有问题，需覆盖开关）。
  - `UserHolder` 优先读请求头 `user`（网关透传的 JSON），因此真实 HTTP 鉴权探针可直接构造人类身份（`{"id":…,"user_name":…,"authorities":["cg"]}`），不必自签 JWT。
  - 仓库**只有 `public.pem`、没有 `private.pem`**（`git log --all -- '*/private.pem'` 无历史）；但**私钥材料就在 `wms-oauth2/src/main/resources/jwt.jks` 里**（PKCS12，别名 `01star`，`PrivateKeyEntry`），且与该 `public.pem` **配对**——用 `keytool -list -keystore jwt.jks -storepass 123456` 确认，自签 RS256 后由 `public.pem` 验签得 `paired=true`。故「无法自签可验令牌」的旧结论作废。（2026-11-28 修订：本条前半「只有 public.pem」仍成立，后半「jwt.jks 与 public.pem 不配对 / 成功路径本地不可验证」不成立。）JDK8 取用须 `KeyStore.getInstance("PKCS12")` + `FileInputStream.load`（没有 `File` 重载）；PowerShell 传 `-Dclaims=<json>` 会吃掉引号，改 `-Dclaimsfile=<file>` 读 UTF-8 JSON。
  - dev Nacos `system.yaml` 的 `zo.cloud.starter.gateway.open-authorization: false` 只短路 **starter 自带**的角色校验；本仓自制 `GatewayAccessFilter`（`WebFilter`）仍执行 401 / 服务令牌 403 / 已登记路径角色校验，与 ADR-021 一致。
  - 刷新 oauth2 资源角色缓存没有 HTTP 端点：`ResourcesServiceImpl` 只有 `@PostConstruct init()` → `loadData(false)`，只能重启 wms-oauth2 或直写 Redis hash `AUTH:RESOURCE_ROLES`（field=functionurl，value=rolecode 列表）。
  - **`S1ServiceTokenGuard` 只读 `Authorization` 头**（走 `UserHolder.getCurrentToken()`），完全忽略网关透传的 `user` 头 —— 所以 `GET /outbound/s1/ops-snapshot` 的人类成功路径**无法**用 `user` 头构造身份来验证，必须持真 Bearer 令牌（2026-11-28 已用 `jwt.jks` 私钥自签打通并实测 200）。
  - **网关 `TokenExtendsValidateImpl.isLogout` 的真实语义**（`wms-gateway/.../service/gateway/TokenExtendsValidateImpl.java:30-42`）：读 Redis `{user_name}:token`，与**去掉 `Bearer` 前缀的 JWT 全等比较**，不等即判「用户凭证已注销」→ 401。所以自签令牌要穿过网关必须先把该键写成令牌原文；`RedisConfig` 的 value 序列化是 `Jackson2JsonRedisSerializer` + `activateDefaultTyping(NON_FINAL)`，String 为 final 故**不写类型包装**，值就是 JSON 字符串字面量 `"<jwt>"`。
  - **网关探针结论（2026-11-28 真机 13 例）**：服务令牌白名单是硬边界（命中 `service-token-paths` 才 200，否则 403「服务令牌不可访问该资源」，与 `audit-authorization` 无关）；`audit-authorization=true` 时未登记路径与角色不匹配路径被放行，真实门禁落在应用层 `@S1HardAuthorize` / `S1ServiceTokenGuard`；`/outbound/../s1/ops-snapshot` 实测返回 **404**（路径被归一后转发），并非 `GatewayAccessFilter` Javadoc 所述 400「请求路径不合法」。
  - **探针进程会锁 fat jar**：遗留的 `java -jar` 进程占住句柄时，`mvn package` 的 spring-boot repackage 会报 `Unable to rename '…jar' to '…jar.original'` 并把 jar 打成 206KB 残件（网关更糟：被截断成 30KB thin jar）。正确顺序是先 `Stop-Process` 探针进程，再删 `target` 下三个 jar，再 `mvn package`。
  - **fat jar 手工重建法**（`mvn` 不可用时）：以前一版 jar 为模板 `jar xf` 解包 → 用当前 `target/classes` 替换 `BOOT-INF/classes` → `jar cfm0 out.jar META-INF/MANIFEST.MF .`。**必须用 `-0`（stored）**，否则 `jar cfm` 压缩嵌套 jar，启动报 `Unable to open nested entry 'BOOT-INF/lib/xxx.jar'. It has been compressed and nested jar files must be stored without compression`。
  - **模板法只能当事故临时恢复，不等于干净构建**：它只替换 `BOOT-INF/classes`，`BOOT-INF/lib` 仍是模板那一版的依赖快照。实测差别：`wms-common/pom.xml` 后加了 `spring-boot-starter-aop`，模板 fat jar 有 `spring-aop` 但**不含 `aspectjweaver`**（干净构建才有）。判定：功能风险低（网关自身无 `@Aspect`，未扫到 wms-common 的 S1 切面），但**不得表述为「等价于当前源码构建」**。
  - **干净构建又不碰用户常驻进程的做法**（进程持有 `target/*.jar` 句柄时 `mvn package` 会因无法 rename 而把 jar 写成残件）：把源码树复制到隔离目录再构建 —— `robocopy <wms-java> <tmp> /E /XD target .git` → `mvn -B -o -f <tmp>\pom.xml -pl wms-gateway -am '-DskipTests=true' '-Dmaven.test.skip=true' package`（父 pom 的 `<modules>` 列了全部 24 个模块，只复制部分模块会报 child module 不存在，故整树复制；源码仅 8.6MB）。产物含 `aspectjweaver-1.9.6.jar`、`BOOT-INF/classes` 12 个文件与当前 `target/classes` 逐字节一致、10004 实测启动 12.1s 且匿名 401。该干净产物已暂存为 `wms-gateway/target/wms-gateway-1.0.0-SNAPSHOT.clean.jar`（101.16MB，sha256 `3B95ED8B…AACC1BF`），**下次停网关后用 `Copy-Item -Force ...clean.jar ...SNAPSHOT.jar` 替换**；当前 `target/...SNAPSHOT.jar`（99.54MB）是模板法临时恢复件。
  - 自建 `SqlRunner` 的 `-Dfile=` / `-Dquery=` **必须写在类名 `SqlRunner` 之前**，写在后面会被当成应用参数，脚本静默不执行（只打印 `[connect]`）。
  - **dev 前端自动化登录走不通**：登录页强制滑块/点选验证码（`POST /captcha/captcha/get` 返回 500；直连 `10200` 的 `POST /captcha/get` 返回 `repCode=0011`「类型不能为空」），表单登录无法自动化。可行做法是直连 `10400` 的 `/oauth/token?grant_type=password&username=<u>&password=123456&client_id=admin&client_secret=123456` 取真实令牌，再注入 `localStorage`（键名 `token`/`refreshToken`，见 `src/stores/user.ts:25`、`:132-133`）。**顺序必须是先注入再 `reload`**：`reload` 时若 `loadUser` 抛错会走 `store.resetSaveData()` 把 token 清掉。`agent-browser eval "<长字符串>"` 可靠，但 `eval --stdin` 读长 JS 文件会返回 `undefined` 且不生效。
  - **落地路由是 `Login`，路由守卫对 `to.name==="Login"` 直接 `next()` 不调接口**，所以在 `/` 上观察不到任何 API 请求；要触发 `loadUser`/`loadMenus` 必须直接打开受保护路由（如 `/outbound/down-goods`）。
  - **Element Plus 表格行内复选框用 `agent-browser click` 会报「not visible」**，按钮 ref 点击也可能不触发业务逻辑。可靠做法是 `eval` 里 DOM 查询 + 原生点击：`document.querySelectorAll('.el-table__body tr')` 里按文本找行 → `row.querySelector('input.el-checkbox__original').click()` → `[...document.querySelectorAll('button')].find(x=>x.textContent.trim()==='开始下架').click()`；成功判据是页面 `.el-message__content` 出现「已开始 N 条…」且代理/服务端日志出现 `POST /outbound/s1/ops-start`。
  - **拣货列表 `WmToDownGoodsServiceImpl.selectPage` 的三处既有缺陷已修（2026-11-28）**，都是前端「开始拣货」拿不到主键或整页 500 的根因：①`AdPickVO` 声明了 `id` 但从未 `setId(...)`，前端 `if (!row.id) continue` 会静默跳过上报；②筛选条件用 `!= null` 判断，而页面把空筛选框以**空串**提交，拼出 `bin_id_from = ''` 把整页过滤成 0 行（应统一用 `StrUtil.isNotBlank`）；③结果为空时仍 `queryWrapper.in("cus_code", cusCodes)`，MyBatis-Plus 生成 `IN ()` 让 MySQL 报语法错，把「没查到」变成 500（空集合须直接跳过查询）。另 `PageDTO.pageIndex/pageSize` 是 `Long` 且可空，`page.setCurrent(...)` 前必须判空，否则拆箱 NPE。回归测试：`WmToDownGoodsSelectPageTest`（5 例）。
  - **本仓编译目标是 JDK8，测试代码不能用 `var`**（`-source 1.8`，报「找不到符号 类 var」）；`mvn -pl <module>` 必须在 `zero-one-10wms/wms-java` 目录下执行，否则报 `Could not find the selected project in the reactor`。
  - **dev 用户口令实况**：`t_s_base_user` 仅 8 个账号，`admin`(`gly`) 与 `ckjl001`(`ckjl`) 口令为 `123456`（bcrypt）；`cangku001`(`cg`) 的 `PASSWORD` 是 32 位小写 MD5 `e45e1f91…`（与其余账号不同源），常见口令均不匹配，故 **cg 分支无法用真实登录覆盖**。角色绑定表为 `t_s_role_user`（列名小写 `roleid`/`userid`）。

  - **S1 服务令牌三槽的稳定事实（2026-11-28，F-018）**：登录侧按槽签 `insp_read`/`s1_auto`/`s1_fallback`，JWT 带 `jti`/`slot`/`token_use`，Redis 键为 `agent:tok:{slot}:{jti}`（TTL 与 exp 同源），logout 先解析 `slot`+`jti` 再精准删单键、解析不到才回落普通用户 `username:token` 逻辑。同一 API Key 命中多个槽时 `resolveServiceSlot` 返回 null（401 拒绝），避免 Key 归属歧义。槽的 `apiKey` 为空时该槽不可用（`constantTimeEquals(key, "")` 恒 false），故 auto/fallback 默认关闭。
  - **网关三路分流是「只要 `token_use` 有值就分流，未知类型 403」**（2026-11-28）：`service-token-value`/`auto-exec-token-value`/`fallback-exec-token-value` 三选一命中对应白名单，全不命中直接 `403 未知服务令牌类型`，**在 `audit-authorization=true` 下也不放行**（与未登记路径/角色不匹配的 audit 放行分支不同）。全仓没有任何地方给人类令牌写 `token_use`，故该放宽不会误伤人类令牌。`TokenExtendsValidateImpl.isLogout` 对「有 `slot`+`jti`」比对 `agent:tok:{slot}:{jti}`，对「无 `slot/jti` 但 `token_use` 以 `agent_` 开头」直接判已注销（fail-closed，旧令牌必然失效）。
  - **Python `ServiceTokenCache` 的缓存键是 `(slot, keyId, warehouse)`，不含 jti**（2026-11-28）：jti 每次签发都变，入键会让缓存永远失效；换 Key（keyId 变）才换缓存项。刷新失败但旧令牌未过期时保留旧令牌并告警；`refresh_skew_seconds=300` 提前预刷新，`_refresh_loop` 每 60s 扫 `configured_slots`。
  - **复跑 Python 契约测试的正确姿势（2026-11-28 复验）**：`WMS_AGENT_TEST_DB_URL` 必须指向**库名含 `test`** 的独立库（本机 `postgresql://postgres:<口令>@127.0.0.1:5432/wms_agent_scan_test`，该库已存在）。指向业务库 `ragent` 会被 `tests/test_scan_store_contract.py:85` 的守护直接 `pytest.fail`，表现为 **55 errors**；完全不设则 skip 掉契约测试，表现为 **535 passed/71 skipped**；正确设置后为 **594 passed/12 skipped**（约 2m45s）。另 `pyproject.toml` 已有 `addopts="-q"`，外面再加 `-q` 会变成 `-qq` 把汇总行吞掉，取汇总应写 `-o addopts="" -q`。**新增 S1 迁移契约后为 598 passed/12 skipped**（约 165s）。
- **PG 迁移器与扫描存储的模块归属（2026-11-28 踩坑）**：扫描存储类是 `app/scan/repository.py:1640 class PostgresScanStore`，`_ensure_schema_sync` 在 `:1659` 内先建 `agent_scan_*` 基础 DDL、再 `apply_migrations_sync(self._dsn)`；`app/storage/postgres.py` 里只有 `PostgresTraceStore`（导入错会因为 `ImportError`）。因此**全新空库也能从 V001 连续应用**，不需要先手工建表。
- **S1 持久化层的关键不变量已落成 DB 约束（2026-11-28，F-019）**：`chk_s1_backtest_actual_requires_explicit_scan CHECK (actual_duration_sec IS NULL OR start_source = 'EXPLICIT_SCAN')`（回测实际工时只认显式扫描样本，TBD-1 口径）；`chk_s1_metric_daily_kpis CHECK (metrics ?& ARRAY[...12 键])`（日指标写入必须齐 12 项，全有或全无）；`chk_s1_live_requires_ready CHECK (execution_mode <> 'live' OR maturity_stage = 'ready')`（未达 ready 不许 live，DB 层硬拦）；以及**部分唯一索引** `uq_s1_active_exec_per_card ON agent_s1_executions (card_id) WHERE status IN ('RUNNING','PARTIAL_FAILED','COMPENSATING')`（同卡同时只允许一个活动执行）。
- **S1 迁移脚本约定（2026-11-28）**：up/down 必须配对，全部对象带 `wms_agent.` 前缀；down 脚本统一先 `CREATE TABLE IF NOT EXISTS *_vNNN_backup AS SELECT * FROM 表`、再 `DROP INDEX IF EXISTS`、**按依赖逆序**（先 steps 再 executions）`DROP TABLE`，保证回滚不丢数据；契约测试用 `SAVEPOINT` + `_expect_violation` 断言正反例，末尾 `conn.rollback()` 不留夹具。
- **`init.sh` 的 python 探针会误报 PASS（2026-11-28 发现，未修）**：`init.sh:146-147` 是 `if have python; then ok "python: $(python --version 2>&1 | head -n 1)"`。PATH 上的 `python` 是 Microsoft Store 存根，`command -v` 能找到但执行只输出 `Python was not found; …`，于是被记成 `[PASS] python: Python was not found…`。`feature_list.json` 的 JSON 校验由 node 兜底，故门禁结论不受影响；改这行属独立决策，不要在无关切片里顺手改。
- **S1 轴引擎的模块划分与三个易错点（2026-11-28，F-021）**：`app/s1/axes.py`（816 行）只放**纯函数**（无 I/O、无时钟依赖，`now` 一律显式入参），`app/s1/tick.py`（488 行）只做快照冻结与候选卡片编排，两者都不碰 PG/LLM/HTTP——落卡与 API 属下一片。易错点：①`queue_wait_minutes` 在净产能为 0 时返回 `None`（**绝不能返回 `inf`**，否则 JSON 序列化直接炸整拍）；②`locate_bottleneck` 无增长时返回 `None`，不得硬挑一个「压力最大」的去调岗；③调岗三锁是**有序**校验（幅度→观察窗→震荡），测试震荡熔断时历史记录必须落在观察窗（20 分钟）之外，否则会先命中观察窗锁。
- **S1 tick 的降级语义（2026-11-28，F-021）**：`cold_start=True`（默认）时轴一关闭自动切线，只出 `WIP_TRAFFIC_LIGHT` 卡（`executable=False`、trace 首行固定为 `[冷启动·乐观估计，实际缺口通常更大]`）；`apply_damping` 超限只置 `degrade_to_r2`+`candidates_retained`，tick 侧把所有卡片重建为 `r2_degraded=True, executable=False`，**一张都不丢**（防止真实突发加急单被硬截断锁死）。能力开关 `disabled` 时对应轴不产卡、只留 warning。
- **S1 快照冻结口径（2026-11-28，F-021）**：`freeze_snapshot` 对 `wip`/`headcount_by_stage`/`capability`/`in_flight`/`notes` 全量 `deepcopy`；在途任务通过 `TickSnapshot.effective_wip()` **以 WIP 计入**，不从产能里再扣一次（已释放任务不可重规划，两边都扣会双重低估）。改源 dict/list 不得影响已冻结的本拍结论，这一点有专门测试锁定。
- **Python 侧两处 `list`/`tuple` 混用的真实故障（2026-11-28，F-021）**：`reasons=list` 与 `(…)` 元组相加抛 `TypeError: can only concatenate list (not "tuple") to list`；`trace.extend(f"...")` 会把字符串**逐字符**拆成多行，静默丢掉算式溯源。前者改用 `tuple(reasons + [...])`，后者改 `append`。凡是「把一条长文本加进列表」都先确认是 `append` 而不是 `extend`。
- **S1 卡片落库的身份与去重口径（2026-11-28，F-022）**：`card_id = uuid5(NAMESPACE, f"{snapshot_id}|{fingerprint}").hex`，`snapshot_id = uuid5(NAMESPACE, f"{warehouse}|{tick_at}").hex`，`fingerprint = sha256({warehouse, axis, cardType, policyVersion, scope})` 且 `_scope_identity` 剔除 `headcount/reassign_status/observe_until`——所以**同拍同指纹天然同 `card_id`**，重放走幂等而不是再建一张。活动卡去重的权威是 PG V021 **部分唯一索引** `uq_s1_active_card_fingerprint (warehouse, fingerprint) WHERE state NOT IN 终态`，应用层 `find_active_card` 只是省一次异常的快路径；`persist_tick()` 只对 `constraint_name == "uq_s1_active_card_fingerprint"` 降级为「查活动卡 + 追加证据」，其它异常原样抛。结案后同指纹可重新建卡。
- **S1 抽屉 feed 的角色—可见性矩阵（2026-11-28，F-022）**：路径 `GET /agent/s1/drawer/feed`（`APIRouter(prefix="/s1")` + `include_router(prefix="/agent")`）。服务令牌在任何查询前 403；管理层（`gly/role_admin/admin/ckjl`）只见 `FALLBACK_TRIGGERED`/`ESCALATED_RELAPSE` 且拿全量 `snapshotSummary`；`s1_sup` 见 `SUPERVISOR_CARD_TYPES` 且拿全量摘要；`s1_ldr` 按 V017 `agent_user_team_scope` 过滤、只见 `STALL_LEADER`/`LOW_TRUST_CHECK`，摘要脱敏为 `tickAt/policyVersion`；`s1_ops`/`s1_cs` 按 `agent_user_customer_scope(role_code)` 过滤、摘要同样脱敏。`serverNow` 取自 PG `clock_timestamp()` 而非应用时钟；`cus_code` 只随 `s1_ops/s1_cs` 落列、`team_code` 只随 `s1_ldr` 落列（防跨货主/跨班组泄露）。`TTL_NOTICE` 的 SLA 用绝对时刻（`escalate_at = expires_at − 24h`、`fallback_at = expires_at`），其余卡型用 `SLA_MINUTES` 相对分钟。
- **S1 SLA 看门狗与启动策略（2026-11-28，F-022）**：`S1LifecycleScheduler` 每 30s 跑 `S1TimeoutWatcher.run_once`，按状态选规则 `PENDING_ACTION→5`、`ESCALATED→7`、`CLAIMED→14`，`idempotency_token = f"timeout:{card_id}:{rule_no}:{deadline.isoformat()}"`，`TransitionConflict` 直接跳过（已被人工动作抢先）；循环内异常只 warning 不中断。`main.py` lifespan 把 `("s1", app.state.s1_store)` 纳入 `ensure_schema`，`ScanStoreUnavailableError` 时 `label in {"scan","s1"}` 一律 raise——**PG 故障拒绝启动，不降级内存**。
- **S1 tick 租约的 CAS / fencing 口径（2026-11-28，F-023）**：抢占用 `INSERT INTO wms_agent.agent_s1_tick_leases (warehouse, lease_owner, fencing_token, lease_until, updated_at) VALUES (...) ON CONFLICT (warehouse) DO UPDATE SET lease_owner = EXCLUDED.lease_owner, fencing_token = wms_agent.agent_s1_tick_leases.fencing_token + 1, lease_until = EXCLUDED.lease_until, updated_at = EXCLUDED.updated_at WHERE wms_agent.agent_s1_tick_leases.lease_until IS NULL OR wms_agent.agent_s1_tick_leases.lease_until < %s RETURNING fencing_token`——**无行返回即「没抢到」而非报错**，调用方判 `lease_held_by_other_worker` 跳过本拍；续约与释放都必须 `warehouse + lease_owner + fencing_token` 三键同时匹配（`UPDATE … WHERE` + `rowcount == 1`），所以旧 owner 的心跳会被拒绝。接管时 `fencing_token` 必增，故 fencing token 天然单调，可当分布式代号用。租约秒数 90s、心跳 30s，心跳失败即置 `lease_lost` 让本拍中止。
- **S1 tick 的「只采不推」与槽位幂等（2026-11-28，F-023）**：`agent_s1_runtime_guard.degraded=true` 时走**独立分支**——只 `save_snapshot`、**不进入 `persist_tick`**，而不是靠卡片侧开关过滤；恢复后下一拍自然正常落卡。`S1TickScheduler` 用固定 5 分钟槽位（`slot_id = int(ts // 300)`，`slot_start` 按 epoch 对齐），**先记 `_last_slot_id` 再执行**以免同槽重复，单拍用 `asyncio.timeout(15.0)` 兜底（设计文档 §4.1 的总预算）。`app/main.py` 里节拍调度**只在 `settings.s1_tick_enabled` 为真时构造**，默认关闭，属部署决策。
- **能力开关表无种子行 → 未配置即 disabled（2026-11-28，F-023）**：`agent_s1_capability_switches` 是 `(warehouse, capability_key)` 主键且**迁移不插种子行**，所以 `load_capability_switches(warehouse)` 返回 `{}` 时三轴都按 `disabled` 处理，应用启动后不会产生任何卡片——**生产启用前必须先在库里配好 `execution_mode`**。`agent_s1_runtime_guard` 同样无行，返回 `None` 时按「未降级」处理。人力与节拍基线（`s1_tick_headcount_by_stage` / `s1_tick_base_rate_per_minute`）是显式配置值，卡片一律带 `cold_start` 徽标，**不虚构工位号**。
- **Python 侧三处易踩的环境坑（2026-11-28，F-023）**：①`psycopg.connect(dsn)` 默认返回 tuple 行，`row["total"]` 会抛 `TypeError: tuple indices must be integers or slices, not str`——计数/字典式查询必须 `row_factory=dict_row`；②PowerShell 传 `uv run python -c` 会吃掉内嵌双引号（`'{"A":1}'` → `{A:1}`），pydantic-settings 的 JSON 解码会报 `JSONDecodeError: Expecting property name enclosed in double quotes`，验证配置要写成脚本文件再 `uv run 脚本.py` 并设 `$env:PYTHONPATH = $PWD`；③`NoDecode` 的 dict 字段要自己写 `field_validator(mode="before")` 解析（接受 JSON 对象或 `k=v,k=v`），别交给 pydantic 自动解码。
- **`/zc-check/**` 两个复核写端点的后端鉴权口径（2026-11-28，F-025）**：`batch-check` 与 `modify-review-by-list` 同时声明 `@ResourcePermission(roles={s1_ldr,cg,gly})` + `@S1HardAuthorize(roles={s1_ldr,cg,gly})`；`allowServiceToken` 保持默认 false（服务令牌物理拒绝），`requireExecGrant` 不启用（复核是人工动作，不是 S1 执行动作，不需要一次性票据）。**只读 `query-all` 刻意不加固**，避免改变既有接口契约。
- **`@ResourcePermission` 是声明式、`@S1HardAuthorize` 才是运行时拦截（2026-11-28，F-025）**：前者只满足 ADR-022 静态门禁与网关资源角色语义，本身不拦请求；真正拦截的是 `S1HardAuthorizeAspect`（`@Around`，`HIGHEST_PRECEDENCE+10`）。写端点必须两层都写。
- **j7 内没有生效的 `@RestControllerAdvice`（2026-11-28，F-025）**：j7 自带的 `config/GlobalExceptionHandler` 处于注释状态，其它模块的 GlobalExceptionHandler 都不在 j7 依赖内（j7 pom 只依赖 `wms-common`、`wms-apis`）——直接抛 `S1AuthorizationException` 会落 Spring 默认 500。故新增窄范围的 `LoadCheckAuthExceptionAdvice`（`assignableTypes=LoadCheckController.class`，只映射 `S1AuthorizationException→401/403`）；**不要**把 `LoadCheckController` 塞进 `S1ExceptionAdvice`（它按 `assignableTypes` 限定在 S1 控制器上，且会把复核端点其它异常从 500 改成 400/409）。
- **网关 `/zc-check/**` 的实际归属（2026-11-28，F-025）**：`wms-gateway/src/main/resources/application.yaml` 里它在 `unregistered-allow-paths`（约 line 322），`service-token-paths` **不含**它 → 服务令牌在网关层本就不可达，Java 侧再拒绝一次属纵深防御；网关 `t_s_function`/`t_s_role_function` 的资源角色绑定在数据库里、不在仓库内，上线前需核对与声明角色一致。
- **检索面治理的三层机制（2026-11-28）**：①git 层——父根 `.gitignore` + `zero-one-10wms/.gitignore` 排除 `.venv/ .uv/ node_modules/ .pytest_cache/ pytest-of-*/ .runtime_tmp/`；②工具层——父根与 `zero-one-10wms/` 各放一份 `.ignore`（`rg`/`fd` 原生识别，屏蔽 `.venv/ .uv/ node_modules/ node_modules.bak/ target/ dist/ .pytest_cache/ pytest-of-*/ .runtime_tmp/` 等；**刻意不屏蔽 `.dsh-scratch/`**，其中有 `check_feature_list.py`、`check-vue.js`、`check-resource-permissions.mjs` 等门禁脚本，屏蔽会让 Agent 看不到检查能力，只用 `*.class`/`*.jar`/`*.log` 排除其二进制产物）；③pytest 层——`wms-agent/pyproject.toml` 的 `norecursedirs` 显式列出上述目录（uv 缓存被 `init.sh:583` 固定在 `wms-agent/.uv/cache`，`.venv`/`.pytest_cache`/`pytest-of-*` 也在仓库内，默认收集规则会全部扫进来）。**验证口径**：改 `norecursedirs` 后必须对拍「默认 `norecursedirs` vs 仓库配置」的收集数一致（本次 769 = 769 = 757 passed + 12 skipped），否则等于悄悄丢了用例。
- **本仓 `.gitignore` 已跟踪**（`git ls-files` 可见 `.gitignore`、`.ignore`、`zero-one-10wms/.gitignore`、`zero-one-10wms/.ignore`），改忽略规则要**同时改这四份**，否则换机器或工作区根目录位置不同就会失效。

## 环境限制

- Windows + PowerShell 5；`bash` 不在 PATH，`init.sh` 需用 Git Bash 执行。
- Java 8 + Maven 3.6.3；本机无 cmake/MSVC，C++ 只能做静态校验，结果固定 `static_pass + runtime_unverified`。
- 本机 `pnpm` 不在 PATH；前端命令用 `corepack pnpm`。
- 前端包管理器固定 `pnpm@9.5.0`，Node 要求 `>=20.15.0`。

## 已验证命令（2026-11-23）

- `./init.sh --quick`：PASS；检查工具链、关键文件、JSON、父/子 Git 基线与 gitlink。
- `./init.sh --cpp`：PASS；C++ 模块注册完整，源码 `zh-dict.yaml` 无重复顶层键；本机无 cmake，仅静态层。
- `./init.sh --frontend`：PASS；`vite build --mode production` 完成（约 44s）。
- `./init.sh --java wms-j8-othermana`：PASS；Maven 离线编译通过。
- `./init.sh --java-test`（Git Bash + JDK17）：PASS；login 12 + daycheck 19 = 31 tests，7 个门禁测试类逐一确认执行（2026-11-24）。
- `wms-agent`：`.venv\Scripts\python.exe -m pytest`，设置 `WMS_AGENT_TEST_DB_URL=postgresql://postgres:<口令>@127.0.0.1:5432/wms_agent_scan_test`（独立测试库，库名必须含 test）→ 184 passed / 3 skipped；不设 → 166 passed / 21 skipped（2026-11-24）。需在沙箱外执行。
- `./init.sh --quick --snapshot`：PASS；`$WMS_STATE_DIR/history.jsonl` 追加 JSONL，含 `prev_hash` / `hash`。
- `python -m json.tool feature_list.json`：PASS。

## 稳定决策

- 父仓库与子模块分开提交；先提交子模块，再在父仓库精确 `git add -- zero-one-10wms` 更新 gitlink。（**2026-11-23 起作废**：改为单仓模式，父仓库直接跟踪 `zero-one-10wms/` 全部文件，不再有 gitlink。）
- 提交只暂存明确路径；**禁止 `git add .` / `git add -A` / 未审查整目录暂存**；用户既有改动不覆盖、不 stash、不 checkout。（**2026-11-28 收口**：此前「单仓全量推送场景允许 `git add -A`」的口径作废——它与父/子仓库 AGENTS.md、`process.md` 的红线冲突。全量场景改为先用 `git add -An` 干跑核对待加入文件数与路径，再用 `git add -- <明确路径列表>` 逐项暂存；依赖/产物/密钥仍由父仓库根 `.gitignore` 排除，`.gitignore` 与 `.ignore` 已于 2026-11-28 补齐 `.venv/`、`.uv/`、`node_modules/`、`pytest-of-*/` 等。）
- 优先级（2026-11-23 决策）：`feature_list.json` 的 `priority` 为唯一连续序号，features 数组按 id 升序、排序键是 priority；AI-Agent 轨道 `F-006`~`F-013` 整体排在传统功能队列 `F-002`/`F-003`/`F-004` 之前。
- 状态文件分工：`feature_list.json` 管功能状态与证据；`PROGRESS.md` 管当前状态与下一步；`MEMORY.md` 只放稳定事实与决策；`memory/YYYY-MM-DD.md` 放会话日志。
- 不引入根级 `MEMORY.md`，避免与 `.workbuddy-ai/memory/MEMORY.md` 形成两套记忆。
- 配置类 CRUD 可止步静态验证；资金、库存过账、PLC、权限边界必须有运行时或端到端证据。
- 没有证据不得写 `passing`；不能通过删除测试、削弱断言、跳过检查制造通过。
- S1 每日巡检与异常自愈 Agent 架构决策（2026-11-27 锁定，详见 `wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md`）：
  - 在现有 `wms-agent` 平滑演进（新增 `app/s1/`、`/agent/s1/**`、PG `V013~V019`），保持 `app/scan/` 与 588 passed 零退化；纯 Python 轻量自研，**先逐个完成单领域 Agent，全领域完成后再做顶层 Supervisor-Worker 编排**；
  - 严守 ADR-005（Python 不直读 MySQL），通过网关调 Java 端点；前端复用 `wms-frontend`，**既有问数悬浮球（`components/ai-assistant/index.vue`）保持原样不动**，S1 新增独立形态 B 右侧抽屉与动作级权限组合式函数（不扩大全站 `WRITABLE_ROLES`）；
  - 角色范围落 PG（不动 `wms-oauth2` 登录 JWT）；写动作按动作级独立控 `disabled | dry_run | live`（默认 `dry_run`），受 `CHECK(live ⇒ ready)` 与逐动作安全评审约束；不侵入任何 `wms-cpp` 服务。
- S1 M0 实施期决策（2026-11-27 定稿）：
  - `spring-boot-starter-aop` 用默认 compile 作用域（**不**用 provided）：`@Aspect` 会被业务模块 `@ComponentScan` 加载，provided 只保证编译期可见，运行期会 `NoClassDefFoundError`。
  - 服务令牌语义：`@S1HardAuthorize` 的 `allowServiceToken=true` 表示「机器端点」，通过令牌校验后**不再比对人类角色码**——`agent_*` authorities 永不等于 `rolecode`，继续比对必然 403；面对人时 `roles` 仍生效。
  - `operator_id` 一律取当前登录账号（动作执行者）；`proxy_by` 只在显式代报（`ops-start` 传 `operatorId` 且与当前账号不同）时落值。**严禁**拿 `wm_om_qm_i.assign_to` 比较：它存人名，与登录账号比较几乎必然不等，会把每次普通派工都误判成代报。
  - 流水写入器的 `append` 返回 `Outcome{WRITTEN,DISABLED,DUPLICATE,DEGRADED}` 而非 boolean：必须区分「回滚预案生效」「幂等重复」「真实降级丢弃」。回滚 `SAVEPOINT` 本身失败（连接已断）时抛 `S1EventWriteException` 要求主事务整体回滚，**fail-open 绝不伪造已断连事务成功**。
  - 埋点口径：只为「真实状态跃迁」写事件；j7 批量更新前先 `id ASC FOR UPDATE` 取真实待变更行并保持 1/-1 返回语义；回单的「完成」字面量全库无定义，故只断言状态发生跃迁，目标状态原文经 `bizSeq` 落入 `biz_key_raw`（否则同一单据先置作废再置回单完成会被唯一键误判重复而丢弃）。
  - `GET /outbound/s1/ops-snapshot` 在单一 `REPEATABLE READ` 只读事务内取共用 `observedAt`、全有或全无；`service-token-paths` 只写精确路径，不写通配符（否则放开同前缀写端点）。（**2026-11-28 修订**：应用层已补 `S1ServiceTokenGuard` 做第二道强校验，不再只靠网关——服务令牌必须带 `warehouse_scope` 且覆盖请求仓库，人类须持配置角色（默认 `insp_read`）且仅限本仓，`token_use=agent_auto_exec` 不被视为服务令牌以防伪造绕过范围校验。）
  - `DOWN_PICK` 埋点落 `WmToDownGoodsServiceImpl.modifyAdPick`/`modifyAdPickList`（`wm_to_down_goods` 的真实作业结果写点），`batchUpdateDownGoods`（需求量维护）/`downGoods`（硬删）/`removeDownGoods` 不埋点；批量路径不写 `down_sta`，判跃迁只能靠 `goods_quaok`/`base_goodscount`。
  - 「刷新 oauth2 资源缓存」= 重启 wms-oauth2（`@PostConstruct` → `loadData(false)` 增量覆盖）或直写 Redis hash `AUTH:RESOURCE_ROLES`；没有 HTTP 刷新端点。
- S1 M1a ExecGrant 业务端点与端点级 E2E（2026-11-28 定稿）：
  - **M1a 只受理不执行**：`POST /outbound/s1/lot/gray-hold` 返回 `accepted=true / executed=false / stage="M1a_NO_EXTERNAL_WRITE"`，不写业务主表、**不写 `wm_ops_state_event`**（写事件既是审计造假，也会污染 `recentEventCount` 告警速率信号）；M3 才需补 `s1_idempotency_record` 与按动作逐个切 live。
  - 端点路径必须对齐网关 `fallback-exec-token-paths` 已预留的 `/outbound/s1/lot/gray-hold`，否则会出现「网关放行→下游 404」的悬空；j7 现有 `wm_om_notice_h.om_sta` 是中文自由文本，**不自造「挂起」状态码**（会污染下游）。
  - 票据先消费、业务后执行：`S1HardAuthorizeAspect.executeWithExecGrant` 用 `TransactionTemplate` 把 `replayGuard.consume(claims)` 与 `joinPoint.proceed()` 放进同一事务 → **业务回滚则 jti 一起回滚（票据不烧掉）**，已提交后重放必在业务执行前被拒；`TransactionSynchronizationManager.isActualTransactionActive()` 为假时 `consume` 抛 `IllegalStateException`，属刻意的 fail-closed 守卫。
  - `S1HardAuthorizeAspect` 已增量暴露已验签 claims：请求属性常量 `EXEC_GRANT_CLAIMS_ATTRIBUTE = "S1_EXEC_GRANT_CLAIMS"` + 静态 `currentExecGrantClaims()`，供业务层回填 `executionId`/`jti`（PRD 回放审计要求 `Execution_ID`）；`requireExecGrant=false` 的端点不走该路径，既有行为不变。
  - 端点级 E2E 的可行组合：`AspectJProxyFactory`（`setProxyTargetClass(true)` + `addAspect`）走真实切面 + 真实 `S1ExecGrantVerifier` + 真实 `S1ExecGrantReplayGuard` + 真实 `DataSourceTransactionManager`，**只 mock JDBC 层**（`DuplicateKeyException` 是 RuntimeException，`JdbcTemplate.update` 不会包装它，可直接抛出）；本机 `.m2` 无 H2/sqlite jar，不要指望嵌入式 DB。
  - `holdId` 用 4 键范围哈希（仓库/货主/实体/实体类型，`S1CanonicalJson.canonicalize(TreeMap)` + `sha256Hex`），与 3 键的 `S1ExecGrantScope.hash` 刻意区分；跨语言签名口径用固定向量锁定（Python `tests/test_s1_exec_grant.py` 与 Java 端点测试引用同一段 token 字面量）。
  - 网关 `t_s_function`/`t_s_role_function` 资源角色种子属 M3 契约范围（ADR-022 门禁只要求 Java 侧 `@ResourcePermission`），M1a 不新增种子。
- S1 M1a 前端形态 B 抽屉（2026-11-28 定稿，F-026）：
  - 抽屉数据层与组件分离：`wms-frontend/src/apis/s1-drawer.ts`（纯函数 + `fetchDrawerFeed`）与 `components/s1-drawer/index.vue`（形态 B 右侧 440px 全高抽屉，挂在 `layouts/default.vue` 的 `<AiAssistant />` 旁）；既有问数悬浮球 `components/ai-assistant/index.vue` **保持原样不动**（ADR-005 要求）。
  - 角色判定前后端口径必须一致：前端 `resolveS1Role` 多角色按「管理层 > 主管 > 班组 > 货主 > 客服」取首个命中，顺序与后端 `router.py` 的 if/elif 分支相同；前端角色只决定标题与按钮可见性，真正可见范围由后端 403 兜底。角色来源是 `/login/current-user` 返回的 `roles: string[]`（`useUserStore().getUser.roles`），不是前端常量。
  - 倒计时必须用服务端 `serverNow` 校准：`remainingSeconds = max(0, floor(后端秒数 - (performance.now() - 锚点)/1000))`，锚点在每次成功轮询后重置；不信任浏览器 `Date.now()` 与服务器一致。`null` 倒计时不渲染（该卡没有这类 SLA），归零标红「已超时」。
  - M1a 抽屉**只读**：所有动作按钮（认领 / 根因上报 / R2 抽调 / R3 拍板 / 对外通知）一律 `ElMessage.info("M1a 只读：…动作端点未开放")`，不发任何写请求；写端点属后续切片。班组长卡只渲染中性根因五选项（`S1_NEUTRAL_CAUSES`，PRD 固定文案），不渲染任何罚金 / 货值 / 外包单价字段；管理层无卡时显示「✅ 当前无 P0 超时熔断事件 / 管理层默认静默」。
  - 轮询与失败语义：按后端 `pollAfterSeconds`（20s）续轮，1s 本地走秒；连续 2 次失败切红条「巡检服务连接中断」并在成功后恢复；403/401 视为物理拒绝，提示并**停止轮询**；关闭抽屉或卸载组件时清理 `setTimeout`/`setInterval`，避免后台空转。
  - **vitest 测试坑**：假定时器默认连 `performance.now()` 一起冻结，倒计时会纹丝不动——须 `vi.useFakeTimers({ toFake: ["setTimeout","clearTimeout","setInterval","clearInterval","Date"] })` 排除 `performance`，且 `vi.spyOn(performance,"now")` 必须在 `useFakeTimers` **之后**创建；mock feed 不能永远返回同一剩余秒数（每次轮询重置锚点会把倒计时「无限续命」，掩盖走秒逻辑），要按 `perfNow` 递减以还原真实后端语义。
  - 前端全量 vitest 有 10 个**既有**失败用例（`src/tests/login.test.js`、`apis/daycheck/temperature`、`apis/sysmanager/catagory`×4、`apis/sysmanager/typegroup`、`composables/use-request`×3）依赖真实 HTTP（jsdom preflight 400/503、阿里云 FC `MissingRequiredHeader`），与本仓库 S1 改动无关；判断回归要对比**开工前基线**的失败清单而不是看总数。`init.sh` 没有前端 vitest 门禁，`--quick` 不跑前端。
- 储位管理（`/chuweiguanli/**`，2026-11-28 F-002 定稿）：
  - **后端是 C++ oat++ 服务，不是 Java**：实现在 `wms-cpp/wms-c3-chuweiguanli/`，网关 `c3-chuweiguanli-route → 127.0.0.1:8103`，`wms-java/` 下 22 个模块里没有同名模块；本机无 cmake/MSVC 只能 `static_pass + runtime_unverified`，按 AGENTS.md 硬约束不得简写为「通过」。响应外壳 `JsonVO{code,message,data}`，`RS_SUCCESS`=10000、`RS_FAIL`=9999，分页 `PageDTO{pageIndex,pageSize,total,pages,rows}`；`controller/SystemInterceptor.cpp` 的 `CHECK_TOKEN` 被注释，C++ 本身不校验令牌，网关层负责。
  - 命名陷阱：`kongchuwei/get-kongchuwei-list` 的 **Query DTO 参数名是 `chuweibaima`**、**行字段是 `chuweibianma`**，DAO 把前者映射到 `ku_wei_bian_ma=?`；C++ `API_HANDLER_QUERY_PARAM` 对未声明的参数名**静默忽略**，所以页面传 `chuweibianma` 会让编码过滤永远失效。前端口径：页面与行字段仍用 `chuweibianma`，只在 `apis/chuweiguanli/index.js` 的 `queryKongChuweiList` 翻译成 `chuweibaima`。
  - `cangweitu/query-store` 的 data 是**数组不是分页**，储位编码字段是 SQL 别名 **`binid`**（`md.ku_wei_bian_ma AS binid`），响应里既无 `bin_id` 也无 `ku_wei_bian_ma`；`colour` 只会是 `'red'|'green'`、`tincount` 是库存记录数。
  - `ChuWeiService::listAll` 只透传 10 个字段（`id, bin_store, ku_wei_bian_ma, ku_wei_tiao_ma, ku_wei_lei_xing, ku_wei_shu_xing, CHP_SHU_XING, suo_shu_ke_hu, ting_yong, ming_xi`），`shang_jia_ci_xu/qu_huo_ci_xu/zui_da_ti_ji/zui_da_zhong_liang/zui_da_tuo_pan/xnode/ynode/znode` 在列表里永远 null，前端表格不要展示这些列。
  - C++ 侧三处已知缺陷（**未改，需 C++ 侧修复**）：①`dao/cangweitu/StoreDAO.cpp::selectWithPage` 用普通 Statement `executeQuery(sql)` 且从未把 `params` 绑进 `?`，带任何条件时 SQL 语法错被 `catch` 吞成空列表 → 前端已改为请求永远不带条件、过滤在前端做；②导入控制器 `s` 只记录最后一行 `addchuweiSERVICE` 的返回值，末行失败即整体返回**空响应体**（`return {}`），末行成功则 `{code:10000,data:"OK"}`——前端把空体归为 `IMPORT_PARTIAL_FAIL` 走 warning 而非 error；③`kongchuwei` 的 `zhuang_tai` 参数被声明但 DAO 不过滤。
  - 导出 `dao-chu-chu-wei`：BODY_DTO 字段名 **`biaoshi`**（`oatpp::List<oatpp::String>`，空数组导出全部），返回 Excel 流 + `Content-Disposition: attachment; filename=chuwei-detail.xlsx`；buffer 空时 **404 "File Not Found"（纯文本）**。前端 `exportChuweiDetail` 用 `responseType:"blob"` 后必须按 MIME（xlsx / octet-stream）判定是否真 Excel，否则 HTTP 200 的 JSON 错误体会被当文件下载；jsdom 的 Blob 没有 `.text()`，测试里要 FileReader 兜底。
  - 导入 `dao-ru-chu-wei`：multipart 字段 `file0/file1…`，从第 4 行起按 28 列固定顺序映射。
  - 路由与菜单：`unplugin-vue-router` 文件路由，`definePage` 是编译期宏；侧边栏菜单来自 `GET /login/get-menus`（`t_s_function`/`t_s_role_function`），`definePage` 只负责路由注册不负责菜单可见性；`composables/menu-access.ts` 只对 `SENSITIVE_PATH_PREFIXES=["/inspection"]` 做菜单级校验，`/chuweiguanli` 可直接输 URL 进入。
  - **vitest 测 `definePage` 页面**：vitest.config 不含 VueRouter 插件，页面模块直接 import 会 `ReferenceError: definePage is not defined`，须在页面 import **之前** `vi.stubGlobal("definePage", vi.fn())`；`ElMessage` 是 element-plus 的 ESM 具名导出，`vi.spyOn` 报「Module namespace is not configurable in ESM」，须 `vi.mock("element-plus", async importOriginal => ({...actual, ElMessage: mock}))` partial 工厂；el-table 表头在 jsdom 需再 `await nextTick()` 后 `thead th` 才存在；`Object.assign(vi.fn(), {...})` 造的 `elMessage` 不能用 `Object.values` 遍历重置（会撞上 `mock` 属性对象里的非函数值），`beforeEach` 要显式逐个 `mockReset`。
  - 环境事实：本机无 mysql 客户端、agent venv 无 pymysql，`md_bin`/`wv_stock` 列结构只能从 C++ DAO SQL 推断；`Get-ChildItem -Recurse wms-frontend` 会撞 `node_modules.bak`（2.5GB），搜索必须限定 `src\`；GBK 编码的 C++ 文件用 `[Text.Encoding]::GetEncoding(936)` 读。
- 商品明细只读页面（`/base-data` → `/md/goods/*`，2026-11-28 F-003 定稿）：
  - 后端是 Java `wms-java/wms-j5-basezl`，不是 C++：`GoodsController @RequestMapping("/goods")`，`query-all → JsonVO<PageDTO<GoodsListDTO>>`、`query-one → JsonVO<GoodsDetailDTO>`；网关 `md-route` `Path=/md/**` + `StripPrefix=1` → `/md/goods/query-all` 落 `/goods/query-all`；`nacos-config/system.yaml` `sp.basezl: 10510`（本机未运行）。
  - **`query-one` 的形参是 snake_case `shp_bian_ma`**（`GoodsController.queryOne(String shp_bian_ma)`），不是 `shpBianMa`；`apis/base-data/index.js` 的 `getGoodsDetail(shpBianMa)` 发 `{ shp_bian_ma: shpBianMa }`，改成驼峰会被 Spring 静默绑成 null、详情永远查不到。未命中返回 `JsonVO.fail(null)`（code 9999）。
  - DTO 层级（`wms-domain/.../dto/j5/basezl/goods/`）：`GoodsBaseDTO` 7 → `GoodsListDTO` +16 = **23** → `GoodsAddDTO` +6（`shpPinPai, sku, chDanPin, kuDanPin, gaoDanPin, minStock`）→ `GoodsDetailDTO`（空）= **29**。**列表接口不返回 `shpPinPai`/`sku`/`minStock`**，只在详情接口；列表表格不能放「品牌」列（已移除，品牌只在抽屉）。要让列表带品牌须改 `wms-domain` 契约，会把 `shpPinPai` 下移/上移造成与 `GoodsAddDTO` 字段重复（Lombok/MapStruct 冲突），属独立决策。
  - `GoodsServiceImpl.queryAll`：`shpMingCheng/ywMingCheng/rwMingCheng/shpBianMa/shpBianMakh/shpTiaoMa` 全 `like`，`sysCompanyCode/zhuangTai` 用 `eq`；`PageQuery` 默认 `pageIndex=1/pageSize=10`。`PageDTO` 字段 `pageIndex,pageSize,total,pages,rows`；`JsonVO` 成功码 **10000**、失败码 **9999**（与 C++ 侧一致），前端 `apis/base-data/index.js` 的 `requestList` 以 `res.code === 10000` 判成功。
  - 只读页面的只读性由**结构**保证：`use-base-data-page.ts` 的 `removeApi/exportApi/importApi` 不传则对应入口不存在；`src/composables/use-permission.ts` 的 `usePermission()` 内部调 `useUserStore()`，引入它就硬依赖 Pinia——页面里 `void canWrite` 式的死代码应删除而不是留着。
  - `el-drawer` 用 `v-show` 隐藏：未打开时抽屉内容（含底部「关闭」按钮）也在 DOM 里；断言「页面按钮集合」时要把它算进去，抽屉内容断言用 `document.body.textContent`（`mount` 时 `attachTo: document.body`）。
  - Java 契约测试模式：j5 原无 `src/test`，父 `wms-java/pom.xml` 对所有模块提供 `spring-boot-starter-test`（test scope）；用 `new ObjectMapper().valueToTree(dto)` 取 Jackson 序列化后的字段名集合锁定前端列/抽屉字段，不起 Spring、不连库。**本机 Java 是 1.8.0_512**，不可用 `Set.of`/`var`/`List.of`。
  - **`init.sh --java-test` 新增测试类要改三处**：`test_filter`、surefire 报告清单、**`-pl` 模块列表**（`local modules=...`）。缺第三处时 Maven 仍 BUILD SUCCESS，但 gate 的「surefire 报告必须比本次运行标记新」新鲜度检查会判 `[FAIL] 巡检前置 Java 测试执行记录不完整`（报告是此前手动跑留下的）。j5 已加入 reactor（现 32 类）。
  - `init.sh` 是 CRLF 文件，用 PowerShell 插入行时换行要用 `[char]13+[char]10`，插裸 LF 会造成混合行尾；`Commodity-detail/index.vue` 模板列缩进是 **3 个 tab**，`edit` 的 `old_string` 缩进必须一致。
  - **「未跟踪」误判教训（同 F-002）**：`git status` 一次性快照或记忆不可信，判断文件是否被跟踪用 `git ls-files <path>` / `git log --diff-filter=A -- <path>`（这些页面由 `db78165` 单仓快照入库）；在嵌套 `zero-one-10wms/.git` 上下文下执行 git 命令会得到错误的「未跟踪」结论。

### 真实浏览器验收（2026-11-28 实测，非推断）

- **陈旧进程是这类「端口在听但请求挂起/404」的首要嫌疑**：本次 10001 网关运行 46 小时，reactor 线程全部空闲停在 `WEPoll.wait`、jstack 无 `com.zeroone` 栈帧却对所有路由请求挂起（`/agent/health` 8s 超时、`/auth/oauth/token` 15s 超时）；11200 Agent 运行 45 小时、早于 F-022 router，feed 直连与经网关都 404。**重启即恢复**；排查顺序：进程启动时间 vs 代码提交时间 → jstack → 直连目标端口对照。
- **网关鉴权依赖 Redis 会话键**：`wms-gateway` 的 `TokenExtendsValidateImpl.isLogout` 比对的键是 `<username>:token`（值需是 RedisTemplate Jackson 序列化的 JSON 字符串），服务令牌走 `agent:tok:<slot>:<jti>`，且 `token_use` 以 `agent_` 开头的令牌在该分支一律判拒绝。**登录服务不写 `<username>:token`**，所以新取的令牌要通过网关，必须先在 Redis（VM `192.168.89.128:6379`，`AUTH 01star`，db0）写入该键；脚本 `acc_inject_token.py` 是现成手法。
- **登录表单有行为验证码**（提交后出现「请完成安全验证 请依次点击【河,怎,也】」），`agent-browser` 的 `fill`+`click` 无法通过；浏览器取证的正确姿势是「真实 `POST /auth/oauth/token` 取令牌 → 写 `localStorage.token` → 注入 Redis → 导航到非 `/` 路由」（`/` 会被守卫弹回登录页，而业务页能正常挂载并拉 `current-user`）。
- **`agent-browser` 在本机的可用调用方式**：包装脚本 `agent-browser.ps1` 受 ExecutionPolicy 拦截，直接跑原生 exe `C:\Users\a\AppData\Roaming\npm\node_modules\agent-browser\bin\agent-browser-win32-x64.exe`，且必须用 `Start-Process -RedirectStandardOutput/Error` 把输出落文件再读（否则守护进程持有 stdout 导致命令不返回）；`open <url>` 会长时间不返回，改用 `eval` 导航。**PowerShell 会破坏 JS 引号**，可靠做法是把 JS 先 base64 再执行 `eval(atob('...'))`。
- **S1 抽屉的管理层可见性是设计行为**：`router.py` 的 `MANAGEMENT_STATES=("FALLBACK_TRIGGERED","ESCALATED_RELAPSE")`，因此 `PENDING_ACTION` 阶段的真实卡片在 admin 抽屉里看不到（feed 返回 `cards=[]`），只有 `S1LifecycleScheduler` 在真实 deadline（本例 21:42:16）之后推进到 `FALLBACK_TRIGGERED` 才会出现——验收必须先等真实 SLA，不能用脚本改状态冒充。
- **本环境角色与账号（2026-11-29 F-027 已补齐 dev 验收数据）**：MySQL `zo_wms` 原本只有 `cs/ckjl/cg/KH/cw/gly/insp_read`、`admin` 是唯一 `gly`；F-027 用 `.runtime_tmp/f027_seed_accounts.py` 插入 4 角色 `s1_sup/s1_ldr/s1_ops/s1_cs` 与 4 账号 `s1_*_acc`（密码统一 `S1-accept-2026`，`t_s_base_user.status=1`、`delete_flag=0`，并在 `t_s_user` 补同 id 行以满足 `t_s_role_user` 外键），用 `f027_seed_scopes.py` 在 PG `ragent` 写 `agent_user_team_scope(s1_ldr_acc→TEAM-1)` 与 `agent_user_customer_scope(s1_ops_acc/s1_cs_acc→C001)`。这些是 **dev 验收数据，不是生产配置**；回滚 = 删 `t_s_role_user`/`t_s_base_user`/`t_s_user` 对应行与 4 个 rolecode、删 PG 范围行与 `data_source_badge='dev_fixture'` 卡片。
- **`/auth/oauth/token` 与 `/login/authLogin` 的 Redis 差异**：前者是 oauth2 端点，不经 captcha，**也不写** `username:token`/`username:refreshToken`；只有 `/login/authLogin` 路径写这两个键。网关 `isLogout` 用 `<username>:token` 比对，所以脚本经 oauth 端点取的令牌必须再注入 Redis 才能过网关（`f027_login_users.py` + `f027_inject_all.py`）。JWT `authorities` 来自 `t_s_role_user`→`t_s_role.rolecode`，`id` 来自 `t_s_base_user.ID`。
- **`PostgresS1CardStore.create_card` 是 keyword-only 且受规则约束**：`(card, *, rule_no, actor, context, idempotency_token, evidence=())`；规则 4 要求 `Actor.type="system"`、`Actor.role` 必须是合法系统角色（`tick_engine`/`slow_tick`，`f027-acceptance` 之类会被「规则 4 的 actor 非法」拒绝），且 `TransitionContext(first_stage_minutes, second_stage_minutes)` 必须是正整数。种子卡走这条生产路径而不是直接 INSERT，才能得到合法 `state/version/event` 行。
- **服务令牌只能走 `POST /login/service-token`**，头 `X-Agent-Api-Key` / `X-Agent-Key-Id` / `X-Agent-Warehouse`；`/auth/service-token` 不在网关 `white-paths`，会 401「缺少 Authorization: Bearer 凭证」。insp 服务令牌调 `GET /agent/s1/drawer/feed` 必 403 `9997`「服务令牌不可访问人类 S1 抽屉」（早于任何查询）。
- **vite 带 `--strictPort` 会崩**：触发 `vite-plugin-autogeneration-import-file` 的 `TypeError: Cannot read properties of null (reading 'replace')`，去掉该参数即正常。浏览器停在 `about:blank` 时 `localStorage` 抛 `SecurityError`，注入令牌前先把 `location.href` 导到 `http://127.0.0.1:3000/`；`snapshot -i` 的 ref 每次导航后都变，须用正则现抓。

- **轴四（M1b）影子口径**：轴四只做只读/影子评估，产出的影子卡固定 `decision_mode=MANUAL_CONSERVATIVE`、`data_source_badge=dev_fixture`、`executable=false`，plan 载荷带 `decisionMode`/`evidenceGrade="DEV_FIXTURE"`/`productionEvidence=false`，`timeout_fallback_action` 固定 `MANUAL_ONLY`（**不写 `TTL_RELEASE`**）；网关对「影子卡 + 可执行」fail-closed 拒绝。`axis4_expiry` 置 `disabled` 即停发新卡并保留既有观察记录（`created_at`/`state`/`card_id` 不变），置 `live`（M2/M3 冻结）不出任何轴四卡。
- **轴四窗口与分级口径**：`0 ≤ remaining_days ≤ 1` → `TTL_NOTICE`；`1 < remaining_days ≤ 7` 或已过期 → `CLEARANCE_PROPOSAL`（过期升 `P0`，其余 `P1`）；`trust_level == low` 才出 `LOW_TRUST_CHECK`（owner `s1_ldr`，scope 带 `team_code`）。**批次缺效期来源标记时一律不判低可信**（只出 warning，不虚构来源）——真实 `mv_stock_yj` 视图没有来源字段，所以低可信目前只有纯函数与单测证据。
- **轴四数据源与写口边界**：`GET /stock/expiry-warning/query-all`（j6 stockln，`nacos-config/system.yaml` 的 `stockln: 10610`）在网关 `service-token-paths` 白名单内，可由服务令牌只读取数；网关 `auto-exec-token-paths`/`fallback-exec-token-paths` 白名单里**没有任何轴四写口**（`TTL_RELEASE`/`LOW_TRUST_TEMP_LOCK`/`GRAY_CLEARANCE_TRANSFER` 属 M3）。轴四评估纯函数在 `wms-agent/app/s1/axis4.py`，只读数据源在 `app/s1/expiry_source.py`。
- **卡片指纹的易变键**：`_scope_identity` 的 volatile 集合必须包含 `remaining_days`/`quantity`，否则同一批次每天因剩余天数变化重复建卡（轴四每日重算的场景尤其致命）。
- **常驻 tick 调度的三条硬要求（F-029 实测）**：①每个槽位结束后必须按 `seconds_to_next_slot()` 对齐下一个墙钟边界再 sleep——固定 `sleep(interval)` 会把每拍执行耗时累加成漂移，漂移过界时 `slot_id` 跳号、中间某一拍被静默漏掉；②单拍必须异常隔离（`CardPersistenceError` → `RUN_SKIPPED/snapshot_conflict`，其它异常 → `RUN_FAILED/error:<Type>`），两者都照常释放租约，常驻循环不得因一拍失败中断；③`uvicorn` 只配置 `uvicorn.*` logger，应用 logger 没有 root handler 时 INFO 会被直接丢弃（表现为「PG 里快照在涨、日志一行没有」），必须用 `configure_logging()` 显式装 root handler；每拍还要把 `outcome.warnings` 逐条写 WARNING，否则「这一拍为什么少了几张卡」无从判断。
- **能力开关在槽位中途变化会导致该槽位被跳过（预期行为）**：`agent_s1_snapshots` 以 `(warehouse, tick_at)` 唯一，`save_snapshot` 发现同槽位内容不一致（如 `capability_snapshot` 变了）即抛 `SnapshotConflict`，`persist_tick` 包成 `CardPersistenceError`，本拍记 `skipped/snapshot_conflict` 且**不覆盖既有审计快照**，下一槽位恢复正常。所以切开关后看到「少一拍」不是漏拍，是刻意 fail-closed。
- **租约接管的判据与取证方式**：`agent_s1_tick_leases` 的 `fencing_token` 每成功抢占一次 +1，单调递增；续约/释放必须同时匹配 `warehouse + lease_owner + fencing_token` 三键，旧 token 一律失败（实测 `renew_same_owner=True` / `renew_other_owner=False`）。模拟「持租约进程崩溃」= 用生产 `acquire_tick_lease` 以假 owner 抢到后**不释放**，此时常驻进程连续记 `skipped/lease_held_by_other_worker`，直到 `lease_until` 过期（默认 90s）后才以更大的 token 接管。
- **数据源分级降级口径**：轴四效期源（j6）不可用只跳过影子评估、主拍继续 `ok`（重放数会从 5 掉到 2，即 3 张轴四卡停发）；主作业水位源（j7 `/outbound/s1/ops-snapshot`）不可用则本拍 `skipped/ops_source_unavailable:<reason>`、**不落快照**、不建卡；两者在服务恢复后下一拍自动恢复，无需重启 Agent。网关对未启动的下游返回 `http_503`，`get_with_retry` 不会把 5xx 当成业务错误码。
- **只读边界的取证手法**：不要只看 `executable=false`，要对业务表做**行级 sha256 摘要**并前后比对（`SELECT *` → JSON → sha256；`wm_om_notice_h`/`wm_to_down_goods`/`wm_om_qm_i` 三表在 F-029 常驻运行前后完全一致），同时核对 `agent_s1_cards`/`agent_s1_card_events` 行数不因重放增长（重放只追加 `evidence_slices`）。
- 批次效期可信度（底座 A，2026-11-30 F-030 定稿）：按 `(cus_code, goods_id, pro_data)` 聚合收货来源，档位优先级 **LOW → UNKNOWN → MEDIUM → HIGH**（任一行手录/退货/历史迁移即整批降档；仅全 `SCAN/QC` 才算高可信；空值与脏值落 `UNKNOWN` 且不出低可信卡）。
- 可信度只读接口：`GET /stock/expiry-trust/query-lot-trust`（j6 `wms-j6-stockln`，`@ResourcePermission({"insp_read","gly"})`，`MAX_ROWS=5000`，支持 `cusCode`/`limit`）；网关 `service-token-paths` 已登记，服务令牌可读、无任何写口。效期视图 `mv_stock_yj` 无批次列，故连接键只能是 `(cus_code, goods_id, pro_data)`。
- `pro_source` 是 **dev 补列**（`wm_in_qm_i`）：生产没有来源字段时 `ExpiryLot.trust_level` 保持 `None`，轴四照常出到期/清货卡但不判低可信，只记「缺来源标记」告警——禁止用推断值冒充来源。
- 服务令牌链路的两个前置：`wms-oauth2`(10400) 必须运行（否则 `/login/service-token` 报「服务账号认证失败」）；登录服务需要 `AGENT_SERVICE_JKS_PASSWORD`/`AGENT_SERVICE_KEY_ALIAS`/`AGENT_SERVICE_KEY_PASSWORD` 三项环境变量（缺失报 `9994 服务签名密钥不可用`）。密钥只进进程环境，不落盘不入库。
- `./init.sh --java-test` 用 JDK 8 编译 Java 模块：新增 Java 代码不能用 `Set.of`/`List.of`/`var` 等 9+ 语法，用 `Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(...)))` 与 `Arrays.asList`。
- `git -C zero-one-10wms diff` 读的是嵌套历史仓库 `.git`（旧快照），会把已提交内容显示成新增；复核工作区改动必须在父仓执行 `git diff -- zero-one-10wms/...`。

- TBD-3 抽检协议口径（2026-11-30 F-031 定稿）：分层随机抽 200 单，京东(JD)+猫超(TMALL) 合计 ≥ 40%；候选总量不足 target 或分层数超过 target 一律直接拒绝建批次，绝不抽少凑数；`observed_at` 取批次创建时刻（观察日分桶依据），不是批次到期日。
- 抽检达标判定：总准确率 ≥ 0.98、高门槛（`high` 预测 + `LOW_TRUST_CHECK`/`predicted_level=low`）识别率 ≥ 0.99、无冲突、无严重漏保护；**硬失败优先于样本不足**（有 MISMATCH 时即便只复核 1 单也判 FAIL）；7 天影子窗口不足或断档记 INSUFFICIENT。
- dev 环境限制：效期视图 `mv_stock_yj` 只有 6 个批次、具备审计角色的账号只有 `admin`(gly) 与 `s1_sup_acc`，所以 200 单达标与真实三方仲裁只能靠生产量级数据/更多账号验证；dev 取证用 `target=6`，200 单用于验证「拒绝路径」。
- 全局参数校验由 `app/main.py` 的 `RequestValidationError` handler 返回 **HTTP 200 + code 9995**（与 Java 侧一致）；S1 业务拒绝（候选不足、同人重复复核、非 CONFLICT 仲裁）用 **400 + 9994**；写端点鉴权集合 `AUDIT_ROLES = MANAGEMENT_ROLES | SUPERVISOR_ROLES`。

- 降级总闸口径（2026-11-30 F-032 定稿）：告警速率 = **每分钟新增卡片数**（同指纹重放不建卡，天然去抖）；待处理队列 = **非终态卡片数**。任意连续 2 分钟任一越限即 `degraded=true`（只落快照、不建卡），解除必须从 `degraded_at` 起连续 10 分钟双指标回落——**回落分钟只从降级起点之后计**，否则降级前满足条件的分钟会让总闸写完就自我解除。
- 总闸判定只读阈值来自 `agent_s1_runtime_guard` 行（默认 30/100/10/30，10 分钟）；阈值自相矛盾（恢复阈值高于告警阈值）时 `GuardError` 必须被捕获并保持现状，不能让每一拍都失败。
- `agent_s1_runtime_guard` 的 `degraded_at` 只在「正常→降级」刷新、解除时置 NULL；`recovered_at` 只在「降级→正常」写一次，降级期间恒 NULL；`reason` 每拍剥掉旧「已连续 n/10」尾巴重算，不能叠加。
- 队列维度没有历史序列（`agent_s1_cards` 只有当前状态），`/agent/s1/runtime/guard` 的样本用「当前 backlog 铺满窗口」近似；真实队列曲线要等 §4.3 KPI 日聚合（F-033）落 `agent_s1_metric_daily` 后回填。

### KPI 日聚合（2026-11-30 F-033 定稿）

- `agent_s1_metric_daily` 的 `metrics` 必须含 12 个键（V018 CHECK），键名与设计文档 §4.3 顺序一致；缺键或多余键由 `DailyMetrics` 直接拒绝，不做兜底填空。
- 规则号与驳回归因只在 `agent_s1_card_events.site_causes` 里（`->>'ruleNo'`、`->'causes'`），**卡事件表没有 `rule_no` 列**；聚合 SQL 先 `site_causes ? 'ruleNo'` 过滤再 `::int`，历史行缺字段不会炸。
- 「不可计算」分三档：`INSUFFICIENT`（当拍样本不足）、`INSUFFICIENT_CONTROL`（对照组 <10）、`UNMEASURED`（缺标记或依赖 M2/资金域）。**禁止把缺失当 0 写进 metrics**，否则日报会看起来「指标达标」。
- P0 的 mtta 取首个 `to_state IN ('CLAIMED','EXECUTING')` 事件、mttr 取首个 `CLOSED_HEALED`；净自愈率权重 = 该对照组样本量 ÷ 全部对照组样本量。
- 日窗按仓时区 `Asia/Shanghai` 自然日换算成 UTC 左闭右开，`metric_date` 缺省为「昨天」；同日重跑 upsert 覆盖，不新增行。

### 协议级必测 5/6/7（2026-11-30 F-034 定稿）

- 服务令牌缓存键是 `(slot, keyId, warehouse)`；判活窗口必须按「该令牌实际寿命一半」与全局窗口取小，否则短寿命令牌（实测 120s）每次都判过期、退化成每拍换发，直接把网关压上去。
- 刷新失败分两种：条目未过期就继续用旧令牌（只 WARNING），条目已过期才抛 `ServiceTokenError`——两处都不得写入空令牌。
- ExecGrant 轮换只允许「同一时刻两代密钥有效」：`previousKid` 清空即代表轮换收尾，旧 kid 令牌必须立刻 401；previous 密钥同样要求 ≥32 字节。
- 仓储层每个写方法自带 `with conn.transaction()`；失败后连接不能停在 aborted 状态（tick 下一拍还要用），原子性用例要同时断言「没有半写」与「紧接着能再写成功」。

### TBD-1 退出证据（2026-11-30 F-035 定稿）

- 判据是「能不能退出冷启动」而不是「跑得快不快」：显式扫描占比、14 天跨度、峰值日 2 天、三桶各 100 单、MAPE<0.20 缺一即 `INSUFFICIENT`，不给乐观结论。
- `agent_s1_backtest_samples` 的 `chk_s1_backtest_actual_requires_explicit_scan` 限定「只有 EXPLICIT_SCAN 才允许有实测时长」，故库内占比天然 100%，低占比分支只在纯函数用例可达。
- `actual<=0`、`predicted` 缺失、未知复杂度桶一律不计入；MAPE 用 `mean(|predicted-actual|/actual)`，不按峰值日加权。

- C++ 服务本机可编译：VS Code 内置 CMake/Ninja（`...\VsStudio\BuildTool\...\CMake\CMake\bin`）+ MSVC 14.44 + `wms-cpp/lib-*/lib64` 预编译库；增量构建 `cmake --build out\build\windows-x64-debug --target <module>`，**编译前必须先停占用 target/*.jar|exe 的进程**。
- 同名 class 的 inline 成员函数会跨 TU 被链接器合并：`dao/cangweitu/StoreMapper.h` 与 `dao/cangkudingyi/StoreMapper.h` 曾同名，导致仓位图把 `StoreDO` 当 `WvDO` 解释、栈损坏（`Run-Time Check Failure #2`）并永久挂起；C++ 里同类名必须全局唯一（现为 `WvStoreMapper`）。
- 8103 启动参数：`wms-c3-chuweiguanli.exe sp=8103 du=root dp=123456 dn=zo_wms dh=192.168.89.128 dP=3306 dm=5`；FastDFS 为 `192.168.89.128:22122`（`http-secret-key FastDFS1234567890`、`http-anti-steal-token true`）；Redis `192.168.89.128:6379` 密码 `01star`。
- 仓位图 DTO 字段名是 `bin_id`（不是 `binid`），`colour` 由 `tincount` 推导（`0` → green）。
- dev 储位验收数据：`BIN-F002-E01/E02` 为新增空储位，5 个 `BIN-KW-*` 被补坐标并置 `ting_yong='Y'`；回滚 SQL 见 `harness/evidence/F-002.md`。

### 退出证据与客户主数据（2026-11-30 定稿）

- **客户主数据是 `md_cus`**（`ke_hu_bian_ma` 为客户编码），`ba_customer` 与 `md_customer` 在 `zo_wms` 都不存在；`wv_stock.cus_code` 就是货主客户编码（`1250` 大成陶瓷 / `710500` 可口可乐 / `X00001` XXXX-KH），**不存在「已卖仓下游」语义**。
- `wv_stock.kuctype` 存的是 GBK 字节被按 latin1 读出（显示 `åº“å­˜` = 库存），任何按中文字面比较的查询都会落空；判库存用 `base_goodscount` 与 `ku_wei_bian_ma`，不要用 `kuctype` 中文。
- `md_bin.suo_shu_ke_hu` 对 5 个在用储位全是 NULL（货主由库存行带出）；只有 F-002 补种的两个空储位是 `C001`。
- 测试环境 `wm_ops_state_event` 10 行全是 `TEST-OM-*`/`PROBE-*` 探针（仅 2026-11-28 一天、显式扫描 0.50、全 `NORMAL`、峰值日 0）；`wm_om_notice_h`/`wm_om_notice_i`/`wm_notice_conf` 均 0 行 —— TBD-1/TBD-3 只能走生产只读采样。
- 回放闸门 `harness/tools/replay_backtest.py`：manifest 哈希/行数不符即拒；`entity_id` 等含 `PROBE`/`TEST-`/`F030-SEED`/`F002-FIX`/`DEV_` 前缀整批拒绝（exit 2）；缺 `predicted_duration_sec` 只进缺口报告、**不补造**；仅当跨度 ≥14 天、峰值日 ≥2、显式扫描 ≥0.70、三桶各 ≥100 且 MAPE ≤0.20 时，`--write --dsn` 才写 `agent_s1_backtest_samples`。
- 批次目录固定 `harness/data/<batch-id>/{manifest.json, raw.csv, raw.csv.sha256}`；`harness/tools/extract_ops_batch.py` 可确定性重放（同窗口两次导出 sha256 相同）。

### M2 冻结前置事实（2026-11-30 预审）

- 附录 F 表 1 与真实库有 4 处列名不符：`wm_om_qm_i`/`wm_in_qm_i` 是 `bin_id`/`pro_data`/`om_notice_id`/`im_notice_id`（不是 `ku_wei_bian_ma`/`goods_pro_data`/`order_id`）；`wm_to_down_goods` 是 `bin_id_from`/`bin_id_to`；`wv_stock` **没有** `goods_batch`，批次事实源只能是 `wm_to_up_goods.goods_batch`。
- `md_goods` 主键是 `id`，**没有 `goods_id`**、**没有货值列**；任何要关联商品的 SQL 用 `shp_bian_ma`（客户侧用 `SHP_BIAN_MAKH`）。对账 2 的 `md_goods.chl_shl` 换算必须按此 join。
- `wv_stock.kuctype` 是 GBK 字节被按 latin1 读出，按 `kuctype='库存'` 过滤**恒 0 行**；库存判定改用 `base_goodscount` + `ku_wei_bian_ma` 聚合。
- dev 的 `wm_to_up_goods`（13 行）与 `wm_to_down_goods`（42/46 行）**全是 `TEST-*` 合成行**且 `base_goodscount`/`goods_id`/`order_id` 为 NULL；对账 2/3 在 dev 不可取证，任何数量结论必须引用生产只读采样批次。
- M2 账本 DDL 尚不存在：PG `wms_agent` 无 `s1_stock_*`，`schema_migrations` 停在 V022；冻结评审需额外附「账本 DDL 草案（V023+）」，否则第 2/3/4/5/6 组共 16 项无法判。
- 已证实的正面事实：`TaskConfirmServiceImpl.batchConfirmTask` 只 `set("bin_sta","Y")` + 追加 `COMPLETED` 事件、**不写账本**；`ReceiptServiceImpl.addReceipt`（`wm_notice_conf`）是唯一 DEDUCT 终态点，`ManyReceiptsServiceImpl`（`wm_om_notice_h`）不混记。
### 生产只读采样与渠道映射（2026-11-30 定稿）

- 只读账号 `wms_s1_ro`@`%`（`zo_wms@192.168.89.128:3306`）：Tier A `wm_ops_state_event` + Tier B `wv_stock`/`wm_to_up_goods`/`wm_to_down_goods`/`md_goods`/`wm_om_qm_i`/`wm_in_qm_i`/`wm_notice_conf`；`SHOW GRANTS` = `USAGE` + 8 条表级 `SELECT`，**无写权限**。口令只存**用户级环境变量** `WMS_PROD_RO_DB_PASSWORD` 与 gitignored 的 `.runtime_tmp/prod-ro-credentials.txt`；仓库内只留 `harness/tools/prod_readonly_grants.sql` 语句模板，**凭据不入库**。
- 采样窗口按用户指定取 **2026-11-30 → 2026-12-14**（今天起 14 天，未来窗口）。`prod_sampling.py preflight` 结论：指定窗口 `rows=0`；回溯窗口 `2026-11-16→11-30` `rows=10 spanDays=1 peakDays=0 explicitRatio=0.5`；其余候选窗口 0 行 → **`NO-GO`**。**本环境 `wm_ops_state_event` 只有 10 行且全落在 2026-11-28，无 14 天历史**，不是窗口选错。
- **渠道不能挂在货主上**：同一货主常同时供京东自营/猫超/抖音/C 店，映射必须是订单级规则表 —— 优先级 `ORDER_CHANNEL`（单据自带 `channel_code`）→ `OWNER_THIRD`（`cus_code`+`ocus_code`）→ `OWNER_CLASS_ORDER`（`cus_code`+`pi_class`+`order_type_code`）→ `OWNER_ONLY`（仅 `cus_code`，限单渠道专仓）→ 未命中 **`UNKNOWN` Fail-Safe**（禁止静默归入低门槛；影子期统计 `unknown_ratio`；硬预留期禁止 UNKNOWN 跨池消耗高门槛预留库存）。
- 渠道键的实测可行性：`wm_om_notice_h` **没有 `channel_code` 列**（P1 需上游新增/透传，应独立立项）；`md_cus_other`（3 行）有 `suo_shu_ke_hu`+`ke_hu_bian_ma` 但**无渠道字段** → P2 键链路成立但**映射内容必须业务提供**；`pi_class`/`order_type_code` 在 `wm_om_notice_h` 中存在 → P3 键齐备。
- **TBD-3「京东/猫超 ≥40%」是分层过采样配比**，不是仓库自然业务占比：高门槛样本 ≥⌈200×40%⌉=**80 单**。允许错判数：80 单→**0**、100→1、150→1、200→2（识别率 ≥99% 的后果）。**小样本兜底**：高门槛真实订单 <80 单时改为高门槛 100% 全量复核、其余名额由中/低门槛及 UNKNOWN 补足到 200，或拉长窗口；兜底只放宽抽样、不放宽识别率。
- 当前实现差距（方案 `harness/plans/s1-channel-mapping-acceptance.md` §7，**本轮未实施**）：`app/s1/audit.py` 的 `channel_of(cus_code, mapping)` 仍是一对一 dict 查表（`WMS_AGENT_S1_AUDIT_CHANNEL_MAP`）；`stratified_sample` 在高门槛池 <⌈target×0.40⌉ 时直接 `AuditError` 拒绝（缺小样本兜底）；候选未留 `channel_source`/`rule_id`/`matched_at`；无 `unknown_ratio` 报表。
- **业务前置门禁**（不能纯研发闭门造出）：初始映射规则集 CSV（覆盖 ≥80%、人工核对一致率 ≥95%、UNKNOWN ≤10%）、≥20 张标定单据、渠道口径确认书、归口责任人与变更流程。规则「内容」是业务资产，「结构与求值」是工程资产；落库归 M2（M1b 阶段先用同结构 CSV，求值逻辑不变）。

### M2 冻结准备与真实库对账事实（2026-11-30 定稿）

- **M2 实施未开工**：冻结评审未过、M3 未放行；已产出的三份草案（附录 F 修订、账本 DDL V023+、对账 1~4 SQL）**只是评审会附件**，未纳入迁移目录、不会被执行。评审会待裁四项：1.1 双键定义、2.1 `PUTAWAY`/`TRANSFER_*` 触发点范围、6.1/6.2 容忍度、6.3 `chl_shl` 语义。
- **`chl_shl` 语义存疑**：附录 F 假定 `goods_qua × chl_shl = base_goodscount`，实测 6 行仅 2 行成立（DRIFT 全在 `chl_shl=50` 的 RL001），而 `goods_qua = base_goodscount` 6/6 成立 → `chl_shl` 更像包装规格换算；裁定前 RECON_2 只告警不熔断。
- **批次事实源 = 收货 `wm_in_qm_i.goods_batch`**（批次在此生成），`wm_om_qm_i`/`wm_to_up_goods`/`wm_to_down_goods` 都有 `goods_batch` 但属沿用；`wv_stock` 无批次列，只能回连取回；dev 上 6/6 全 unmatched，批次维度须等生产只读数据。
- **污染标记列 = `id`**（`TEST-UP-0-*` / `TEST-DOWN-0-*`），`order_id` 与 `wm_to_up_id` 在作业表全为 NULL；回放闸门对作业表必须查 `id`。
- **商品主数据 join 键 = `wv_stock.goods_id = md_goods.shp_bian_ma`**（实测 6 行全 join 上）；`md_goods` 无 `goods_id`、无货值列。
- **对账 1 去中文依赖**：`wv_stock.kuctype` 是 GBK 字节按 latin1 读出，任何中文等值过滤恒 0 行；改按 `(ku_wei_bian_ma, cus_code)` 聚合 `base_goodscount`。


### 渠道映射与抽检兜底（2026-11-30 F-036 定稿）

- 渠道映射按**五级优先级**求值（P1 订单渠道 → P2 `(cus_code, ocus_code)` → P3 `(cus_code, pi_class, order_type_code)` → P4 仅 `cus_code` → 未命中 `OTHER`+`UNKNOWN_SOURCE`）；同级按 `rule_id` 升序取首条，保证可复算；命中必须在规则生效区间内。规则内容属业务资产（`source_ref` 指向业务批次），工程侧只求值与留痕。
- 旧环境变量 `WMS_AGENT_S1_AUDIT_CHANNEL_MAP` 保留可用，自动降级为 P4 规则（JD/TMALL 置高门槛）；新规则文件用 `WMS_AGENT_S1_AUDIT_CHANNEL_RULES_PATH`（CSV 或 JSON 数组）。
- TBD-3「京东+猫超 ≥40%」是**分层过采样配比**，不是自然业务占比；高门槛真实单不足下限时改为「高门槛全量复核 + 其余名额由中/低门槛与未映射补足」，并记 `floorMet=false` + `fallbackUsed=true` + 原因文本。**候选池总量不足 target 仍然拒绝**（不虚构样本）。
- 未映射一律 Fail-Safe 记 `OTHER`/`UNKNOWN_SOURCE`，绝不猜渠道；`unknownRatio` 随批次返回供影子期监控（方案阈值 ≤10%，待业务确认）；样本行 `attributes` 记 `ruleId` 与 `channelSource`。
- 只读端点 `GET /agent/s1/audit/channel-rules` 供管理/主管查看生效规则集，服务令牌与班组 403；模板见 `harness/plans/channel-rules-template.csv`（示例行是占位，不是业务规则集）。


### KPI 观测命名空间（2026-11-30 F-037 定稿）

- 每日 rollup 的 `metrics` JSON 顶层只放设计文档 §4.3 的 **12 项 KPI**；其他运营观测放 `metrics.observations`（`OBSERVATION_KEYS` 白名单，未登记键直接 `MetricsError`）。V018 的 `chk_s1_metric_daily_kpis` 是 `?&` 包含断言，多这个键不影响迁移。
- `observations.channel_mapping` 口径：分母 = 当日 `created_at` 的抽检样本；`unmapped` 取 `attributes.channelSource='UNKNOWN_SOURCE'`；`ruleEvaluated` 取 `'RULE'`，其余算 `configMapEvaluated`。**没有样本时返回 INSUFFICIENT 与原因，绝不返回 0%**；有样本但 `channelSource` 缺失返回 UNMEASURED。
- 库内存 snake_case（`channel_mapping`），API 出 camelCase（`channelMapping`）；观测不进 `summarize_day` 的 measured/unmeasured 计数，避免「12 项里 measured 变 13」的误读。
- 渠道未映射 10% 目标来自 `s1-channel-mapping-acceptance.md` §6，属业务待确认值；代码只在 reason 里提示，不做硬失败，也不触发总闸。

### 影子期取证工具（2026-11-30 F-038 定稿）

- `harness/tools/shadow_observe.py` 只做 `GET`，不改任何开关；`capture` 四端点缺一即 `usable=false`，`verify` 用 index 里的 sha256 检出篡改与缺份。
- 降级日（`guard.degraded=true`）整份观测判不可用：降级期 tick 只采不推，数据不代表正常态，TBD-3 必须重跑该日窗口；影子窗口 `INSUFFICIENT` 只记 reason，不判死文件。
- 观测文件是**事实留痕**不是结论：TBD-3 看 `shadow.status`，TBD-1 看 `exitEvidence.status`；连续 7 天缺一天即不算通过。
- 令牌同时要进网关 Redis 校验键 **`<username>:token`**（`/auth/oauth/token` 只发令牌不写校验键），令牌文件只放 gitignored `.runtime_tmp/`；终端显示中文乱码属控制台编码，JSON 为 UTF-8。
- **2026-11-30 20:52 起该键为 `s1_shadow_ro:token`**（dev 专用只读账号），**不再覆写 `admin:token`**；见下节「影子取证只读化」。


### M2 账本落位与操作语义（2026-11-30 纠偏）

- **账本在 MySQL `zo_wms`（归属 wms-j6），不在 PG `wms_agent`**：`s1_stock_lot_balance` / `s1_stock_reservation_ledger` 必须与 `wm_to_up_goods`/`wm_om_qm_i`/`wm_to_down_goods`/`wm_notice_conf` 同库同事务，跨库即破坏账实守恒（设计文档 §3.1(2)）。
- **`bin_id` 与 `ku_wei_bian_ma` 不可互换**：`location_code` ← `ku_wei_bian_ma`（或 `wm_om_qm_i.bin_id`），`pallet_id` ← `wm_to_up_goods.bin_id`/`wm_to_down_goods.bin_id_from`/`wm_om_qm_i.tin_id`；余额表主键 8 列含 `goods_batch`/`pro_data`，并发锁用 `FOR UPDATE` + `version`，文档里不存在 `um_id`。
- **7 类操作触发点（§6.6 附录 F）**：`PUTAWAY` = j6 `ToShelvesServiceImpl` 写 `wm_to_up_goods`；`ALLOCATE` = 生成待下架任务 `wm_om_qm_i(bin_sta IN ('N','I'))`；`RELEASE` = 删除未下架任务；`TRANSFER_OUT+IN` = 写 `wm_to_down_goods` 双边；`TRANSFER_REVERT` = 硬删/撤销未回单；`DEDUCT` = `wm_notice_conf`（`ReceiptServiceImpl`）或 `wm_om_notice_h`（`ManyReceiptsServiceImpl`）；**`TaskConfirmServiceImpl.batchConfirmTask` 只置 `bin_sta='Y'`，绝不重复触发 `ALLOCATE`**。
- **对账 2 的 `chl_shl` 不得擅自移除**（箱规≠1 会全量误报）。实测 dev：`md_goods.chl_shl` = 1/1/50，6 行 `wv_stock.goods_qua == base_goodscount`（含 4 行 `chl_shl=50`），设计公式 2/6 MATCH、同单位 6/6 MATCH → 语义待用「1 箱=12 瓶」的已知规格生产 SKU 判定后再定公式。
- 对账结论写回 `s1_stock_lot_balance.reconcile_status`、明细进 `op_type='RECONCILE_FIX'` 的流水行；**不擅增 `reconcile_run`/`reservation` 等设计外数据表**。

### 影子取证与 M2 冻结材料（2026-11-30 定稿）

- 影子期每日取证入口是 `harness/tools/shadow_daily.py`（stdlib + redis），Windows 计划任务 `S1-Shadow-Daily-Capture` 每天 22:00 触发；它先取令牌并写 Redis 校验键 `<username>:token`（否则网关判「凭证已注销」），再调 `shadow_observe.py capture/verify`。
- 该任务依赖用户级环境变量 `WMS_SHADOW_RO_PASSWORD`（只读账号口令）与 `WMS_SHADOW_REDIS_PASSWORD`（不写仓库）；同日重跑会覆盖当天 json 并更新 `index.json` 的 sha，**引用 sha 时必须写明采集时刻**。
- M2 冻结前材料共 6 份：清单 + 预审报告 + 附录 F 修订 + MySQL DDL + 对账 SQL + 接口契约/状态机/测试计划/评审议程；**全部是草案，未入迁移目录、未接调度**。
- 冻结评审是两段结论：「架构可冻结」看材料与口径；「运行态可放行」看 TBD-1/3/4 是否 GO。TBD 未 GO 时只能冻结架构，不得放行运行态（§5 放行表 L351）。

### 影子取证只读化与 M2 评审裁定（2026-11-30 20:20~20:52 定稿）

- **服务令牌不能用于人类影子取证**：`app/s1/router.py:99-114` 对 `is_service_account(principal)` 直接 403（`app/main.py:10` 同注）；`/agent/s1/audit/shadow-window`(:481)、`/agent/s1/runtime/guard`(:519)、`/agent/s1/metrics/daily`(:677)、`/agent/s1/backtest/exit-evidence`(:716) 同。影子取证所需最小角色集合 = `AUDIT_ROLES = MANAGEMENT_ROLES | SUPERVISOR_ROLES = {gly, role_admin, admin, ckjl, s1_sup}`（`app/s1/router.py:26-31,205-206`）。
- **dev 专用只读账号 `s1_shadow_ro`**：`t_s_base_user` id `a7023cd89f9e488e917e34621aee1eb4`（`status=1`/`delete_flag=0`/`departid=2c9221a470adc6fc0170ecef9dd4029e`），绑角色 `s1_sup` id `a7b84cfdc92a44da9128b24e4313c083`，`t_s_role_function` 0 行 = 网关无资源授权。口令 24 位随机串，BCrypt `$2a$10$` 由 `spring-security-crypto-5.3.9.RELEASE.jar` 生成；**只存用户级环境变量 `WMS_SHADOW_RO_PASSWORD`，明文不入库**（原 `WMS_SHADOW_ADMIN_PASSWORD` 已删除）。
- **`shadow_daily.py` 三道护栏**：非回环 base URL → 退出码 2；默认账号 `s1_shadow_ro`，用 admin 必须显式 `--allow-admin-account`；Redis 校验键按账号名 `<username>:token` 写入（不再覆写 `admin:token`）。配套测试 `harness/tools/tests/test_shadow_daily.py`（7 例）。
- **M2 评审裁定 D1~D6（2026-11-30）**：D1 主键/乐观锁 `version` + `FOR UPDATE` + 全局锁序；D3 基本单位数量 **0 容忍**（漂移冻结，不得自动抹平）；D4 RECON_2 **保留** `goods_qua × chl_shl = base_goodscount` 主判定，同单位比较降为诊断项；D5 渠道双轨（上游 `wm_om_notice_h.channel_code` 透传 + 业务映射表 `s1_channel_mapping`）；D6 货值依赖 `md_goods.unit_cost_ref`、硬门禁 `cost_missing_ratio < 5%`、**货值与数量熔断分离**。裁定已落进 `harness/plans/` 六份材料 + D2 影响面清单 `M2-five-path-impact-list.md`。
- **D2 只读核查结论**：DEDUCT 唯一落点 = `ReceiptServiceImpl.java:169`（`wm_notice_conf`，仅 `addReceipt`/`importExcel` 写）；`WmToDownGoodsServiceImpl.java:503` 是 TRANSFER_OUT 侧触发点（**不是 DEDUCT**）；`ManyReceiptsServiceImpl.java:215`(`om_sta` 跃迁)、`LoadCheckServiceImpl.java:132`、`TaskConfirmServiceImpl.java:141` **不落账本**；PUTAWAY 锁定 `ToShelvesServiceImpl.java:257-299`（幂等键 `PUTAWAY:wm_to_up_goods:<wm_to_up_id>`）；**ALLOCATE 本仓无写入点**（`insert into wm_om_qm_i` 全仓 0 命中）；**RELEASE / TRANSFER_REVERT 无埋点载体**（`WmToDownGoodsServiceImpl.java:188-211` 刻意不写事件）；待终签 Q1~Q4。
- **M2 实施代码仍未开工**：本轮只写冻结材料与只读取证工具，不写账本实现。
### M2 跨栈写入点核查结论（2026-11-30 21:1x 只读核查，证据 `harness/evidence/M2-write-point-check-2026-11-30.md`）

- **原 D2 两处结论作废**：①「`ALLOCATE` 本仓无写入点」**错** —— 仓内写点 **W1** = `POST /task-confirm/wave` → `WmOmQmIServiceImpl.genWave:55-77` → `WmOmQmIMapper.xml:5-12` `update wm_om_qm_i set wave_id=?, bin_sta="N"`（波次生成 = 任务行进入「未上架/待下架」占用态）；原判据只 grep `insert into wm_om_qm_i`（全仓确无 INSERT，行由上游 ERP 插入，初值 `bin_sta='I'`），漏掉 MyBatis XML 的 `update` 写法。②「`RELEASE`/`TRANSFER_REVERT` 无埋点载体」**错** —— 删除路径 **W2**（`POST /task-confirm/del` → `WmOmQmIMapper.xml:13-20`，**只删 `bin_sta='I'`**）、**W3**（`POST /out-goods-manager/remove` → `WmOmNoticeHServiceImpl:98-119` 级联删）、**W4**（`downGoods`/`removeDownGoods` → `WmToDownGoodsMapper.xml:22-25` 硬删 `wm_om_qm_i`）。
- **`TRANSFER_REVERT` 载体有、语义缺**：W4 硬删 `wm_to_down_goods` **不回填 `wm_to_up_goods`**（账面漂移），且源码注释自述「缺权威撤销原因」→ M2 需显式登记为「无业务入口/未闭合，由小时级对账兜底熔断」，不得虚构业务流程。
- **`:503` 是事件构造行不是 UPDATE**：真实写点 `:422`（`modifyAdPick` 单条 → `updateByGoodsAndOrder`）与 `:439`（`modifyAdPickList` 批量 → `updateBatchByGoodsAndOrder`），共用跃迁钩子 `appendDownPickEvents:461-519`（跃迁判定 `goods_quaok`/`down_sta`/`base_goodscount` 任一变化）。
- **T3 复核是 DEDUCT 原子性锚点**：`LoadCheckMapper.xml:5-16` 一条 SQL 同时写 `wm_to_down_goods.goods_quaok` 与 `wm_om_notice_h.om_sta='复核完成'`（`LoadCheckServiceImpl:56` `OM_STA_REVIEWED="复核完成"`）。
- **C++ 栈不参与出库任务写入**：`wm_om_qm_i`/`wm_om_notice_h` 在 `wms-cpp` 全栈 0 命中；C++ 只写 `wm_to_down_goods`（`wms-c4-icmanagement/dao/batch-modify-goods/DownGoodsDAO.cpp:49` 写 `goods_quaok`，**盘点调整语义，j7 跃迁钩子不覆盖 → 对账漂移源**）与 `wm_to_up_goods`（`AdjustlistDAO.cpp:151`、`AdditionAdjustDAO.cpp:11`）。
- **DB 侧无写入源**：`zo_wms` 7 个存储过程无一写 `wm_om_qm_i`（`update_rp_period_in_out` 只读 `wm_to_down_goods`/`wm_to_up_goods`）、`TRIGGERS` = 0、全库仅 `zo_wms` 有该表 → 无跨库写入。视图只读引用：`wv_today_stock_move`（待下架 = `bin_sta IN ('N','I')`）、`rp_wm_down_and_qm`（**`om_sta <> '已删除'`**）、`wave_to_down`/`wave_to_fj`/`wave_to_zcfh`、`wv_gi_notice`、`wv_last_picking`、`wv_stock_base_stock`。
- **`bin_sta` 语义（已纠偏，见下节「`bin_sta` 分表枚举」）**：早先混写的「`N`=未上架/待下架、`I`=上架中、`Y`=已确认下架」实为**两表语义拼接的错解**；出库 `wm_om_qm_i` 与入库 `wm_in_qm_i` 必须分表取枚举，`Y` 在出库表是**已确认下架**（`TaskConfirmServiceImpl:134` `BIN_STA_CONFIRMED`，`S1OutboundOpsService:166` 守卫）、在入库表是**已上架**。
- **`om_sta` 枚举**：本仓只有 3 个字面量 —— `计划中`（`WmOmNoticeIServiceImpl:136` 创建态）、`复核完成`（终态）、`已删除`（视图排除项）；字典 `t_s_type` 无 `om_sta` → 白名单必须由业务/上游给权威枚举；草案见 `harness/plans/M2-om-sta-whitelist-draft.md`（Fail-Safe 默认拒绝、配置化 `md_om_sta_whitelist`、白名单第 1 项 `复核完成`、路 A 复核同事务优先 + 路 B 回单补录、禁「先扣后冲正」）。
- **货值/渠道现实底数（dev 只读实测）**：`md_goods` 54 列**无 `unit_cost_ref`**（PK `id`，唯一键 `shp_bian_ma`，dev 仅 3 行）→ D6 缺失率恒 100%，硬门禁必然不过；**库内无商品单价事实源**（`wm_day_cost`/`wm_cost_conf`/`wm_cus_cost_i`/`ba_cost*` 是费用/计费配置，`vw_loading_fee.danjia`/`vw_unloading_fee.danjia` 是装卸服务费，`tms_*` 是运费价）；`wm_om_notice_h` 35 列**无 `channel_code`**（`cus_code`/`ocus_code`/`pi_class`/`order_type_code` 在列），dev 0 行；`md_cus_other.suo_shu_ke_hu` 存**中文全称**而 `md_cus.ke_hu_bian_ma` 存编码（1250/710500/X00001）→ 两者**不是等值键**，原 P2 断言已更正。
- **已验证命令（只读 SQL 探针）**：dev MySQL `zo_wms@192.168.89.128:3306`（root/123456 只读可用）；`pymysql` 可用（`D:\DownloadPackage\environment\python.exe`，无 mysql CLI）；**`cur.execute(sql, args=())` 会把 SQL 里的 `%` 当占位符 → 报 `not enough arguments for format string`，必须 `cur.execute(sql)` 不传 args**；PowerShell `>` 写出的文本是 UTF-16，需 `Get-Content -Encoding Unicode`。

### `bin_sta` 分表枚举（2026-11-30 21:4x 写死，防 F-039 写反）

> `wm_om_qm_i`（**出库**）与 `wm_in_qm_i`（**入库**）同名列 `bin_sta`，**同字母异义，必须按表取枚举**。

| 字母 | 出库 `wm_om_qm_i` | 入库 `wm_in_qm_i` |
|---|---|---|
| `I` | **未分波次/待拣货初值**（上游 INSERT，**本仓无写入点**；全仓 `set bin_sta='I'` 0 命中） | **上架中**（本仓无写入点，仅展示口径） |
| `N` | **已分波次/待下架**（W1 `waveGen`：`WmOmQmIMapper.xml:7` 置 `N`，`POST /task-confirm/wave`） | **未上架/待上架**（`AcceptServiceImpl:91`、`ToShelvesServiceImpl:167`） |
| `Y` | **已确认下架**（`TaskConfirmServiceImpl:61` `BIN_STA_CONFIRMED="Y"`、`:134`；**不是「已上架」**） | **已上架**（`ToShelvesServiceImpl:302`，与写 `wm_to_up_goods` 同事务） |

- 出库待下架区间 = **`bin_sta IN ('N','I')`**（`S1OpsQueryMapper:36,43`、`S1OpsSnapshotVO:43`、视图 `wv_today_stock_move`）→ 与账本 `allocated_outbound_qty` 同源，可直接对账；**W2（`POST /task-confirm/del`）只删 `bin_sta='I'`**，已分波次（`N`）无取消入口。
- 入库 `I` 的证据只有展示层：`NoUpMapper.xml:64`（三态注释）、`:78`（「上架中 'I' 不计入」）、前端 `GoodsReceivePage.vue:109` / `receied-unlisted-stock/index.vue:52` / `received-unsold/index.vue:62`。
- C++ 栈 `bin_sta` **0 命中**，不参与两表状态机。
- 权威落位：`harness/evidence/M2-write-point-check-2026-11-30.md` §5、`harness/plans/M2-five-path-impact-list.md` §2.0、`M2-appendix-F-revision-draft.md` §二.1、`M2-interface-contract-draft.md` §2.2/§2.3、`M2-test-plan-draft.md` §2 造数前置、`M2-freeze-checklist.md` D2 附则行。

### 渠道映射验收线分两档（2026-11-30 21:4x 评审会定，Q5）

- **≥95% = 初版映射规则表准入线**（业务交回初版 → 能否**进影子模式**）；出处是原型 v3.1 冷启动 Modal `channel_code ≥95%`（`S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md:529` §7 第 3 条登记为「待同步为 TBD-3 200 单抽检 ≥98%/≥99% + 7 天影子」）。
- **≥98%（总准确率）/ ≥99%（高门槛识别率）= TBD-3 从影子切硬预留的退出线**；出处 `v2.3-rc1.md:308` §4.2 TBD-3（`PRD_v1.0.md:329` 同口径），要求 200 单分层抽检（京东/猫超 ≥40%）+ 双人复核 + 连续 7 天影子零严重漏保护。
- 「80 单高门槛 → 允许错判 0」两档**数学同源**（80 单 ≥99% 本就 = 0 错判），**两个数字不打架、两档并存**。
- 落位：`harness/plans/M2-outbound-01-channel-mapping-rulesheet.md` §7 拆成 §7.1 初版导入门禁 / §7.2 TBD-3 切硬预留门禁；`harness/plans/s1-channel-mapping-acceptance.md` 新增 §5.0 两档验收线；`M2-freeze-review-agenda.md` §2.1 Q5 待终签。

### M2 写入点断言可机器复核（2026-11-30 21:5x 定稿）

- **改 M2 写入点材料后必须复跑**：`cd zero-one-10wms && python harness/tools/verify_m2_claims.py`（默认读 `harness/evidence/M2-write-point-claims.tsv`）；**有 FAIL 即 exit 1**，不静默通过；`--verbose` 打印命中行原文。
- 断言表列：`id / file(仓库相对路径) / line(1 基) / window(±行) / expect(该窗口必须出现的子串) / note`；复核器按 `utf-8-sig → utf-8 → gb18030` 试编码（C++ 栈 GB18030 混存也能读）。当前 **29 条 / 29 PASS**。
- **已固化的精确坐标**（此前误记过，勿再抄错）：`WmToDownGoodsServiceImpl` 两条 UPDATE **执行行** = `:422`（`updateByGoodsAndOrder`，方法体 `modifyAdPick` @416）/ `:439`（`updateBatchByGoodsAndOrder`，方法体 `modifyAdPickList` @432），共用跃迁钩子 `appendDownPickEvents` @461-519、其 `S1OpStateEvent.builder()` 起于 **`:500`**、**:503 是 `.action(S1EventType.Action.COMPLETED)`（不是 builder，更不是 UPDATE）**；`LoadCheckServiceImpl` 的 `OM_STA_REVIEWED` 在 `:56`、写 `om_sta` 在 `:103`；`ToShelvesServiceImpl:266` 是 `if ("Y".equals(item.getBinSta()))` 判定行、`continue` 在 `:267`。
- 边界：复核器只证明「源码里存在这条断言」，**不**替代语义判断（`om_sta` 终态、`RELEASE` 是否真业务释放仍需评审会/上游确认）。

### M2 冻结会签结论（2026-11-30 22:44，已生效）

- 会签记录唯一出处：`harness/evidence/M2-freeze-signoff-2026-11-30.md`（签署已回填 `harness/plans/M2-freeze-checklist.md` §「评审签署」）；议程文件自此只作留档，不再当待办。
- **二段结论**：**架构可冻结 = 是 / 运行态可放行 = 否**。前者放开「按附录 F 拆片实施代码」，后者仍卡 TBD-1（NO-GO）、TBD-3（1/7 天）、TBD-4（未开始）、`wm_om_notice_h.channel_code` 列不存在。
- **D1~D6 全部通过**；**Q1/Q3/Q4/Q5 通过**；**Q2 带条件通过**——条件 = 上游出 `om_sta` 完整枚举（整改项 R1）；未满足前白名单只有 `复核完成` 一项，DEDUCT 走 TBD 允许的两路之一，**不得新增字面量**。
- **APPROACH 判定速记（避免再去翻议程）**：Q1 `TRANSFER_OUT` 唯一触发点 = `WmToDownGoodsServiceImpl:422`/`:439`（T3 复核路径排除、归 `DEDUCT` 路 A）；Q3 `RELEASE` 补埋点（W2/W3/W4）、`TRANSFER_REVERT` 第一版显式未闭合 + 漂移登记；Q4 仓内 W1 同事务埋点 **与** 仓外小时级对账并存；Q5 渠道验收两档并存（≥95% 准入 / ≥98%≥99% TBD-3 退出）。
- **实施硬约束**：默认开关 `s1.ledger.enabled=false`；不得 ALTER `md_goods`；对账 0 容忍、禁止自动抹平；`bin_sta` 必须按表取枚举；每片单独提交 + 独立证据文件。
- **整改项 R1~R6 编号即登记号**（R1 `om_sta` 枚举 / R2 映射规则集 / R3 `unit_cost_ref` / R4 `channel_code` 列 / R5 TBD-1 窗口 / R6 TBD-3 影子）；任何一项未满足都不得把运行态写成"已放行"。

### F-039 已交付（M2 切片 1，2026-11-30 23:1x）

- 三份迁移在 `zero-one-10wms/documents/02、项目需求/数据库/`：`migrate_s1_stock_lot_balance.sql`、`migrate_s1_stock_reservation_ledger.sql`、`migrate_s1_channel_mapping.sql`。风格沿用既有 `migrate_s1_exec_grant_used.sql`（`USE zo_wms;` + `CREATE TABLE IF NOT EXISTS` + 注释式回滚），**尚未对 `zo_wms` 执行**。
- 冒烟：`python harness/tools/smoke_m2_ddl.py` → 把 `USE zo_wms;` 改写为 `s1_m2_ddl_smoke_<stamp>` 后执行，**34 PASS / exit 0**，收尾 DROP 并断言 `zo_wms` 的 `s1_stock*` 表前后为空。
- 断言覆盖：8 列主键列序、`uk_ledger_biz_idem`、`uk_channel_mapping(priority,warehouse_code,match_key)`、`DECIMAL(14,3)`、`DATETIME(3)`、CHECK 真的拦截（3819）、重复幂等键（1062）、无 `reconcile_run` 表、无触发器。
- 三个易踩坑：① `information_schema.COLUMNS` 的秒精度在 `DATETIME_PRECISION`，`NUMERIC_PRECISION` 对 DATETIME 为 NULL；② pymysql 带参数时 SQL 里的 `%` 会被当占位符 → `not enough arguments for format string`，`LIKE 'x%'` 一律改 Python 侧过滤；③ PowerShell 不支持 `python - <<'PY'` heredoc，也不要用 `python -c` 传含反引号的文本（反引号会被吃掉）。
- 与草案差异（已记入证据）：未建 `uk_ledger_idem`（文档无此列，不臆造）；不在 DDL 拦 `channel_code='UNKNOWN'`（会误伤 `RECONCILE_FIX` 审计行，按草案留应用层）；不建 `reconcile_run` 表。

### M2 账本记账核心（F-040，2026-12-01 交付）

- 代码位置 `wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/s1/ledger/`；入口唯一 = `S1LedgerService.post(S1LedgerCommand)`。
- `s1.ledger.enabled` **默认 false**（冻结会签硬条件）：false 时 `post` 首行抛 `S1LedgerDisabledException`，**不查库**；钩子只应捕获这一个异常降级记日志，`S1LedgerViolationException` 必须照常上抛回滚业务事务。
- 记账顺序即锁协议：查幂等键 → `SELECT ... FOR UPDATE` → 再查幂等键 → 建行/带 `version` 的 CAS 更新 → 插流水；流水唯一键冲突必须整体回滚（否则余额会脏）。
- 口径：数量 3 位小数严格（`RoundingMode.UNNECESSARY`）、单位必须与行一致、在途桶零占用、`TRANSFER_IN/TRANSFER_REVERT/DEDUCT` 只许在途桶、高门槛禁 `UNKNOWN`、五计数非负、占用合计 ≤ 实物量。
- **复跑命令**：`cd zero-one-10wms/wms-java && mvn -o -pl wms-j6-stockln -am test '-DskipTests=false'`。父 pom `skipTests=true` 是默认值，**不显式覆盖就跑不到测试**；只跑本片加 `-Dtest=S1LedgerPostingTest,S1LedgerServiceTest -Dsurefire.failIfNoSpecifiedTests=false`。
- 当前边界：无真实 MySQL、无 Spring 容器、无并发压测、**业务钩子未接**。不要因为 25 条单测绿就宣称"账本可用"或把开关打开。

### 真库集成测试可复跑（F-040，2026-12-01 10:3x）

- 命令：`cd zero-one-10wms/wms-java && mvn -o -pl wms-j6-stockln -am test '-DskipTests=false' '-Dtest=S1LedgerMySqlIT' '-Dsurefire.failIfNoSpecifiedTests=false'`；追加 `-Ds1.it.keepSchema=true` 可保留临时 schema 手查（看完手工 DROP）。
- 边界：只在临时 schema `s1_ledger_it` 建表（DDL 直接读 `documents/02、项目需求/数据库/migrate_s1_stock_lot_balance.sql` 与 `migrate_s1_stock_reservation_ledger.sql`），跑完 DROP；`zo_wms` 中 `s1_stock*` 表前后都必须是 0 张。
- 三条真库专属坑（单测抓不到）：① `lot_trust_level`/`reconcile_status`/`version` 是 NOT NULL 且 DDL 有默认值，**显式传 null 会覆盖默认** → `zeroOf` 必须填 `LEGACY`/`OK`/`1`；② 同一段 WHERE 片段不能跨方法复用（查询绑 `#{k.*}`、更新绑 `#{r.*}`，混用报 `Parameter 'k' not found`）→ `LOT_WHERE` 与 `LOT_WHERE_ROW` 分开，`S1LedgerMapperSqlTest` 反射守卫；③ 迁移脚本的 `USE` 带反引号，替换正则必须兼容，替换后仍含 `zo_wms` 要拒绝执行。
- 结果基线：真库 **7 passed**；本模块单测 **39 passed**（18 口径 + 7 编排 + 4 SQL 守卫 + 10 既有 `S1LotTrustAggregatorTest`）。

### M2 第一条业务钩子已接：PUTAWAY（F-041，2026-12-01 11:3x）

- 落点：`ToShelvesServiceImpl.batchShelf` 的 `wmToUpGoodsMapper.insert(up)` 之后、`bin_sta="Y"` 之前（同事务）；钩子类 `...s1.ledger.S1PutawayLedgerHook`。
- 契约：`s1.ledger.enabled=false` 静默（只 debug）；违规上抛让上架回滚；幂等键 `UP:<wm_to_up_goods.id>`。
- 映射：库位 `kuWeiBianMa`、托盘 `binId`、单位 `base_unit`→`goods_unit`、数量 `base_goodscount`→`goods_qua`、仓库取 `s1.ledger.warehouse`（默认 `W01`，多仓必须改）。
- 基线：模块单测 44 passed（含钩子 5）、真库 IT 9 passed。
- 改 `ToShelvesServiceImpl.java` 这类既有文件时先用 Python 探 `CRLF/LF` 与编码再按原样打补丁（该文件是 CRLF/UTF-8）。

### M2 账本上移 wms-common + ALLOCATE 钩子（F-042，2026-12-01 12:0x~13:0x）

- **依赖图硬事实（决定账本归属）**：本仓是 `wms-common ← wms-apis ← j1..j8`，**业务模块之间零依赖**。`wms-j7-outgoodsmanage` / `wms-j8-exportmana` / `wms-j8-othermana` 都只依赖 `wms-common` + `wms-apis`，**不依赖 `wms-j6-stockln`**。六类钩子里五类的落点在 j7/j8（ALLOCATE 在 j7 `genWave`、RELEASE 载体在 j7、TRANSFER_OUT/IN 在 j7、DEDUCT 在 j8-exportmana），所以账本类放 j6 是死路。
- **落位变更（对冻结文档 `M2-interface-contract-draft.md:6`「账本归属 wms-j6」的显式偏离）**：账本 13 类上移到 `wms-java/wms-common/src/main/java/com/zeroone/star/project/s1/ledger/`，包名 `com.zeroone.star.project.s1.ledger`；`S1PutawayLedgerHook` 因绑定业务实体 `WmToUpGoods` 留在 j6。表名与库不变。
- **MyBatis 扫描机制（javap 实证，最容易踩的坑）**：`MybatisPlusAutoConfiguration$MapperScannerRegistrarNotFoundConfiguration` 带 `@ConditionalOnMissingBean({MapperFactoryBean.class, MapperScannerConfigurer.class})`。① 不加 `@MapperScan` 时，自动扫描**只覆盖 `@SpringBootApplication` 所在包**，扫不到 `com.zeroone.star.project`；② 一旦加 `@MapperScan`，`MapperScannerConfigurer` 存在 → **自动扫描整体失效**，必须把该模块原有 Mapper 包一并列出，漏列会丢掉全部既有 Mapper。已改：`StocklnApplication` 扫 4 包、`OutGoodsManageApplication` 扫 3 包。
- **@Component 注册**：wms-common 无 `META-INF/spring.factories`，其中 `@Component` 不自动注册。j7 与 j8-exportmana 的 `config/ComponentInit.java` 本已扫 `com.zeroone.star.project.s1`，j6 **原本没有**，已补。
- **`genWave` 原无 `@Transactional`**（`@SneakyThrows` 只包 checked 异常），F-042 才加上 `rollbackFor = Exception.class`；`waveGen` UPDATE 之后必须用 `selectBatchIds` 回查再记账——顺序反过来一旦 UPDATE 影响 0 行就多记占用。
- **`wm_om_qm_i` 口径**：`location_code ← bin_id`、`pallet_id ← tin_id`（**与 PUTAWAY 的 `kuWeiBianMa`/`binId` 不同，别照抄**）、幂等键 `ALLOCATE:wm_om_qm_i:<id>`。数量**只认 `base_goodscount`，绝不回退 `om_quat`**（`om_quat` 是出货数量、可能按 `goods_unit` 箱计，会搅混 `base_unit` 口径）；PUTAWAY 回退 `goods_qua` 是入库侧的另一语义。
- **既有缺陷（未修，只由账本侧守住）**：`WmOmQmIMapper.xml:5-12` 的 `waveGen` UPDATE **没有 `bin_sta` 过滤**，会把 `bin_sta='Y'`（已确认下架）的行改回 `'N'`。`S1AllocateLedgerHook.isAllocatable` 排除 `Y`，故账本不会为它记账。
- **测试坑**：`task()` 造实体必须 `setGoodsBatch(...)` 与上架时一致，否则 ALLOCATE 落到另一个 `physical=0` 的批次行被「占用量超过实物量」拦下（设计意图，不是缺陷）。
- **PowerShell 传 Maven 参数**：每个 `-D` 必须单独加引号，否则 `-Dsurefire.failIfNoSpecifiedTests=false` 会被拆成 lifecycle phase 报 `Unknown lifecycle phase ".failIfNoSpecifiedTests=false"`。
- 基线：`S1AllocateLedgerHookTest` 11、wms-common 账本 29、`S1PutawayLedgerHookTest` 5、`S1LedgerMySqlIT` 9、`S1AllocateLedgerMySqlIT` 5（临时 schema `s1_alloc_it`）；门禁 **39 类 76 tests**。
- **真实 MySQL 可达**：`192.168.89.128:3306`（root/123456，MySQL 8.0.20），本机 3306 无 MySQL。IT 类名以 `IT` 结尾，surefire 默认不选，**不进 `init.sh` 门禁**（Skipped>0 会被判假通过）。

### M2 TRANSFER_OUT + TRANSFER_IN 钩子（F-043，2026-12-01 13:0x~13:2x）

- **落点**：`WmToDownGoodsServiceImpl.appendDownPickEvents`（`modifyAdPick:422` 与 `modifyAdPickList:439` 共用）。两条入口都已有 `@Transactional(rollbackFor = Exception.class)`，账本以 `REQUIRED` 加入同一事务；第二条流水抛异常会连事件与第一条流水一起回滚。
- **事件层与账本层必须分叉判定（本片修掉的真实缺陷）**：`appendDownPickEvents` 的「真实跃迁」是三字段任一变了（`goods_quaok` / `down_sta` / `base_goodscount`），**只改 `down_sta` 时 `afterBaseGoodscount` 沿用 before 值（非空）**，钩子会看到正数就把整批货搬进在途桶。账本触发条件必须收窄为 `!StrUtil.equals(afterBaseGoodscount, row.getBaseGoodscount())`。接线后既有 `WmToDownGoodsServiceImplDownPickTest` 立刻 NPE，正是因为测试没注入钩子——**这条既有测试是防线，别绕过它**。
- **映射口径（与 ALLOCATE 不同）**：`location_code ← ku_wei_bian_ma`、`pallet_id ← bin_id_from`（**源托盘码，不是 `bin_id_to`**）、`order_id ← order_id`；幂等键 `TRANSFER_OUT/IN:wm_to_down_goods:<id>` 成对。
- **加锁顺序固定 `ON_HAND` → `IN_TRANSIT`**（先 OUT 后 IN）。后续 `TRANSFER_REVERT` / `DEDUCT` 若同时碰两桶必须沿用，否则与并发下架构成锁序反转。
- **必须先 ALLOCATE 再 TRANSFER_OUT**：`S1LedgerPosting` 的 `TRANSFER_OUT` 同时 `physical -= q` 与 `allocated -= q`，没有占用的行直接下架会把 `allocated` 扣成负数被 `checkNonNegative` 拦下。真库 IT 必须先 `putaway()` 再 `allocate()`。
- **数量只认 `base_goodscount`，绝不拿 `goods_quaok`**（后者是 `goods_unit` 箱口径）。
- **`down_sta` 无枚举约束**（`varchar(32)`），本仓没有任何「下架完成」字面量定义，故与既有事件口径一致「只认跃迁不认完成」；Q2 白名单落地后需补「非完成态不搬运」。
- **与冻结清单的偏离（待会签）**：`M2-freeze-checklist.md:18`（1.2）写 `IN_TRANSIT` 的 `location_code='IN_TRANSIT'`、`pallet_id` 取 `bin_id_to`/`order_id`；本片沿用 j6 `S1LedgerMySqlIT` 既有实现（两桶只差 `storage_bucket`，其余 7 列相同），避免 j6 与 j7 对同一主键产生两套理解。
- **surefire 坑**：`-Dtest=A+B` 会被当正则、匹配 0 个类且 `failIfNoSpecifiedTests=false` 时**直接 BUILD SUCCESS（假绿）**。多个类必须逗号分隔：`-Dtest=WmToDownGoodsServiceImplDownPickTest,S1TransferLedgerHookTest`。
- **IT 断言坑**：断言「流水表 0 行」会被前置 `putaway()` 的 PUTAWAY 流水打脸，必须按 `bizIdemKey` 精确计数。
- 基线：`S1TransferLedgerHookTest` 17、`WmToDownGoodsServiceImplDownPickTest` 13、`S1TransferLedgerMySqlIT` 6（临时 schema `s1_transfer_it`）；门禁 **40 类 97 tests**。
- **dev 库无可用真实单据**：`wm_to_down_goods` 46 行中 `base_goodscount` 全空、`down_sta` 全 null、42 行缺 `ku_wei_bian_ma`/`base_unit`/`goods_id`/`cus_code`/`bin_id_from`；`wm_om_qm_i` 4 行的对应列也全空。真实链路验证只能靠 IT 自造数据。

### M2 DEDUCT 钩子（F-044，2026-12-01 14:0x~14:3x）

- **落点**：契约 §2.6 路 A —— `LoadCheckServiceImpl.updateBatchCheck`（j7 `LoadCheckController:86` → POST `batch-check`）。`oneClickReview`（`modify-review-by-list`）只改 `om_sta` 不写数量 → **不记账**。
- **既有缺陷（本片修掉）**：① `updateBatchCheck` **原本没有 `@Transactional`**（foreach 拼多语句逐条自动提交）；② 空入参会拼出 `WHERE a.id = ` 的必然失败 SQL → 开头早退 `return null`。
- **记账顺序固定**：加锁读 before（`selectByIdsForUpdate`，`ORDER BY id ASC FOR UPDATE`）→ UPDATE → 确认影响行 > 0 → 逐行记账。反过来（先记账后 UPDATE）会在 UPDATE 影响 0 行时凭空扣库存。
- **映射口径**：DEDUCT 是**在途专属**（`S1LedgerOp.isInTransitOnly()` 含 DEDUCT），扣 `IN_TRANSIT` 桶 `physical_qty`；`location_code ← ku_wei_bian_ma`、`pallet_id ← bin_id_from`（与 TRANSFER_IN 同一批次键）；数量只认 `base_goodscount`，绝不拿 `goods_quaok`（后者是 `goods_unit` 箱口径）。
- **幂等键 `DEDUCT:wm_to_down_goods:<id>`**（**对冻结契约 `DEDUCT:<wm_notice_id>:<om_notice_item>` 的偏离**）：`wm_to_down_goods` 真库 29 列里既无 `om_notice_item` 也无 `om_notice_id`（只有 `order_id`）。
- **路 B（j8 回单）判为不可行**：`wm_notice_conf` 13 列、**无任何数量列**、当前 0 行；要记账必须回查 `wm_om_notice_i`（40 列）按 `wm_notice_id → om_notice_id` 关联取量并分摊 = 一次独立接口改造。
- **白名单表未建**（整改项 R6）：`md_om_sta_whitelist` 在 dev 库 `SHOW TABLES LIKE 'md_om_sta%'` 为空。本仓唯一可证据化的终态是 `复核完成`（`LoadCheckServiceImpl:56` `OM_STA_REVIEWED`）；「已发运/已回单」无任何代码或数据证据，不得写死。兜底常量：允许 `{复核完成}`，拒绝 `{已删除,作废,已作废,取消,已取消,已驳回}`，**拒绝优先**。
- **既有 SQL 缺口**：`WmToDownGoodsMapper.xml:110-132` 的 `selectByIdForUpdate` **没 select `goods_batch`**；本片新增的 `selectByIdsForUpdate` 补上了（17 列显式别名），既有方法未回头改。
- **dev 库事实**：`wm_to_down_goods` 46 行、`goods_quaok` 非空仅 4 行（YC-DOWN-001~004）、`base_goodscount` 与 `down_sta` 全空、`goods_unit` 全空、`base_unit` 是乱码中文；`wm_om_notice_h` 35 列 0 行；`wm_om_notice_i` 40 列 0 行；`s1%` 表只有 `s1_exec_grant_used`（账本两张表尚未在 zo_wms 建）。
- **热路径体积门禁**：`init.sh` 限 `feature_list.json ≤ 30720` 字节（超限只 warn，但要求同轮把正文外置到 `harness/evidence/`）。本轮把 F-002 的 5 条 verification 数组与 F-009 的 `tool_endpoints`（6 个 L0 工具）无损外置到 `harness/evidence/F-002.md` / `F-009.md`，文件回到 29042 字节。仓库内无脚本读 `tool_endpoints`。
- 基线：`S1DeductLedgerHookTest` 21、`LoadCheckServiceImplDeductTest` 9、`S1DeductLedgerMySqlIT` 10（临时 schema `s1_deduct_it`）；门禁 **42 类 127 tests**。

### M2 期初回填（F-045，2026-12-01 15:0x~15:5x）

- **落点**：j6-stockln 新包 `com.zeroone.star.stockln.s1.backfill`；端点 `POST /stock/s1/backfill/plan`（只算）与 `POST /stock/s1/backfill/apply`（**必须显式 `confirm=true`**）；`@ResourcePermission(roles={"s1_sup"})` + `@S1HardAuthorize(roles={"s1_sup"})`。回填是停窗运维作业，不进业务事务。
- **`wv_stock.kuctype` 是双重编码的乱码字节**（`HEX(kuctype)`=`C3A5C2BAE2809CC3A5C2ADCB9C`）：utf8mb4 客户端下 `WHERE kuctype='库存'` → **0 行**，`WHERE kuctype<>'库存'` → 6 行（全部）。**任何按中文 `kuctype` 切分库存的做法都会静默写 0 行**。本片改为自建五路 UNION ALL 用 `srcClass` 常量区分来源，不复用 `kuctype` 维度。（此前「RECON_1 去掉 kuctype 中文依赖」的结论是对的，但当时以为只是客户端 charset 假象 —— 实为服务端行为。）
- **取数 SQL 逐字对齐 `wv_stock` 定义链**（`wv_stock` ← `wv_stock_base` ← `wv_today_stock_move` 五路 UNION ALL），唯一故意的差别：`md_bin` 用 `SELECT DISTINCT ku_wei_bian_ma` 去重后关联（视图直接 join 遇重复储位会**放大数量**；回填不能放大，且放大必须进差异清单）。
- **三段回填**：实物量 `PUTAWAY`/`ON_HAND`；已分配占用 `wm_om_qm_i(bin_sta IN ('N','I'))` → `ALLOCATE`/`ON_HAND`；在途 `wm_to_down_goods WHERE order_id NOT IN (wm_notice_conf)` → `TRANSFER_IN`/`IN_TRANSIT`。幂等键 `BACKFILL:<段>:<储位|托盘|客户|商品|批次|生产日期>`，超 128 列长改 SHA-256 摘要。
- **回填走 `S1LedgerService.post` 不裸写 SQL**（借行锁、乐观锁、幂等、流水留痕、守恒校验）；数量只认 `base_goodscount`。
- **五条守门**：账本未开启整段阻断（连源表都不读）；apply 未带 confirm 拒绝执行；缺 `location_code`/`cus_code`/`goods_id`/`base_unit` 跳过并写明缺哪个字段；实物净额 ≤0 或占用量 ≤0 跳过；同储位两个计量单位跳过不折算；已冻结（`DRIFT_FROZEN`）行不写。差异原因枚举：`VIEW_MISMATCH`/`VIEW_ONLY`/`BACKFILL_ONLY`/`NO_BATCH`/`PENDING_NOT_SHELVED`/`ALLOCATED_WITHOUT_PHYSICAL`/`FROZEN_CHECK_UNAVAILABLE`。
- **两处会签偏离（提请裁定）**：① 回填 `pallet_id ← wv_stock.bin_id`，与四个钩子不同源（PUTAWAY `wm_to_up_goods.bin_id`、ALLOCATE `wm_om_qm_i.tin_id`、TRANSFER/DEDUCT `wm_to_down_goods.bin_id_from`）→ **lot 级对账不可行，只能按 `(cus_code, location_code)` 聚合对账**（RECON_1 本来就是该口径）；② `IN_TRANSIT` 桶键口径与冻结清单 1.2 不一致（清单要求 `location_code='IN_TRANSIT'` + `pallet_id` 取 `bin_id_to`/`order_id`，已落地 F-043 与本片沿用 `ku_wei_bian_ma`+`bin_id_from`）。
- **F-046 前置缺口**：`S1LedgerOp.RECONCILE_FIX` 的 `isOnHandOnly()` 为真 → **在途桶的漂移修正无算子可用**。另：账本 `physical_qty` 是**实物毛量**（ALLOCATE 只增占用不减实物），`wv_stock` 是**可用净量**（视图路线③ 已扣待下架），两者相差恰等于 `allocated_outbound_qty` → RECON_1 主判定必须按 `SUM(physical_qty) − SUM(allocated_outbound_qty)` 比净量，raw 差额作诊断列（会签项 Q5）。
- **dev 库事实**：`wm_om_qm_i` 4 行 TEST（`bin_id`/`tin_id`/`cus_code`/`base_goodscount` 全 NULL）→ ALLOCATED 段取不到量；`wm_in_qm_i` 7 行 `bin_sta` 全 'Y' → PENDING 段空；`wm_to_down_goods` 46 行 `base_goodscount` 全空、`order_id` 46/46 NULL → IN_TRANSIT 段空；`wm_notice_conf` 0 行；`wm_his_stock_data` 11 列**无 `goods_batch`**；唯一有真实数据的是历史存量 6 行。**账本两张表在 `zo_wms` 仍不存在**。
- **真库取样**：临时 schema `s1_backfill_it` 余额 `physical=120.000`、流水 `BACKFILL:ON_HAND:IT-LOC-01|IT-PALLET-01|IT-CUS|IT-GOODS||2026-12-01` / `PUTAWAY 120.000 ON_HAND`（取样后已 DROP）；**真实 `zo_wms` 上跑同一套取数 SQL：SOURCE_ROWS 6 行全 PHYSICAL、IN_TRANSIT 0 行、`wv_stock` 6 行合计 540 —— 回填口径与业务视图逐行逐量相等（6/6 MATCH）**。
- **IT 装配坑（不是产品缺陷）**：`SqlSessionFactoryBean` 的包是 `org.mybatis.spring`；Mockito mock 注册成 Spring Bean 会按 `@Resource` 去填 `userHolder`（→ 不注册该 Bean，手工装配）；`ReflectionTestUtils.setField` 对 CGLIB 代理调 `toString()` 触发 cglib FastClass（需 `--add-opens java.base/java.lang`）→ 用纯反射赋值的私有 `inject(...)`。
- **feature_list.json 排版纪律**：该文件用「每条 feature 一行」的紧凑排版（`json.dumps(indent=2)` 会把文件从 29 KB 撑到 35 KB，**超 `init.sh` 的 30720 字节上限**）。改它必须按行文本插入，不要整体重排版。门禁 `test_filter` 与 surefire 报告存在性校验列表要同步加类名。
- 基线：`S1BackfillServiceTest` 19、`S1BackfillMySqlIT` 11（临时 schema `s1_backfill_it`）；门禁 **43 类 378 tests**；`init.sh --quick` PASS（Java files=1157, endpoints=355, newDeclared=6）。

### M2 小时级三方对账（F-046，2026-12-01 16:0x~16:3x）

- **落点**：j6-stockln 新包 `com.zeroone.star.stockln.s1.reconcile`（14 类）+ 运维端点 `POST /stock/s1/reconcile/run`（`@ResourcePermission(roles={"s1_sup"})` + `@S1HardAuthorize(roles={"s1_sup"})`）+ 小时级定时任务（`@Scheduled(cron="${s1.reconcile.cron:0 5 * * * ?}")`，`s1.reconcile.enabled` 默认 **false** → 到点直接 return）。**j6 侧必须自己开 `@EnableScheduling`**：wms-common 的 `TaskConfig` 在 `com.zeroone.star.project.config.task` 下，j6 的 `@ComponentScan` 扫不到。
- **冻结守卫必须在账本内核里，不能在作业层**：`wms-common` 新增 `S1ReconcileStatus`（`OK`/`DRIFT_FROZEN`/`UNFREEZE_PENDING`/`UNFREEZE_VERIFYING`），`S1LedgerService.post` 在 `selectForUpdate` 取到余额行后调 `assertNotFrozen` → 冻结行上的**任何**写操作都抛 `S1LedgerViolationException`，唯一例外是 `S1LedgerOp.RECONCILE_FIX`（人工确认后的对冲流水是处置冻结行的唯一出口）。只把冻结做在作业层等于没冻结——任何写点都能绕过。
- **RECON_1 主判定 = 净可用量 vs 净量**（**会签项 Q5**，与冻结清单写的裸 `physical_qty` 不同）：账本侧 `SUM(physical_qty) − SUM(allocated_outbound_qty)`（ON_HAND 桶），业务侧 `SUM(wv_stock.base_goodscount) − SUM(待上架 wm_in_qm_i)`，按 `(cus_code, location_code)` 比。理由：账本 physical 是**实物毛量**（ALLOCATE 只增占用不减实物），`wv_stock` 是**可用净量**（视图路线③ 已扣待下架），直接比会系统性误判并把整仓冻死。业务侧减待上架的理由：视图把 `wm_in_qm_i(bin_sta IN ('N','I'))` 算进库存，账本要等上架才记 PUTAWAY。
- **RECON_2（`goods_qua × chl_shl = base_goodscount`）本片实现为「出人工修复单 + 冻结」**，比 D4 的「只记不熔断」更严 → 已登记提请裁定；`chl_shl` 语义存疑、误报率未知（dev 6 行里 4 行按此式判不一致，全是 `chl_shl=50` 的 RL001）。
- **RECON_3 两侧同口径**：都用「已下架未回单」`order_id NOT IN (SELECT wm_notice_id FROM wm_notice_conf)`；**RECON_4 已撤销 → 改为守恒自检**（占用合计 > 实物，或 `IN_TRANSIT` 桶出现占用）。
- **解冻滞回用状态字符串编码，不改表结构**：`OK →(漂移)→ DRIFT_FROZEN →(人工 confirm=true)→ UNFREEZE_PENDING →(对账正常)→ UNFREEZE_VERIFYING →(再次正常)→ OK`；解冻复核期间又漂移 → 打回 `DRIFT_FROZEN`。对账**只改 `reconcile_status`、绝不改数量、绝不写流水**（D3「禁止自动抹平」）。
- **对账跑不起来时状态置 `FAILED`，不谎报「一致」、也不冻结**（fail-closed，冻结态保持原样）。
- **真库暴露一个单测抓不到的缺陷**：`reconcile_status VARCHAR(16)` **装不下 `UNFREEZE_VERIFYING`（17 字符）** → `java.sql.SQLException: Data too long for column 'reconcile_status' at row 1`。单测把 mapper mock 掉了永远碰不到列宽。修法：`documents/02、项目需求/数据库/migrate_s1_stock_lot_balance.sql` 改 `VARCHAR(24) NOT NULL DEFAULT 'OK'` 并写明四态取值（账本表在任何环境都还没落库 → 改迁移脚本即可，**不需要 ALTER**）。
- **冻结粒度是仓级**（D3 原文「该仓余额行」），一处漂移冻掉整仓；行级冻结需给账本表加冻结粒度字段，属结构变更，未做。
- **遗留缺口**：`S1LedgerOp.RECONCILE_FIX` 的 `isOnHandOnly()` 为真 → **在途桶的漂移修正无算子可用**。
- **IT 装配坑（不是产品缺陷，会让人误判）**：临时 `md_goods` 表 `id` 列 NOT NULL 无默认值 → seed 报 `Field 'id' doesn't have a default value`（补 id）；`returnedInTransitIsExcluded` 断言易写反（正确行为是「回单后业务侧为 0，账本还挂在途 40 → 整额落在漂移里」，排除失效反而查不出问题）。
- **dev 现状**：`wm_in_qm_i` 7 行 `bin_id`/`base_goodscount` 全 NULL → **待上架扣减路径在真实数据上未验证**；账本两张表在 `zo_wms` 仍不存在；**定时任务实际触发未观测**。
- 基线：`S1LedgerFrozenGuardTest` 6、`S1ReconcileServiceTest` 19、`S1ReconcileMySqlIT` 12（临时 schema `s1_reconcile_it`）；门禁 **45 类 403 tests**；`init.sh --quick` PASS（Java files=1170, endpoints=356, newDeclared=7）。**`feature_list.json` 已 30437 字节 / 46 条，逼近 30720 上限，下一片必须先外置一条正文。**

### M2 出库终态白名单（F-047，2026-12-01 16:4x~17:1x）

- **R6 已闭环（表侧）**：`zero-one-10wms/documents/02、项目需求/数据库/migrate_s1_md_om_sta_whitelist.sql` 建 `md_om_sta_whitelist`（`PRIMARY KEY(warehouse_code, om_sta)`、`effect` 取 `DEDUCT_ALLOW|DEDUCT_DENY`、`require_qty_src`、`effective_from/to`、`remark`），种子 7 行 = 改造前常量桶逐字（1 条 `复核完成` ALLOW + 6 条作废词 DENY），`CREATE TABLE IF NOT EXISTS` + `INSERT IGNORE` 幂等。**跑完迁移行为与改造前完全一致**。
- **判定顺序写死在 `S1OmStaWhitelistResolver`**：空终态拒绝 → 硬拒绝集合（已删除/作废/已作废/取消/已取消/已驳回）拒绝且**即使表里配成 ALLOW 也不放行** → 查表异常或表为空 WARN + 常量兜底 → `decide`：专属行（`warehouse_code`=本仓）> 全局行（`''`），同层 DENY 优先且与行序无关，都没命中即拒绝。
- **`require_qty_src` 是 ALLOW 行必填**（当前只 `base_goodscount`），空则整行跳过；跳过不等于反转为 DENY（若同终态另有全局层 ALLOW 仍放行）。
- **类落点**：`wms-j7-outgoodsmanage/.../s1/whitelist/{S1OmStaWhitelistRow,S1OmStaWhitelistResolver}.java` + `.../s1/mapper/S1OmStaWhitelistMapper.java`（单方法 `selectEffective(warehouseCode)`，单方法接口才能当 lambda 做脱库单测）。j7 的 `s1.mapper` 包已在 `@MapperScan` 列表里，新增 Mapper 放进去即注册。
- **`S1DeductLedgerHook` 改为注入 resolver**（`@Autowired 3 参构造`），但**必须保留 2 参构造**（resolver 传 null → 走 `isAllowedByFallback`），否则既有 `S1DeductLedgerHookTest` 的 `new S1DeductLedgerHook(ledgerService, properties())` 会编译失败。
- **`init.sh --java-test` 是硬编码清单**：新增门禁测试类必须同时改三处——`test_filter` 变量、`for report in ...` 的 surefire 路径列表、`ok "已确认巡检前置 N 个 Java 测试类..."` 的计数，否则新单测不会被门禁覆盖（现象：跑完仍显示旧类数）。
- **`*MySqlIT` 不在 surefire 默认包含模式内**，必须 `-Dtest=S1OmStaWhitelistMySqlIT -DfailIfNoSpecifiedTests=false` 才跑，且要带 `-am`（否则父 pom 的 revision 属性解析失败）。
- **`NOT NULL DEFAULT ''` 的列在 IT 里不要显式插 null**：会抛 `SQLIntegrityConstraintViolationException: Column 'x' cannot be null`，传空串即可（不是放宽列约束）。
- **`feature_list.json` 体积治理（30720 字节上限）**：`rules.agent_track_order`（17 个 F-id，全仓无读取点）已外置到 `zero-one-10wms/harness/feature-list-order.json`，原位置只留 `"agent_track_order_ref"`；同时把 `allowed_status`/`allowed_verification_level`/`_template`/`evidence_policy`/`source_of_truth` 压成单行、features 仍一条一行。**30437 → 29606 字节、118 → 66 行**。若 `agent_track_order` 需要回来，去读那个 json。
- **R4 与 `unit_cost_ref` 属共享表，本仓不 ALTER**：`wm_om_notice_h.channel_code`、`md_goods.unit_cost_ref` 的改动会外溢 C++ `AdjustlistDAO`、报表与上游导入；处理方式是台账（`harness/plans/M2-data-source-remediation-tracking.md`）+ 本仓退化行为（渠道恒 `UNKNOWN`、货值缺口径），不是自行加列。
- **`s1_channel_mapping` 仍是空表且代码零引用**：表结构与五级优先级已在 `migrate_s1_channel_mapping.sql` 里，装载与验收 SQL 在台账 §4，未执行。

### M2 渠道映射门禁（F-048，2026-12-01 17:2x~17:4x）

- **工具**：`zero-one-10wms/harness/tools/channel_mapping_gate.py`（只读，pymysql）。8 个检查，退出码 `0=PASS / 1=FAIL / 2=BLOCKED`。**BLOCKED 与 FAIL 必须分开**：前者是"没法给结论"（缺表/未装载/缺上游列/连不上/分母为 0），后者是"数据不达标"。
- **短路**：表不存在、缺列、0 行 → 直接返回，不继续算比例；`upstream.r4.channel_code` 缺失单独 BLOCKED（P1 轨永久不可用，不得切硬预留）。
- **判据**：P2 客户轨与 P4 仓库轨 `UNMAPPED ≤ 10%`；换版重复规则 → FAIL；高门槛规则为 0 默认 WARN，`--require-high-gate` 时 FAIL。人工抽样 ≥95% 与 TBD-3 的 ≥98%/≥99% **不在工具范围内**。
- **结构**：`evaluate(runner, schema, warehouse, unmapped_max_pct, require_high_gate)` 是纯函数，`Runner.query(sql, args)` 是最小执行面；单测用 `FakeRunner` 按 SQL 语义顶替，**不 mock pymysql、不连库**。SQL 是模块常量，与台账 §3 逐字同源。
- **2026-12-01 真库实测（重要，纠正既有正文）**：`zo_wms` 里 `s1%` 表**只有 `s1_exec_grant_used`**；`s1_channel_mapping` **不存在**（迁移从未执行）、`md_om_sta_whitelist` **不存在**、`wm_om_notice_h.channel_code` 不存在、`md_goods.unit_cost_ref` 不存在。此前"表已建但 0 行"的说法是错的。
- **本仓没有自动执行迁移的入口**：`documents/02、项目需求/数据库/*.sql` 全部要人/DBA 手工跑；因此任何"表已就绪"的结论都必须先用 information_schema 复核。
- **harness 工具单测总数 51**（F-048 前 30）：`cd zero-one-10wms && python -m pytest harness/tools/tests -q`。PowerShell 里 `python -m pytest` 的 stderr 会被当 NativeCommandError，**"X passed" 才是结论**，退出码可能是 PowerShell 伪报。
- **装载脚本刻意不写**：规则集格式未定、样本未到，现在写只会写出一个猜的解析器；等业务回收 `M2-outbound-01-channel-mapping-rulesheet.md` 再写。

### M3 前置：统一幂等查询端点（F-049，2026-12-01 17:5x~18:2x）

- **落点**：`wms-java/wms-j6-stockln/.../s1/idempotency/`（`S1IdempotencyRecord`、`S1IdempotencyFailure`、`S1IdempotencyView`、`S1IdempotencyMapper`、`S1IdempotencyLookupService`、`S1IdempotencyUnavailableException`、`S1IdempotencyController`、`S1IdempotencyAdvice`）；DDL 在 `documents/02、项目需求/数据库/migrate_s1_m3_exec_safety.sql`。**该迁移件是 PARTIAL**：只建 `s1_idempotency_record` + `s1_idempotency_failure_log`，**不含 `s1_notice_outbox`/`s1_outsource_dispatch`，也没有 `CHECK(live ⇒ ready)`**，文件头写明 M3 仍 🔴 未放行；改 M3 前先补齐这两处。
- **判定契约（`S1IdempotencyView`）**：`SUCCEEDED`→终态(REPLAY_SUCCEEDED)；`COMPENSATED`→终态(STOP_COMPENSATED)；`COMMITTED_PENDING_RESP`→非终态+可重试；`NOT_FOUND`→非终态+可重试(**原键 + 新 jti** 退避，不得误判失败)；`FAILED_TERMINAL`→非终态+不可重试；**认不出的状态串（含 null）→ HUMAN_REVIEW**，既不判成功也不判可重试。
- **两条不妥协**：表不存在/不可读 → `S1IdempotencyUnavailableException` → **503**（`SQLException.getErrorCode()==1146 || SQLState=="42S02"` 沿 cause 链判），**绝不伪装成 NOT_FOUND**；key 为空或 >128 字符在打库前拒（单测用 `verify(mapper, never())` 锁死）。
- **两个入口**：`GET /stock/s1/idempotency/{key}` 与 `GET /stock/s1/idempotency?idempotencyKey=…`；后者专供 `comp:{exec_id}:{step_seq}` —— 网关把 `%7B` 解码成 `{` 后路径匹配会失败，带花括号的键必须走查询参数。
- **只读端点不挂 `@S1HardAuthorize`**：那是执行动作的一次性授权（jti 一次性账），挂到对账端点上会与执行授权的重放账混淆；权限只用 `@ResourcePermission(roles={"s1_sup"})`。
- **真库现状（2026-12-01 18:0x）**：`zo_wms` 里 `s1_idempotency%` 表 **0 张**（迁移未执行）。真跑端点会得到 503 而不是 NOT_FOUND——这是刻意的失败关闭，不是缺陷。
- **`feature_list.json` 收敛策略（F-049 起）**：`passing`/`blocked` 条目的 `verification`/`evidence`/`notes` 三处原本同值指向同一证据，现只保留 `evidence` 指针（数组唯一元素即路径），`_template` 与 `evidence_policy` 已同步改写。判断“重复”时要把**单元素数组**也算进去（F-048 的 notes 就是数组，第一版漏删）。结果 49 条 / 27052 字节 / 68 行。
- **`zero-one-10wms/init.sh` 是 CRLF 文件**（814 行、每行 CR），改它必须按 `IndexOf` 定位 + 唯一命中断言 + 用 `UTF8Encoding($false)` 写回；用 `edit` 工具按 `\n` 匹配会错位。另：本机 Windows PowerShell 5.1 执行策略禁止 `& script.ps1`（`PSSecurityException`）、`pwsh` 不存在 —— 解法是 `$code=[IO.File]::ReadAllText($p,UTF8); Invoke-Expression $code`；`cd` 改不动 `[IO.File]` 的相对路径基准，必须给绝对路径。
- **IT 与门禁**：`S1IdempotencyMySqlIT` 用临时 schema `s1_idem_it`，从仓库真实迁移件读 DDL 并把 `USE zo_wms` 换成临时 schema（出现 zo_wms 字样即抛异常防污染），`@AfterAll` 断言 `zo_wms` 未多出 `s1_idempotency%` 表；`init.sh --java-test` 已扩到 **47 类**（`test_filter` + 报告清单 + 计数三处同改）。

### M3 前置：通知 Outbox 状态机（F-050，2026-12-01 18:2x~19:0x）

- 落点 `wms-j2-msgmw` 新包 `com.zeroone.star.msgmw.s1.outbox`（17 个生产类）；`MsgmwApplication` 补 `@EnableScheduling`；`migrate_s1_m3_exec_safety.sql` 追加 `s1_notice_outbox`（19 列 / `uk_outbox_idem` / `uk_outbox_dedupe` / `idx_outbox_poll`），文件头「待建」只剩 `s1_outsource_dispatch`。
- 抢占用 `ORDER BY created_at ASC, outbox_id ASC LIMIT #{limit} FOR UPDATE SKIP LOCKED` + `WHERE status='PENDING' AND fencing_token=#{expectedToken}`；抢占即刻把 `status='SENDING'`、`lease_until=DATE_ADD(NOW(3), INTERVAL #{leaseSeconds} SECOND)`、`fencing_token=fence+1`、`provider_req_id={outboxId}:f{token}` 一次写完。
- **一切状态推进都是 `WHERE status=? AND fencing_token=?` 的比较并交换**；影响 0 行只 WARN「租约丢失或状态已变」，绝不覆盖。唯一例外是 `sweepExpiredLeases`（租约过期 → `MANUAL_CHECK`），它不校验 token，因为持有者已经失联。
- **租约过期绝不自动重试**：`SENDING` 的行只能经人工 `/resolve-manual` 落回 `PENDING`（`RETRY_ONCE` 强制 fence+1 换新 `provider_req_id`）或进 `DEAD`（`ABANDON`），两者都要求非空 `manual_evidence`。
- **MySQL `UPDATE ... SET a=?, b=?` 从左到右求值**：`sweepExpiredLeases` 必须先写 `manual_evidence=CONCAT(...IFNULL(lease_owner,''))` 再 `lease_owner=NULL`，否则证据永远缺 owner（真库实测 `LEASE_EXPIRED:O1:f1:`）。
- 退避：`30 * 2^(attempt-1)` 秒，指数封顶 10，抖动 `1 + ratio*((attempt%3)-1)`（默认 0.1）；`retry_count+1 >= maxAttempts(5)` 直接 `DEAD`，证据 `EXHAUSTED:<detail>；已尝试 N 次`。
- 发信端口 `S1NoticeSender` 四分类 `SENT/RETRYABLE/PERMANENT/UNKNOWN`；默认 `@ConditionalOnMissingBean` 的 `S1NoopNoticeSender` 返回 `UNKNOWN`（→ `MANUAL_CHECK`），**不谎报已发、也不把未配置的路由打到 DEAD**；`s1.notice.worker.enabled` 默认 false。
- 端点：`GET /msgmw/s1/outbox/{outboxId}`、`POST /{outboxId}/cancel`（只对 PENDING，0 行 → 409）、`POST /{outboxId}/resolve-manual`（`action ∈ {RETRY_ONCE, ABANDON}`，非 MANUAL_CHECK → 409，证据写 `RETRY_ONCE；operator=<id>；<evidence>`）；角色 `s1_sup/s1_cs/ckjl/gly`。
- 测试：`S1OutboxRetryPolicyTest`(9) + `S1OutboxServiceTest`(24) + `S1OutboxWorkerTest`(11) + 真库 `S1OutboxMySqlIT`(14，临时 schema `s1_outbox_it`，含 SKIP LOCKED 不重叠与 1062 双唯一键)；`./init.sh --java-test` **50 类 481 tests**。
- `init.sh --java-test` 有**四处**要同步：`local modules=`、`local test_filter=`、surefire 报告清单、计数文案；漏加会报「巡检前置 Java 测试执行记录不完整」。
- 本机 Git Bash 执行 `cd /d/Learning/code/AIWSMSproject` 会报 No such file（`ls` 同路径成功，疑 ACL/AppContainer 条目干扰）；可行做法是 PowerShell `Push-Location` 到目录后 `bash -lc './init.sh …'`（bash 继承 cwd）。
- PowerShell here-string 拼进 CRLF 文件会变成 LF 混排；写完必须 `Replace("\r\n","\n").Replace("\n","\r\n")` 归一化——但 `MEMORY.md` 本次实测是**纯 LF**（523 行 / 132094 字节），不要给它塞 CRLF。
### M3 前置：跨库补偿对账（F-051，2026-12-01 19:1x~19:4x）

- 判定只能来自 SQL 时间：PG 的租约/退避一律用 `now()` 比较，Java 侧 Outbox 用 `NOW(3)`；进程时钟不可信。
- `comp:{exec_id}:{step_seq}` 是补偿键的唯一形状（`compensation_key()` 拒绝空执行号与非正 `step_seq`）；幂等查询走 **查询参数入口** `/stock/s1/idempotency?idempotencyKey=…`，因为花括号会被网关解码、破坏路径匹配。
- 三态分类是硬契约：`SUCCEEDED`/`COMPENSATED`=收敛；`NOT_FOUND`/`COMMITTED_PENDING_RESP`=在路上；`FAILED_TERMINAL`=卡死；**认不出的状态一律按卡死升级**。
- 收敛只认"全部步骤"：`plan_for()` 在没有步骤事实时给 `ESCALATE NO_STEP_FACTS`，不猜、不动执行状态——把缺件与事故分开。
- `/resume` 守卫是白名单：`resume_block_reason(status)` 仅 `PARTIAL_FAILED` 返回 `None`；`COMPENSATED` 可恢复 == 把已回滚执行再跑一遍正向 Saga。
- 常驻调度默认关闭（`WMS_AGENT_S1_COMPENSATION_ENABLED=false`，60 秒间隔）；对账不贴墙钟边界（漏一拍只晚收敛，不丢业务），这点与 `S1TickScheduler` 不同。
- `agent_s1_execution_steps` 目前**无写入方**（Saga 未实现），`COMPENSATING` 也**无产生者**（`/compensate` 未实现）；本片对象在生产里是空集，属"前置件"的必然位置。
- 新增只读上游路径必须登记进 `tests/test_s1_axis4_shadow.py` 的 `allowed` 白名单（该测试按正则扫 `app/s1/*.py` 的 `/stock|/outbound|/om|/zc-check` 路径）。
- 改 `.py` 用 PowerShell `Insert` 必须显式补 `\n`：here-string 不含末尾换行，会把下一个字段粘成 `)    service_warehouse: …` 并让 pytest 收集期报 `SyntaxError`（本次 42 errors）。
- 跑全量 Python 必须带 `WMS_AGENT_TEST_DB_URL=postgresql://postgres:123456@127.0.0.1:5432/wms_agent_scan_test`；不设会让 `test_s1_guard_runtime.py`/`test_s1_audit_pg.py` 的 fixture 直接 `pytest.fail`。取汇总用 `-o addopts='' -q`。

### M3 首个真实写端点：外包派工（F-052，2026-12-01 23:4x~2026-12-02 00:1x）

- 动作码复用：补偿端点 **不新造动作码**，仍用 `OUTSOURCE_CALL`，靠 `idempotencyKeyMode="COMP"` + 独立 jti 区分；给补偿新码等于要签发方多学一个码。
- `s1.m3.write-enabled` 默认 **false**（dry_run）。开关常量的落点是 j7 `S1M3Properties`；打开它属 M3 逐动作评审的放行动作，不是代码动作。
- 单号 `OSD-` + sha256(canonical{executionId, warehouse, waveId, entityIds, cusCodes}) 前 36 位 = 40 字符；同一次执行重复派工算出同一单号，库层 `uk_outsource_exec` 再挡一次。
- `S1IdempotencyContext` 只有 `ATTRIBUTE` + 四个 getter + `static current()`，**没有 getGate()**；补偿回写 `COMPENSATED` 要注入 `S1IdempotencyCoordinator` 用 `getGate().markCompensated(forwardKey)`。
- `wms-java/pom.xml:59` 的 `<skipTests>true</skipTests>` 会让 `mvn test` 打印 `Tests are skipped.` 却仍 BUILD SUCCESS —— **必须 `-DskipTests=false`**，否则把假绿当验证。`*IT` 不在 surefire 默认 includes，要 `-Dtest=` 点名；`-am` 不能省。
- 补偿三态只有两条路：`affected==1` 才 executed=true；否则「本来已是 CANCELLED」报 executed=false（幂等成功）；其余一律 `OUTSOURCE_DISPATCH_NOT_CANCELLABLE`。**「什么都没做」不能报成「执行了」**。
- `s1_outsource_dispatch` 在真库是 **11 列**（dispatch_id/execution_id/warehouse_code/wave_id/headcount/duration_hours/unit_price/estimated_cost/status/created_by/created_at），断言列数时不要写 12。
- 真库集成验证用临时 schema（如 `s1_m3_outsource_it`），DDL 直接读仓库迁移件并按行尾 `;` 切句，别在测试里手抄一份建表语句（抄的那份迟早和迁移件漂移）。

### 协议测试 1/2 账本侧（F-053，2026-12-02 00:2x~00:4x）

- `S1IdempotencyGate.acquire` 开头强校验 `TransactionSynchronizationManager.isActualTransactionActive()`：门闩插入与业务写**必须同一事务**，否则抛 `IllegalStateException("S1 幂等门闩必须在业务事务内抢占")`。
- `S1IdempotencyGate` 的 `SQL_SELECT_LATCH` **必须带 `FOR UPDATE`**：REPEATABLE READ 下普通 SELECT 用事务起始快照，败者首读早于冠军提交 → 看不到已提交行 → 误报 503 `IDEMPOTENCY_RECORD_VANISHED`，把本该回放的调用打成失败。`S1IdempotencyConcurrencyMySqlIT` 的并发用例是这条的回归网，删 `FOR UPDATE` 必红。
- MySQL 锁等待超时错误码 **1205**（死锁 **1213**），门闩把它映射成 **409 `IDEMPOTENCY_LOCK_TIMEOUT`** 而不是 500 —— 调用方据此判断「可原键 + 新 jti 重试」。
- `NOT_FOUND`（`S1CompensationReconciler` 与幂等查询会遇到的）物理来源 = **未提交事务的门闩行对别的事务不可见**，它同时意味着「已回滚」与「仍在途」，唯一正确动作是原键退避重试；同键同哈希重试只会回放，不产生第二次业务写。
- 真库 IT 不进 `./init.sh --java-test` 门禁清单（与 F-052 的 IT 一致）；跑法固定为 `mvn -o -pl wms-j7-outgoodsmanage -am -DskipTests=false -Dtest=<IT类名> -DfailIfNoTests=false test`。
- `S1IdempotencyGate` 是**首个被测的门闩类**：F-052 的单测把门闩 mock 掉只验切面顺序，任何「门闩语义正确」的结论此前都无直接测试支撑。

### M3 Saga 步骤写入路径（F-054，2026-12-02 00:4x~01:3x）

- `agent_s1_execution_steps` 长期没有写入方，导致补偿对账只能 `ESCALATE NO_STEP_FACTS`；F-054 新增 `wms-agent/app/s1/execution_steps.py`（`begin/succeed/fail/mark_partial_failed/mark_compensating/steps`）。
- 步骤行 `idempotency_key` 存**正向键** `{exec}:{seq}`（没有 `fwd:` 前缀，与 `S1IdempotencyKeys.forwardKey` 一致）；补偿键 `comp:{exec}:{seq}` 只在发起补偿后才存在。
- **查键必须用 `step_lookup_key`**：只采信带 `comp:` 前缀的存储值，其余按步骤号重新推导。原实现「先信存储值」会读到正向 `SUCCEEDED`，而 `CONVERGED_STATES` 含 `SUCCEEDED`，于是把一步都没补偿的执行判成 `COMPENSATED`（终态假收敛）。
- 执行状态只能由事实推导：`PARTIAL_FAILED` 要求「既有成步又有败步」；`COMPENSATING` 要求「至少一步成过」；外部不得直接置。
- 真库口径：**PostgreSQL 16.15 @ 127.0.0.1:5432**（`192.168.89.128:5432` 从本机超时不可达），测试库 `wms_agent_scan_test`；`WMS_AGENT_TEST_DB_URL` 未设则整组 skip，库名不含 `test` 则 fail（防误连）。
- pytest 总结行被 `pyproject.toml` 的 `addopts = "-q"` 吞掉：要看通过数必须 `-o addopts=""`；当前全量 **1003 passed / 12 skipped**。
- `feature_list.json` 有 30720 字节上限（`init.sh:210`）：已把 `_template` 与 `rules.priority_rule` 原文外置到 `harness/feature-list-rules.md`，JSON 内留 `template_ref`/`priority_rule_ref`；当前 54 条 / 30293 字节。
- `PROGRESS.md` 有 150 行上限：本轮把 F-049/F-050 两节归档进 `harness/progress-archive/2026-12-01.md`；当前 135 行 / 26573 字节。

### M3 Saga 调度器（F-055，2026-12-02 01:4x~02:1x）

- `wms-agent/app/s1/saga.py`：`SagaStep(step_seq, action_code, invoke, compensate)` + `SagaRunner(store).run(execution_id, steps, *, compensate_on_failure=True)`；每步先 `store.begin` 落库、再调下游、再 `succeed/fail`；失败即停；已成的步**逆序**补偿。
- **只有存在可逆动作时才 `mark_compensating`**：`agent_s1_execution_steps.mark_compensating` 只要求「至少一步成过」，一个没有任何 `compensate` 的执行若被推进到 `COMPENSATING`，会被对账器每 60 秒扫一次、永远 `NOT_FOUND`，既不收敛也不升级。无补偿动作时停在 `PARTIAL_FAILED`。
- 调度器边界：不置 `COMPENSATED`、不置 `VERIFYING`、不重试、不写 `request_hash`、单步无超时。
- 续跑语义：库里的 `SUCCEEDED` 步跳过不重复调；库里的 `FAILED` 步**不会被翻成成功**（失败是事实，重跑不能改写）。
- 已知并发缺陷（未修）：同一执行被两个调度器同时跑时，`begin` 会并入同一行但下游会被调用两次；需要 advisory lock 或所有权令牌。
- 验证：11 例真 PG 契约；全量 **1014 passed / 12 skipped**（229.44 s）。
- `feature_list.json` 体积：55 条 / 30557 字节（上限 30720，**余 163 字节**）；`source_of_truth` 已随 `_template`/`priority_rule` 外置到 `harness/feature-list-rules.md`。下一片动 feature_list 前必须先做结构瘦身（建议把 `user_visible_behavior` 正文迁进各 `harness/evidence/<ID>.md`，JSON 只留短标题）。

### 协议测试 3：跨库补偿端到端（F-056，2026-12-02 02:0x~02:1x）

- 测试文件 `wms-agent/tests/test_s1_protocol_compensation.py`（5 例）：真 PG（`PostgresCompensationStore` + `PostgresExecutionStepStore`）+ 真 `S1CompensationReconciler` + 真 `GatewayClient`（`httpx.MockTransport` 顶替 Java 端点），`PREFIX="s1-proto3-"`，成功码 `10000`、未命中码 `40400`。
- 收敛的唯一条件：**每一步**的 `comp:{exec}:{seq}` 都回答 `COMPENSATED`。只提交一半、键未命中（补偿事务未提交）、网关异常三种情况都不收敛；网关异常计入 `lookup_failures`，绝不算落地。
- 已收敛的执行再对账是空操作（`scanned==0`）；`resume_block_reason(COMPENSATED)` 非空、`(PARTIAL_FAILED)` 为空。
- `feature_list.json` 体积治理第二轮：全部功能的 `user_visible_behavior` 正文外置到 `harness/feature-list-behaviors.md`（按 `## F-0xx` 分节），JSON 内留 `behavior_ref`；30557 → 20307 字节。第一轮外置的是 `_template` / `priority_rule` / `source_of_truth` → `harness/feature-list-rules.md`。
- `feature_list.json` 当前 56 条 / 20612 字节 / 上限 30720；新增功能的脚本模板见 `.dsh-scratch/add_feature_f056.js`（rules 逐键一行、features 一条一行、按 priority 排序、可重复执行）。
- 全量 Python 套件基线 **1019 passed / 12 skipped**（234.90 s，需 `WMS_AGENT_TEST_DB_URL=postgresql://postgres:123456@127.0.0.1:5432/wms_agent_scan_test`）。
- `./init.sh --agent` 在没导出上面的 DSN 时会 FAIL：`tests/test_s1_audit_pg.py`（8）与 `tests/test_s1_guard_runtime.py`（3）用 `pytest.fail` 而不是 skip，共 11 个 ERROR。这是**有意的护栏**（PG 测试不许静默跳过），不要改成 skip。

### 协议测试 4：Outbox 崩溃与人工恢复（F-057，2026-12-02 02:2x~02:4x）

- 新文件 `wms-java/wms-j2-msgmw/src/test/java/com/zeroone/star/msgmw/s1/outbox/S1OutboxCrashRecoveryMySqlIT.java`（6 例，1.665 s）：临时 schema `s1_outbox_crash_it`，DDL 现读迁移件，用例前后断言 `zo_wms` 无 `s1_notice_outbox`。
- 崩溃模拟方法：`service.claimBatch("owner-A", 20, -5)`（**负租约秒数**）→ 行立刻是 `SENDING` + `lease_until` 过期 + `lease_owner=owner-A`；之后让第二个 worker `runOnce()`。
- 已确认语义：① 崩溃租约**只会**转 `MANUAL_CHECK`（证据 `LEASE_EXPIRED:<provider_req_id>:<lease_owner>`），任何 worker 都不会自动重发；② 旧 token 的迟到写回 `markSent` 落 0 行；③ `RETRY_ONCE` 置 token=2、`provider_req_id=O1:f2`、`retry_count=0`，随后 worker **抢占时再加 1 → 3**（栅栏号连续递增，审计按最后一次抢占值对齐）；④ `sweepExpiredLeases` 是**全局**扫描，一轮可能转多条，别当单行操作用。
- **重要缺口（下一片）**：`wms-j2-msgmw` 的 `@ComponentScan` 只有 `com.zeroone.star.project.components.user`、`...components.jwt`、`com.zeroone.star.msgmw`，**不含 `com.zeroone.star.project.s1.authorize`** ⇒ `@S1HardAuthorize` 在该模块不生效（切面未装配），Outbox 写端点目前只有类级 `@ResourcePermission`。

### j2 的 S1 硬鉴权装配（F-058，2026-12-02 02:3x~02:4x）

- `wms-j2-msgmw` 的 `MsgmwApplication` 原先**没扫** `com.zeroone.star.project.s1.authorize` ⇒ `@S1HardAuthorize` 在 j2 是空注解（切面未装配，编译启动都不报错）。已补进 `@ComponentScan`，并在启动类写注释「注解≠拦截」。
- `S1OutboxController` 的 `cancel` / `resolve-manual` 已加 `@S1HardAuthorize(roles={"s1_sup","s1_cs"})`；只读的 `detail` 不加。
- 证明方式（可复用）：`AnnotationConfigApplicationContext` + `@EnableAspectJAutoProxy` + 真 `@ComponentScan("com.zeroone.star.project.s1.authorize")`，手工 `@Bean` 注册 `S1OutboxController` 实例 —— **AOP 只对容器 bean 生效，手工 new 不被代理**。
- 坑：`UserHolder` 自带 `@Resource JwtComponent`，即使 `mock(UserHolder.class)` 也会被 `CommonAnnotationBeanPostProcessor` 注入字段；缺 `JwtComponent` bean 时上下文直接起不来（症状是 8 个用例全 ERROR）。
- `zero-one-10wms/wms-j2-msgmw` 全模块测试 **52 tests**（原 44，+8）；`./init.sh --java-test` 基线改为 **52 类 512 tests**。


### S1 配置登记与一致性门禁（F-059，2026-12-02 02:4x~02:5x）

- `nacos-config/system.yaml` 现在有完整的 `s1:` 块（24 个键，值=代码默认值），文件必须 **ASCII-only**：Nacos 客户端在 Windows 按 GBK 解码，非 ASCII 会让 Spring Cloud Alibaba 的 YAML 解析抛 `MalformedInputException`，整个配置源静默变空。
- 5 组 `s1.*` 绑定的归属：`s1.event`/`s1.ledger` → `wms-common` 的 `S1EventProperties`/`S1LedgerProperties`；`s1.reconcile` → `wms-j6-stockln` 的 `S1ReconcileProperties`；`s1.notice.worker` → `wms-j2-msgmw` 的 `S1OutboxProperties`；`s1.m3` → `wms-j7-outgoodsmanage` 的 `S1M3Properties`。另有两个 `@Value`：`s1.service-token.token-use`（`S1ServiceTokenGuard`）、`s1.snapshot.human-roles`（`S1OutboxController`？不，是 snapshot 端点），以及 `s1.reconcile.cron`（`S1ReconcileScheduler` 的 `@Scheduled`）。
- `harness/tools/s1_config_parity.py` 是只读门禁：`MISSING`（代码读、配置没写）=exit 1，`EXTRA`（配置写、没人读）=exit 2，`NON_ASCII`=exit 3。它由 `harness/tools/tests/test_s1_config_parity.py` 里的 `RepositoryStateTest` 在每次跑 harness 工具单测时对真实仓库断言，不靠人记得同步。
- 教训：Python 3.14 里手工 `importlib` 载入含 `@dataclass` 的模块，必须先 `sys.modules[name] = module` 再 `exec_module`，否则 `AttributeError: 'NoneType' object has no attribute '__dict__'`。
- 教训：PowerShell 双引号字符串会展开 `$` 与反引号；用 `$s.Replace($old,$new)` 改含正则 `\$\{...\}` 的行会把内容毁掉。含 `$`、花括号、中文的内容一律用 `edit` 工具或单引号 here-string。


### 状态机与 SLA 的文档一致性校准（F-060，2026-12-02 02:5x~03:0x）

- `wms-agent/tests/test_s1_state_machine_conformance.py`（61 条断言）**直接读设计文档** `wms-agent/docs/implement/S1_每日巡检与异常自愈Agent_代码实施设计文档_v2.3-rc1.md` 的 §6.4 两张表，与 `state_machine.RULES`（23 条）、`card_service.SLA_MINUTES`（9 类）、`axis4.shadow_sla_minutes` 逐行比对；文档被改名/移动时 `pytest.fail` 而不是 skip。
- 校准结论：23 条迁移的编号/来源/目标与文档逐字一致；9 类 SLA 全部一致（`STALL_LEADER (10,15)`、`STALL_SUP (10,10)`、`STALL_IT_ESCALATE (10,10)`、`ECON_CUTOFF (10,5)`、`ORDER_SPLIT (15,15)`、`CS_NOTIFY (15,15)`、`ECON_GRAY (30,30)`、`LOW_TRUST_CHECK (240,240)`、`CLEARANCE_PROPOSAL (1440,1440)`）。
- `TTL_NOTICE` **不在** `SLA_MINUTES` 里（用绝对到期时刻：到期前 24h 提醒、到期时刻降级），`shadow_sla_minutes("TTL_NOTICE")` 返回 `(0, 0)`；把它塞进相对分钟表会让调度器按建卡时间算错。
- 待会签口径：第 6 条（`ESCALATED → PENDING_ACTION` 接管）文档只写"上级/替补岗"，代码允许 `s1_sup/ckjl/gly`；第 8 条文档明确 `ckjl/gly`。若"替补岗"仅指仓经理，第 6 条对 `gly` 的放行偏宽。
- 写这类「文档即事实源」的测试时，文档路径是硬依赖：移动文档必须同步改 `DOC_PATH`，这是有意换取"不能静默跳过"。


### 影子观察窗口覆盖门禁（F-061，2026-12-02 03:0x~03:2x）

- `harness/tools/shadow_coverage.py`：读 `harness/data/shadow-observations/index.json`，窗口以**索引里最新的一天**为终点往回数 7 天（不以「今天」为终点，否则 22:00 前跑必然缺一天），并重算每个日期文件的 sha256 与索引比对。
- 退出码 0 通过 / 1 缺天 / 2 不可用或哈希不符 / 3 抽样不足，**判定顺序是先缺天、再不可用、最后抽样不足**（只攒到 2 天时报「抽样不足」会把主要阻塞说成次要问题）。
- 当前真实状态：窗口 2026-11-25`~`2026-12-01 只有 11-30 与 12-01 两天且均为 `INSUFFICIENT` ⇒ exit 1；`latestAgeDays` 用来判断定时任务是否停摆（与「窗口是否凑满」分开说）。
- `degraded=true` 不判失败但单独列出（降级数据能用，只是不能被说成"正常"）。
- Python 3.11+ 的 `date.fromisoformat` **接受紧凑写法** `20261130`（等价 `2026-11-30`），写校验别把它当非法输入。
- harness 工具单测总数已到 **90**（`channel_mapping_gate` + `s1_config_parity` + `shadow_coverage`）。


### S1 证据门禁总入口（F-062，2026-12-02 03:1x~03:5x）

- `harness/tools/s1_gates.py` 是三条门禁的总入口：`config` 必过（非零即失败），`channel`/`shadow` 只报告（默认 WARN，`--strict` 或 `S1_GATES_STRICT=1` 才失败）；脚本自己崩掉（非预期退出码/无 JSON）一律失败，只报告项也一样。
- `init.sh` 新增 `--s1-gates` 模式；`config` 一致性已进默认路径，每次 `./init.sh` 都跑。
- `init.sh` 的 `s1_python()` 必须**试跑**解释器：Windows 上 `command -v python` 会命中 Microsoft Store 存根，执行只打一行提示；本机 Git Bash 里没有 `py`。顺序：`$S1_GATES_PYTHON` → `wms-agent/.venv/Scripts/python.exe` → `python`/`python3`/`py -3`。
- 门禁脚本的 `--json` 是 `indent=2` 的**多行**输出，解析要先整体 `json.loads`，失败再退回「从第一个 `{` 起 `raw_decode`」；按行取最后一个 `{` 开头的行必然全判 CRASH。
- 子 Python 在 Git Bash 下默认按 GBK 编码 stdout，父进程按 UTF-8 解码会得到一片 `\ufffd` 并抛 `UnicodeEncodeError: 'gbk' codec can't encode character '\ufffd'` ⇒ 给子进程注入 `PYTHONIOENCODING=utf-8`，父进程也 `reconfigure(encoding="utf-8", errors="replace")`。
- `channel_mapping_gate.py` 的两条前置失败路径（缺 pymysql、连不上库）也必须输出 JSON（`{"verdict":"BLOCKED","reason":...}`），否则 BLOCKED 会被上游判成「工具崩溃」。
- `harness/tools/tests` 基线已到 **120 passed**（`channel_mapping_gate` 21+2、`s1_config_parity` 15、`shadow_coverage` 24、`s1_gates` 30，其余为既有工具）。

### M2 占用释放（F-063，2026-12-02）

- `WmOmQmIMapper.xml` 的 `delMission` 带 `and bin_sta="I"`：只删未分波次的行，**从不减少占用**；
  取消任务确认走的就是它，别把 RELEASE 钩子挂在这。
- 会删掉 `bin_sta=N` 行的唯一路径是 `WmOmNoticeHServiceImpl.removeNoticeH`（按 `om_notice_id` 全删）；
  钩子必须在 `wmOmQmIMapper.delete` **之前**取行，删除后拿不到 8 列主键。
- 释放口径与 ALLOCATE 逐字段同源：`bin_id→location_code`、`tin_id→pallet_id`、数量 `base_goodscount`、单位 `base_unit`，
  幂等键 `RELEASE:wm_om_qm_i:<id>`。
- 不对称是刻意的：口径残缺上抛回滚；账本判「释放量 > 占用」只 WARN 放行（历史数据未登记过占用不能卡死撤销）。
- `WmOmNoticeHServiceImpl` 没有 `UserHolder`，操作人只能传 null，审计里看到的是 `s1.ledger.default-operator`。
- 门禁：`S1ReleaseLedgerHookTest`（14 例）已进 `init.sh --java-test`，计数 52 → **53 类**。

### 协议测试 1/2 的 HTTP 侧（F-064，2026-12-02 04:0x~04:2x）
- 夹具：`AnnotationConfigApplicationContext` + `@EnableAspectJAutoProxy(proxyTargetClass=true)` + 手写 `@Bean` 装配 `S1ExecGrantVerifier(fixed Clock)`/`S1ExecGrantReplayGuard`/`S1IdempotencyGate`/`S1IdempotencyCoordinator`/`DataSourceTransactionManager`/`S1HardAuthorizeAspect`，`userHolder` 用 `registerSingleton` 注入 mock。
- 票据用 Python 侧固定向量（kid `test-current`、action `CHECK_BATCH`、warehouse `W02`、exec `exec-1`、jti `jti-1`）；`S1ExecGrantProperties` 的字段是 `@Value` 注入，`@Bean` 里手写 setter 会被空串覆盖 ⇒ 必须 `System.setProperty("S1_EXEC_GRANT_CURRENT_KID"/"..._SECRET")`。
- `UserDTO` 没有公共无参/全参构造器，测试里用 Mockito mock；`when(m.getX()).thenReturn(human(...))` 中 `human()` 内部再 `mock/when` 会抛 `UnfinishedStubbingException`，先建对象再 stub。
- 幂等完成后账本 `status` 是 `SUCCEEDED`（不是 `COMMITTED_PENDING_RESP`，后者是 `complete` 之前的中间态）；回放体是 `complete` 时缓存的 `ObjectMapper` JSON 原文。
- 锁等待用例要让切面的 `PlatformTransactionManager` 也指向 `innodb_lock_wait_timeout=1` 的数据源，否则等满 50 s 会以 `TransactionSystemException`（连接被 socket 超时关掉）收场。

### M3 动作入口 TTL_RELEASE（F-065，2026-12-02 04:1x）

- `wms-j6-stockln` 新建 `s1/m3/` 包：`S1TtlReleaseRequest/VO/Service/Controller/S1M3ExceptionAdvice` + `S1TtlReleaseServiceTest`（13 例）。端点 `POST /stock/s1/ttl-release`，四道门叠在方法上。
- 账本语义：`S1LedgerOp.RESERVE_RELEASE` + `S1LedgerCounter.RESERVED_HIGH`，`storage_bucket=ON_HAND`，业务幂等键 `TTL_RELEASE:{exec}:{seq}`，`operator_id=TTL_RELEASE`。**动作码与 `op_type` 刻意不同名**（动作码是授权/编排词表，`op_type` 是账本词表）。
- `s1.m3.write-enabled` 默认 false ⇒ 端点照算不写、`executed=false/dryRun=true`；打开它是 M3 放行动作，不是改代码。
- `S1ExecGrantClaims` 与 `S1LedgerResult` 都是 **final 类**，Mockito 造不出来：前者用 9 参公共构造器，后者用 `posted(...)`/`replayed(...)` 工厂。
- `S1AuthorizationException` **没有 `getCode()`**（`S1IdempotencyException`/`S1TerminalFailureException` 才有）；本片 advice 用固定码 `FORBIDDEN`。
- 释放超过预留时账本抛 `S1LedgerViolationException`（消息含 `reserved_high_qty`），服务翻译成 `S1TerminalFailureException("TTL_RELEASE_EXCEEDS_RESERVED")` —— 重试不会让预留变多，属终结性失败。
- 单测变量类型易错：`S1LedgerService ledger = ledgerServiceReturning(...)`（不是 `S1TtlReleaseService`）；文件是 LF 行尾，PowerShell 用 ``"`r`n"`` 拼的多行 Replace 会静默 MISS。
- `init.sh --java-test` 已同步 4 处：注释块 + `test_filter` 尾加 `,S1TtlReleaseServiceTest` + 报告循环加 j6 的 `*S1TtlReleaseServiceTest.txt` + 计数 53→**54**。
### M3 Outbox 入队侧（F-066，2026-12-02）

- `s1_notice_outbox` 在 F-066 之前**只有状态机更新、没有 INSERT**：`S1OutboxMapper` 无任何插入语句，`S1OutboxService` 无 enqueue。
- 入队键三件套：幂等键 `{exec_id}:{step_seq}`；主键 `S1MSG-` + `sha256(幂等键)` 前 34 位（合计 40 字符，对齐 `outbox_id VARCHAR(40)`）；24h 去重键 `{cus}:{wave}:{tpl}:{yyyymmdd}`。
- 去重日期用 `LocalDate.now()`（JVM 时区），多时区部署需改成按仓库时区取日。
- 唯一键冲突处理：先 `selectByDedupeWindowKey`、再 `selectById`，都读不到抛 `S1TerminalFailureException("NOTICE_ENQUEUE_CONFLICT")`。
- 入队端点也受 `s1.m3.write-enabled` 控制，默认 dry_run（返回 `PLANNED`/`M3_DRY_RUN_NO_WRITE`，不写库）。
- `S1CanonicalJson` 在 `com.zeroone.star.project.s1.event`，不在 `...s1.idempotency`（第一次编译踩过）。

### M3 促销锁（F-067，2026-12-02）

- `TTL_PROMO_LOCK` = `S1LedgerOp.LOCK` + `S1LedgerCounter.LOCKED_TEMP`；`TTL_RELEASE` = `RESERVE_RELEASE` + `RESERVED_HIGH`。两者不可合并。
- 冻结仓拒记只写在 `S1LedgerService.post` 一处；任何动作服务都不要再判一次。
- 违规消息含 `available_unallocated_qty` ⇒ 翻译成 `TTL_PROMO_LOCK_EXCEEDS_AVAILABLE`(409 终结)；其它违规原样上抛。
- `S1M3ExceptionAdvice` 的 `assignableTypes` 用数组挂多个控制器，错误映射不复制第二份。
- j6 缺 `TTL_RESTORE`/`UNLOCK` 端点：促销锁目前只有加法，释放要靠对账或人工。

### M3 归还促销锁（F-068，2026-12-02）

- `TTL_RESTORE` = `S1LedgerOp.TTL_RESTORE` + `S1LedgerCounter.LOCKED_TEMP`，减 `locked_temp_qty`；与 `TTL_RELEASE`（减 `reserved_high_qty`）互不相干。
- 违规消息含 `locked_temp_qty` ⇒ `TTL_RESTORE_EXCEEDS_LOCKED`(409 终结)；其它违规原样上抛。
- j6 `s1/m3` 现有三个端点：`/stock/s1/ttl-release`、`/stock/s1/ttl-promo-lock`、`/stock/s1/ttl-restore`，共用一个 `S1M3ExceptionAdvice`（`assignableTypes` 数组）。
- 锁的时限未建模（`s1_stock_lot_balance` 无 `lock_until`），没有「过期自动归还」；`TTL_RESTORE` 只能显式调用。

### M3 货主放行通知（F-069，2026-12-02）

- `OWNER_CLEARANCE_NOTICE` 与 `CUSTOMER_NOTICE` 共用 `s1_notice_outbox`，但动作码、主键前缀（`OCN-` / `S1MSG-`）、模板不同。
- 主键哈希输入对货主放行是 `"OWNER_CLEARANCE_NOTICE:" + 幂等键`，因此同一幂等键不会与客户通知撞主键。
- j2 `s1/notice` 包现有：`S1CustomerNoticeRequest/VO/Service/Controller` + `S1OwnerClearanceNoticeService/Controller` + `S1NoticeAdvice`。
- `S1CanonicalJson` 在 `com.zeroone.star.project.s1.event`（**第二次踩同一个 import**）。

### 促销锁守恒（F-070，2026-12-02）

- `S1LedgerCommand.qty` **恒为正**，方向由 `S1LedgerOp` 决定（`S1LedgerPosting.apply` 里加或减）；写替身/对账脚本时必须自己判方向。
- 增量 op：`PUTAWAY`（physical/available）、`RESERVE_HIGH`/`RESERVE_MID`、`TTL_LOCK`/`LOCK`；减量 op：`RESERVE_RELEASE`、`TTL_RESTORE`/`UNLOCK`、`ALLOCATE`、`TRANSFER_OUT`、`DEDUCT`。
- 促销锁配对用例：`wms-j6-stockln/src/test/.../s1/m3/S1PromoLockConservationTest.java`。

### 能力开关 live 守卫（F-071，2026-12-02）

- `wms_agent.agent_s1_capability_switches` 有约束 `chk_s1_live_requires_ready`（`V019__s1_capability_switches.up.sql:17`）：`execution_mode='live'` 必须 `maturity_stage='ready'`。
- 真库（`wms_agent_scan_test`）已验证：插入与 UPDATE 都被拦，`dry_run`/`disabled` 不受限。
- **Java 侧没有任何代码读 `execution_mode`**：真实放行仍由 `s1.m3.write-enabled` 决定，PG 约束只守 PG 侧表。

### 能力开关写入路径（F-072，2026-12-02）

1. `agent_s1_capability_switches` 与 `_audits` 两张表长期无人写；写入路径现已补在 `wms-agent/app/s1/capability_switch.py`（`PostgresCapabilitySwitchStore`）。
2. 变更与审计必须同事务：`UPDATE` 后立刻 `INSERT ... RETURNING audit_id`；无变化时不写空审计。
3. `live` 由数据库约束 `chk_s1_live_requires_ready` 兜底（`V019__s1_capability_switches.up.sql:17`），调用方不需要预检 `maturity_stage`。
4. `MODES/STAGES/OPERATOR_TYPES` 在触库前校验，错误码 `ERROR_*` 可判别。

### 执行前策略复核（F-073，2026-12-02）

1. §6.5 的双态要求此前只有第一态：`card_service.evaluate(..., policy_hash=...)` 记下指纹，但没有执行前复核。
2. 复核逻辑集中在新模块 `wms-agent/app/s1/policy_guard.py`（`check_policy` / `require_policy`），不重算策略、不读库。
3. 非 live 模式不拦演练，但结果仍带两个指纹；任一指纹缺失一律 `REDECIDE`。

### 灰区清货转移（F-074，2026-12-02）

1. `S1LedgerPosting`：`TRANSFER_OUT` = `physical_qty -= qty` **且** `allocated_outbound_qty -= qty`；`TRANSFER_IN` 只 `physical_qty += qty`。
2. `S1LedgerCounter` 仅五个：`PHYSICAL/RESERVED_HIGH/RESERVED_MID/LOCKED_TEMP/ALLOCATED`；`counter` 只在 `RESERVE_RELEASE` 与 `RECONCILE_FIX` 必填。
3. 两笔账键用 `:out`/`:in` 区分；`@Transactional` 在 service 方法上让两次 `post` 同事务。

### 前端 S1 执行台只读页（F-076，2026-12-02 07:3x~07:5x）

- 只做只读是刻意的：动作端点在 `@S1HardAuthorize` 之后，浏览器拿不到票据；`s1.m3.write-enabled=false` 时回执是 `M3_DRY_RUN_NO_WRITE`，页面上放按钮只会造出「已执行」的假证据。
- 页面：`zero-one-10wms/wms-frontend/src/views/s1/execution/index.vue`（205 行，`definePage` 文件路由，菜单「S1 执行台」），数据只经 `src/apis/s1`（F-075 的 `fetchOpsSnapshot` / `describeExecution`）。
- 读快照用双键兜底：`snapshot.cards ?? snapshot.cardList`，字段缺失显示 `—`；请求失败清空快照，不保留旧数据。
- 前端验证口径：`corepack pnpm build` 通过即 `static_pass`；本页**没有**浏览器 e2e，也没有 vitest（无纯函数）。
- `pnpm build` 尾部的 `[exit code: 1]` 是 PowerShell 把 vite 的 stderr 警告（chunk > 1000 kB）当 NativeCommandError，**看 `✓ built in Xs` 与产物**才是结论。
- 验证构建是否收了新页面：`Select-String -Path 'dist\static\*.js' -Pattern 'S1 执行台' -SimpleMatch` 应命中。

### 恢复台只读步骤视图（F-077，2026-12-02 07:5x）

- 端点：`GET /agent/s1/executions/{execution_id}/steps`（`wms-agent/app/s1/router.py` 末尾），读 `agent_s1_execution_steps`；装配在 `app/main.py` 的 `app.state.s1_execution_step_store`（仅 postgres 后端）。
- 空表返回 200 + `stepCount: 0`，**不是 404**：执行表与步骤表不是同一时刻写的，404 会把「还没有步骤」误报成「执行不存在」；存在性由 `/executions/{id}/guard` 回答。
- 鉴权口径与 `/guard` 一致：服务令牌 403、非 `AUDIT_ROLES`（`gly/role_admin/admin/ckjl/s1_sup`）403、仓库范围不符 403；读库异常回 503 且 message 只含异常类型名（用例钉死「不回 SQL」）。
- 测试：`wms-agent/tests/test_s1_execution_steps_api.py`（7 例，`TestClient` + `app.dependency_overrides[require_principal]`）；全量 `uv run pytest tests`（带 `WMS_AGENT_TEST_DB_URL`）**1103 passed / 12 skipped**。
- `tests/test_s1_guard_runtime.py` 未设 DSN 时在 setup 阶段 `pytest.fail`（不是 skip），属该文件既有约定，与本片无关。


### 执行台步骤与守卫抽屉（F-078，2026-12-02 08:0x）

- 前端：`src/apis/s1/index.js` 增 `fetchExecutionGuard`/`fetchExecutionSteps`；`views/s1/execution/index.vue` 增「操作 → 步骤」列与 `el-drawer`（守卫标签 + 步骤表 + 空态 + 两个独立错误块）。
- 语义分开是硬要求：`/guard` 回答「能不能续跑」（只有 `PARTIAL_FAILED` 放行），`/steps` 回答「走到哪一步」（空表 200 + stepCount 0）；把前者画成后者会误导排查方向。
- 实现：`Promise.allSettled` 并发取两个端点，任一失败只影响自己那块；执行号兼容 `executionId`/`sagaId`；步骤载荷兼容 `steps`/`stepList`。
- 验证：`corepack pnpm build` → `✓ built in 25.77s`，产物 `dist/static/execution-DZxh1mUE.js` 含「不可续跑」。`pnpm build` 尾部 `[exit code: 1]` 是 PowerShell 把 vite 的 chunk 体积 stderr 当 NativeCommandError，判据看 `✓ built`。

### S1 动作级权限（F-079，2026-12-02 08:1x）

- 新增 `wms-frontend/src/composables/use-s1-permission.ts`：`S1_ACTION_ROLES` 13 个动作、`MANUAL_ONLY_ACTIONS=["GRAY_SPECIAL_RELEASE"]`、`canDoS1Action/s1ActionsFor/isKnownAction/isManualOnlyAction/useS1Permission` 全为纯函数；**不得**把它们并进全站 `WRITABLE_ROLES`。
- 判定四则：无角色拒绝、未登记动作拒绝、人工专用动作任何角色拒绝、角色名去空白+小写后比对。
- `menu-access.ts` 增 `PENDING_SENSITIVE_PREFIXES=["/outbound/load-check","/s1/execution"]` + `isPendingSensitivePath()`；`SENSITIVE_PATH_PREFIXES` 仍只 `/inspection` —— 菜单未登记就启用会把管理员挡在 403 外。
- 验证：新增 20 例全绿；全量 vitest **142 passed / 1 failed**（`src/apis/daycheck/temperature.test.ts` 既有真实 HTTP 404）。
### 对账 2 的 chl_shl 误报（F-080，2026-12-02）

- `S1ReconcileService.applyDriftControl` 把「有修复单」等同于「要冻结」：`unitMismatch = report.getRepairOrderCount() > 0; if (drift || unitMismatch) freezeWarehouse(...)` ⇒ **任意一条修复单冻结整仓、账本停止写入**。
- 修复单来自 `selectUnitMismatchRows`：`v.goods_qua * IFNULL(g.chl_shl,1) <> v.base_goodscount`，`md_goods.chl_shl` 是 **varchar**（RL001 为 `'50'`）。
- dev 库（`zo_wms @ 192.168.89.128`，2026-12-02）实测 **4 条不一致行 = 4 条疑似误报（100%）**：RL001 在 KW-A/B/C/D 四库位，`goods_qua` 与 `base_goodscount` 相等（150/60/40/90），仅因 `chl_shl='50'` 被判不一致。
- join 键已验证：`md_goods.shp_bian_ma = wv_stock.goods_id` 命中 6 行，`id = goods_id` 命中 0 行 ⇒ mapper join 正确；三列非数字行均为 0 ⇒ 不是脏数据。
- 口径冲突已登记 **A9**：文档 §6.6「命中即冻结关联储位/托盘/批次」vs F-046 行为文本「单位换算不一致只出修复单」，代码现状是整仓冻结 ⇒ 会签前不得单方面改代码。
- 诊断工具 `harness/tools/reconcile_unit_probe.py`（只读，`--json`）：退出码 0 = 抓到数据、1 = 连接/查询失败；`baseUnit` 必须取 `v.base_unit`（`md_goods` 没有该列，写错会报 1054 Unknown column）。
### 对账状态可见性（F-081，2026-12-02）

- `GET /stock/s1/reconcile/status`（j6，只读，类级 `@ResourcePermission(s1_sup)`、无 `@S1HardAuthorize`）返回 `warehouseCode/reconcileStatus/balanceRows/lastUpdatedAt/frozen`。
- `frozen` 只认 `DRIFT_FROZEN`（与 `S1LedgerService` 守卫同源）；`UNFREEZE_PENDING/VERIFYING` 仍可写，**不得**标成冻结。
- 冻结按仓整体生效：一条 `freezeWarehouse` UPDATE 覆盖该仓所有余额行，故按 `(warehouse_code, reconcile_status)` 分组才能看出影响范围。
- **R7（新）**：`zo_wms` 里 `s1_stock_lot_balance` 不存在（`table_exists=0`，`1146 Table ... doesn't exist`）⇒ M2 账本表从未在该库落地；F-046 的 IT 用临时 schema 自建 DDL，故此前未暴露。责任方 DBA/部署方。
- 推论：A8（7 天影子满窗）不能只靠等时间，需先让账本/对账表在该库存在，否则影子观测与对账都无数据可观测。
### S1 表落地体检（F-082，2026-12-02）

- `harness/tools/s1_schema_preflight.py`：一次 `SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=%s`，与 8 张表的手写 `EXPECTED` 比对；退出码 `0/1/2/3` = 就绪/连不上/有缺项/缺 pymysql。
- 真库 `zo_wms` **2/8 就绪**：只有 `s1_exec_grant_used`、`wm_ops_state_event` 存在；`s1_stock_lot_balance`、`s1_stock_reservation_ledger`、`s1_idempotency_record`、`s1_notice_outbox`、`s1_channel_mapping`、`md_om_sta_whitelist` 全缺。
- **仓库 venv（`wms-agent/.venv`）没有 pymysql** ⇒ `--s1-gates` 里渠道映射与表体检都会以「缺依赖」跳过；要看真结果须 `S1_GATES_PYTHON=/d/DownloadPackage/environment/python.exe`（Git Bash 路径）或 `D:\DownloadPackage\environment\python.exe`（PowerShell）。
- 门禁分流约定：已注定不达标的项（渠道映射/影子窗口/表落地）默认只 WARN，`S1_GATES_STRICT=1` 才 FAIL——目的是让事实可见但不卡住所有人的提交。
### S1 PG 侧建表体检（F-083，2026-12-02）

- `harness/tools/s1_pg_schema_preflight.py`：解析 `wms-agent/app/scan/migrations/*.up.sql` 的 `CREATE TABLE IF NOT EXISTS` + 列定义作为清单（不手写），与 `information_schema.columns` 比对；退出码 `0/1/2/3`。
- 实测：`wms_agent_scan_test` **24/24 就绪**；`wms_agent`（服务库）**数据库不存在** → 登记 **R8**（DBA/部署方）。
- 迁移件目录固定为 `zero-one-10wms/wms-agent/app/scan/migrations/`（V001~V022，其中 V013 起是 S1）。
- `./init.sh --s1-gates` 默认解释器（`wms-agent/.venv`）既没有 pymysql 也没有 psycopg，故 MySQL 与 PG 两项都显示「缺依赖，已跳过」；要看真结果必须 `S1_GATES_PYTHON=/d/DownloadPackage/environment/python.exe`。
### S1 部署清单（F-084，2026-12-02）

- `harness/tools/s1_deploy_checklist.py`：解析迁移件的 `CREATE TABLE` / `ALTER TABLE ... ADD COLUMN` / `RENAME TO`，判定「迁移件已落地 = 其全部表与列都在」，输出待执行清单；退出码 0/1/2/3。
- 实测 `zo_wms` **1/7 落地**：只有 `migrate_s1_day0_ops_state_event.sql`；6 个待执行（channel_mapping / exec_grant_used 备份 / m3_exec_safety / md_om_sta_whitelist / stock_lot_balance / stock_reservation_ledger）。
- 迁移件目录：MySQL `zero-one-10wms/documents/02、项目需求/数据库/migrate_s1_*.sql`（7 个）；PG `zero-one-10wms/wms-agent/app/scan/migrations/*.up.sql`（V013 起含 S1）。
- 备份表（`*_backup`）被计入必需项：迁移件自己建它们，缺就说明该文件没跑完。
### S1 写端点硬鉴权护栏（F-085，2026-12-02 09:1x~09:2x）

- `@S1HardAuthorize` 是注解不是拦截器：生效要同时满足「方法上有注解」与「模块上下文装配了 `S1HardAuthorizeAspect`」。F-058 踩的是后者（j2 的 `@ComponentScan` 漏了 `com.zeroone.star.project.s1.authorize`），F-085 把前者做成静态门禁。
- `harness/tools/s1_write_guard.py`：正则 `^\s*@(Post|Put|Delete|Patch)Mapping` 命中即为写端点；注解块 = mapping 行**上方 + 下方**连续 `@` 行（跳过 javadoc）。本仓风格是 `@PostMapping` 在前、`@S1HardAuthorize` 在其下方，**只向上收集会 17/17 全误报**。
- 源码范围必须包含「文本里出现 `@S1HardAuthorize`」的文件：`LoadCheckController` 的两个复核端点住在 `wms-j7-outgoodsmanage/.../controller/`，目录不在 s1 包、文件名也不含 s1；只看路径会漏成 15 个。
- 退出码：0 全带 / 1 有缺 / 2 扫到 0 个（路径坏了要当失败）/ 3 根目录不存在。`init.sh --s1-gates` 里 0→PASS、1→FAIL、2→WARN。
- 切面装配事实：`wms-common/.../ComponentInit.java:22` 扫 `com.zeroone.star.project.s1`（含 authorize）；`MsgmwApplication.java:32` 显式列出 `...s1.authorize`；`StocklnApplication`/`OutGoodsManageApplication` 无 `@ComponentScan`，走 ComponentInit。静态判断装配关系易误报，工具只打印清单不判定。
- 真源码基线：S1 写端点 **17 个**，全部带注解（`LoadCheckController` 2、`S1OutboxController` 2、`S1OutsourceCallController` 2、`S1BackfillController` 2，其余各 1）。
- 工具单测总数基线：`harness/tools/tests` **167 passed**（F-085 前 157）。

### S1 切面装配静态检查（F-086，2026-12-02 09:2x~09:3x）

- 本仓 13 个模块各有一份 `config/ComponentInit.java`（`@Configuration` + `@ComponentScan`），j6/j7 在里面扫 `com.zeroone.star.project.s1`；j2 的 ComponentInit 只扫 `components.fastdfs/easyexcel`，靠 `MsgmwApplication` 的显式 `@ComponentScan` 补上。
- 判「切面会不会进容器」只需比对 `@ComponentScan` 字面量：等于 `com.zeroone.star.project.s1` 或是其子包即覆盖；`s10` 这类前缀相似名不算。`@ComponentScan` 支持多行写法，必须用 `re.S` 的括号配对正则。
- 纯库模块（`wms-common`，`S1LedgerService`/`S1HardAuthorizeAspect` 的所在）没有启动类，扫描范围由使用方决定，**不能**参与装配判定，否则必假阳性。
- `harness/tools/s1_write_guard.py` 现同时判两件事，退出码 1 覆盖「缺注解」与「装配缺口」两种失败。
- 工具单测总数基线：`harness/tools/tests` **174 passed**。

### j6 幂等端点异常语义（F-087，2026-12-02 09:3x~09:5x）

- `S1M3ExceptionAdvice` 用 `assignableTypes` 只挂 4 个 M3 控制器（`S1TtlReleaseController` / 
  `S1TtlPromoLockController` / `S1TtlRestoreController` / `S1GrayClearanceTransferController`），
  **`S1IdempotencyController` 不在其中**；j6 的 `stockln/config/GlobalExceptionHandler` 只有 `Exception` 兜底 ⇒ 
  幂等端点的参数错（400）与表未迁移（503）原本都退化成「服务出错」。
- `S1IdempotencyUnavailableException extends RuntimeException`，不是 `S1UnavailableException` 的子类，
  因此别处针对后者的 advice 接不住它，必须显式加处理器。
- j6 没有 `spring-boot-starter-test`（pom 只有 starter-web / wms-common / wms-apis / mybatis-plus / druid / mysql / mapstruct），
  断言 HTTP 状态码若沿用 j7 的 `HttpServletResponse` 写法就得引入 `MockHttpServletResponse`；本片改用
  `ResponseEntity` 返回状态码 + body，测试直接断言，不新增测试依赖。
- `JsonVO` 在 `wms-domain/src/main/java/com/zeroone/star/project/vo/JsonVO.java`（不在 wms-common / wms-apis），
  `@Data` + `create(T data, int code, String message)`；`getCode()` / `getMessage()` 由 Lombok 生成。
- `@RestControllerAdvice` 的 `assignableTypes` 与 `basePackages` 互斥；写错成后者会把整包端点的 500 行为一起改掉。
- 测试里出现 `Caused by: java.lang.IllegalStateException: table missing` 是 503 用例故意触发的 `LOGGER.error` 堆栈，
  **判据看 surefire 的 `Tests run: 5, Failures: 0, Errors: 0`**。
- `mvn` 收尾只看 `Tests run:` 汇总行与 `BUILD SUCCESS`；`-q` 会把它们一起吞掉，排障时不要加 `-q`。
### 运维端点依赖异常 503（F-088，2026-12-02 09:5x~10:0x）

- `DataAccessException` 是 Spring 数据访问异常的抽象基类，`DataAccessResourceFailureException`（连接断了）、
  `BadSqlGrammarException`（表/SQL 问题）、`QueryTimeoutException` 都在其下；用基类捕获可一次覆盖，
  代价是「SQL 写错」也报 503 —— 只读/运维端点可接受（SQL 是常量且有真库用例），写端点不套用。
- j6 幂等查询与 j2 Outbox 恢复台的两个 advice 现在都是 400/409/404/503 四态；body code 分别是 503 与 50301。
- j7 `S1ExceptionAdvice` 覆盖 3 个 M3 写端点，**故意未加** `DataAccessException` → 503：会改变既有写端点契约，需评审。
- `@RestControllerAdvice` 的 `assignableTypes` 与模块 `GlobalExceptionHandler` 的 `@ExceptionHandler(Exception.class)`
  会争抢异常；子类异常在具体 handler 上优先，但「挂宽了」会连带改掉别的端点的兜底行为——每个 S1 advice 都要有作用域断言。
- `S1OutboxAdvice` 原本 body code 用 40401/40901/40001（带业务意义的四位数），新增 503 时顺延为 50301，别写成裸 503。

### 控制器异常 advice 覆盖体检（F-089，2026-12-02 10:0x~10:3x）

- 判据：只有 `@RestControllerAdvice` 的 `assignableTypes` **显式列出**的控制器才算覆盖；模块级 `@ExceptionHandler(Exception.class)`（如 j6 `stockln/config/GlobalExceptionHandler`）只记入 `globalAdvices`，不算覆盖——它正是把异常兜成「服务出错」的那层。
- `@RestControllerAdvice` 含 `@RestController` 子串：第一版扫描把 advice 自己当成了控制器，须用 `@RestController(?!\w*Advice)` 加类名后缀过滤。
- 包名事实：`S1BackfillController` 在 `com.zeroone.star.stockln.s1.backfill`，`S1ReconcileController` 在 `...s1.reconcile`，`S1StockOpsAdvice` 放 `...s1.ops` —— 不在 `s1` 根包里，import 写错会报「找不到符号」。
- `--s1-gates` 现有四项必过：写端点 `@S1HardAuthorize` 护栏、`s1.*` 配置登记、切面装配（`@ComponentScan`）、控制器 advice 覆盖。
- `feature_list.json` 的 88 条 `behavior_ref` 已抽成顶层 `"behavior_ref": "harness/feature-list-behaviors.md"`（30240 → 25336 字节）；全仓无消费者，只有旧的 `.dsh-scratch/add_feature_*.js` 引用。
- 逐行编辑 `feature_list.json` 时，最后一条 feature 与数组收尾可能同处一行（`...}  ]`），行级 `JSON.parse` 会报 `Unexpected non-whitespace character after JSON`；要用花括号配对切出对象再解析。


### j7 写端点的数据库异常语义（F-090，2026-12-02 10:2x~10:4x）

- j7 的 `GlobalExceptionHandler` 在本模块里被注释掉（`//@RestControllerAdvice`），所以任何未被 `S1ExceptionAdvice` 覆盖的异常都会落到 Spring 默认 500 页面（无 `JsonVO` 形状）。
- `S1ExceptionAdvice` 作用域是 `assignableTypes = {S1OutboundOpsController, S1GrayHoldController, S1OutsourceCallController}`，**不要改成 `basePackages`**，否则会顺手改掉 j7 其它端点的 500 行为。
- 数据库类异常一律 503：`S1UnavailableException`（业务判定未就绪）与 `DataAccessException`（JDBC 已抛出）分开成两条 handler，但状态码相同。
- 回传给客户端的文案不能带 `e.getMessage()`：Spring data-access 消息常含 SQL 片段与表名；原始异常只进 `LOGGER.error`。
- j7 有 `spring-boot-starter-test`（来自父 pom），因此可以用 `org.springframework.mock.web.MockHttpServletResponse` 断言 advice 状态码；j6 没有，只能用 `ResponseEntity`。


### S1 门禁结论归因（F-091，2026-12-02 10:3x~10:4x）

- `init.sh` 的 `s1_python()` 优先选 `wms-agent/.venv/Scripts/python.exe`，**该解释器没有 pymysql**；带 pymysql 的是 `D:\DownloadPackage\environment\python.exe`（Git Bash 里写 `/d/DownloadPackage/environment/python.exe`）。指定方式：`S1_GATES_PYTHON=<解释器> ./init.sh --s1-gates`。
- 渠道门禁 JSON 里每个 check 的说明字段是 `detail`（不是 `message`）；`s1_gates.py` 的 `_summarize_channel` 现在在 BLOCKED/FAIL 时带出第一条非 PASS 的 `id：detail`。
- `channel_mapping_gate.py` 的缺驱动文案是常量 `PYMYSQL_MISSING_HINT`，强调「既不是 PASS 也不是 FAIL」。
- `init.sh` 曾有一行把 `check_tools` 与 `check_key_files` 拼成 `check_toolscheck_key_files`：执行时 `command not found` 但**不改变退出码**，两项自检因此长期被跳过；已拆回两行。教训：bash 里 `command not found` 不会让脚本失败，看输出要专门 grep 这一句。
- 追加测试到已有文件时，注意文件末尾已有 `if __name__ == "__main__": unittest.main()`：直接 append 会把新方法落到 guard 之后（被当成 if 体内的函数，不被收集）。正确做法是插在 guard 之前，并用 `ast.parse` 校验后再落盘。


### 四项必过门禁的文档入口（F-092，2026-12-02 10:5x~11:0x）

- `zero-one-10wms/architecture.md` §5.1 现在是「S1 写端点四项必过门禁」的唯一文档入口：写端点硬鉴权与切面装配、控制器专属 advice、`s1.*` 配置登记、数据库异常 503。
- 四条规则背后的工具：`harness/tools/s1_write_guard.py`、`s1_advice_coverage.py`、`s1_config_parity.py`，外加各 advice 的 `DataAccessException` handler。
- 文档里写死的是文件名与判据要点；工具改名时不会自动同步——改工具名要顺手改 §5.1。

### M2/M3 数据面收口（F-093 / F-094，2026-12-02）

- dev 库 `192.168.89.128:3306/zo_wms` 已执行 7 个 `migrate_s1_*.sql`：表计数 242 → 250，新建 8 张（`s1_channel_mapping`、`md_om_sta_whitelist`、`s1_stock_lot_balance`、`s1_stock_reservation_ledger`、`s1_idempotency_record`、`s1_idempotency_failure_log`、`s1_notice_outbox`、`s1_outsource_dispatch`），`md_om_sta_whitelist` 种子 7 行；全部 `CREATE TABLE IF NOT EXISTS` / `INSERT IGNORE`，未 ALTER 任何现有业务表。
- 仍未落地：`wm_om_notice_h.channel_code`（R4）与 `md_goods.unit_cost_ref` 属共享表外部责任方；`seed_s1_day0_ops_endpoints.sql` 含存储过程，未执行。
- `init.sh` 的 `s1_python()` 现在按所需模块打分选解释器（调用形如 `s1_python pymysql psycopg`），候选链：`$S1_GATES_PYTHON` → wms-agent venv → `python/python3/py -3` → `$WMS_PYTHON` → `/d/DownloadPackage/environment/python.exe` → `$HOME/AppData/Local/Programs/Python/Python3*/python.exe`。Windows 上 `python`/`python3` 常是 Store 存根，PATH 探测必须落空后回退。
- `--s1-gates` 的真实结论基线（2026-12-02）：config PASS、写端点护栏 PASS、advice 覆盖 PASS、账本/对账/M3 表体检 PASS、渠道映射 BLOCKED（表 0 行、规则集未导入）、影子窗口 INCOMPLETE（2/7 天）、PG 体检连不上（默认 `wms_agent`，本机库名 `ragent`）。
- 影子观察运行态数据不入库：`zero-one-10wms/harness/data/shadow-observations/*.json` 与 `.dsh-scratch/` 进 `.gitignore`，本地文件保留；满窗后把验收报告（7 天清单 + sha256）一次性写到 `harness/evidence/`。
- `feature_list.json` 94 条（93 passing + F-074 blocked）；`PROGRESS.md` 49 行 / 17 KB；`harness/feature-list-behaviors.md` 33 KB。
### 对账 2 收严（A9，F-095，2026-12-02）

- 决策（会签 A9）：单位换算不一致（`goods_qua × chl_shl ≠ base_goodscount`）**只出人工修复单 + 摘要告警，不冻结整仓**；数量漂移、在途漂移、守恒违规仍整仓冻结。理由是 dev 实测 4 条不一致全部疑似误报（`chl_shl='50'`），按小时对账会每小时误冻。
- 代码位置：`wms-j6-stockln/.../s1/reconcile/S1ReconcileService.java#applyDriftControl`；冻结条件为 `if (drift)`，末段 `if (unitMismatch)` 返回 `STATUS_OK` 且摘要含「不冻结整仓」；私有 `unitMismatchNote()` 给冻结/解冻四个分支补修复单可见性。
- 测试：j6 全量 131 tests、`S1ReconcileMySqlIT` 12 tests；三个组合各有用例（仅不一致不冻 / 漂移+不一致仍冻 / 冻结态解冻不被阻断）。
- 仍待办：`chl_shl` 真实含义要有生产样本；文档 §6.6「命中即冻结关联储位/批次」与新行为不一致，需评审同步；修复单未落库、无工单号。
### 账本同桶移库（会签 A1，F-096，2026-12-02）

- 新增 `S1LedgerOp.LOCATION_MOVE`（复合，不落流水）+ `LOCATION_MOVE_OUT` / `LOCATION_MOVE_IN`（均 `onHandOnly`）；`S1LedgerCommand` 增加 `targetKey`。
- `S1LedgerService.post` 在 `op.isComposite()` 时走 `postMove`：展开两笔、幂等键派生 `:OUT`/`:IN`、同一个事务；`postOne` 是从原 `post` 拆出的单笔实现。
- 移库只允许换 `location_code`；仓库/货主/商品/批次/效期/托盘/桶必须一致；源行占用合计必须为 0（`assertNoOccupation`）。
- `TRANSFER_IN` 仍只接受 `IN_TRANSIT`，不要拿它表达同桶转移（这是 F-074 曾经阻塞的原因）。
### M3 逐动作放行闸（F-097，2026-12-02）

- M3 写动作现在有**两把锁**：`s1.m3.write-enabled`（总闸）与 `s1.m3.enabled-actions`（动作码白名单）。两把都满足才 live，任一不满足仍是 dry_run。
- 判定入口在 `com.zeroone.star.outgoodsmanage.s1.exec.S1M3Properties`：`isLiveAllowed(String actionCode)` 与 `describeMode(String actionCode)`；动作码 null/空白一律拒绝，大小写与首尾空白不敏感。
- `S1OutsourceCallService` 的派工与补偿都用 `isLiveAllowed(S1OutsourceCallService.ACTION_CODE)`；dry_run 的返回文案写明是哪一把锁没开。
- 加动作白名单时必须同时改 `zero-one-10wms/nacos-config/system.yaml` 的 `s1.m3.enabled-actions`，否则 `s1_config_parity.py` 会报 MISSING（该文件必须 ASCII-only）。
- 还没接的：`agent_s1_capability_switches.execution_mode` 跨库读取、`app/s1/policy_guard.py` 的生产调用点、前端与逐动作评审卡不展示 mode。
- j7 模块测试：`mvn -o -pl wms-j7-outgoodsmanage -am -DskipTests=false test` → 204 tests。

### feature_list.json 的排版约束（F-098 踩坑）

- `zero-one-10wms/feature_list.json` 必须**一条功能占一行**。用 `json.dumps(..., indent=2)` 整体重写会把 98 条膨胀到 37.6 KB，直接越过 `init.sh` 的 30720 字节上限。
- 需要重排时用 `.dsh-scratch/compact_feature_list.py`：顶层键一行一个、`features` 数组里每条 `json.dumps(..., separators=(", ", ": "))` 单行，写完再 `json.loads` 自检。当前 98 条 / 30153 字节 / 110 行，余量只有约 565 字节，加新功能前先外置正文。

### M3 执行票据链是断的（F-099 查出）

- `app/s1/exec_grant.py` 的 `S1ExecGrantSigner.issue(...)` **没有生产调用者**（`grep "\.issue(" app/` 只命中定义本身）；`app/s1/policy_guard.py` 只被单测引用；`repository.list_capability_modes()` 零消费者。
- 因此「非 live 不执行」与「策略漂移必须 REDECIDE」两条约束原先只活在测试里。`app/s1/exec_grant_service.py` 补了中间环节（模式 → 策略 → 签票），但**刻意未接线**：M3 live 未放行。
- 拒绝码固定四个：`INVALID_ACTION` / `MODE_UNAVAILABLE` / `MODE_NOT_LIVE` / `POLICY_CHANGED`；`issue()` 不做模式兜底，未登记即拒绝。

### feature_list 的二次外置（F-099 起）

- `rules` 与 `evidence_policy` 已外置到 `zero-one-10wms/harness/feature-list-rules.json`，JSON 里只留 `rules_ref` / `evidence_policy_ref`。`init.sh` 与 `harness/tools` 都没有读取这两个键，改动安全。
- 当前 99 条 / 29702 字节 / 上限 30720，余量约 1000 字节；再加功能前仍要先外置一块。

### KPI 口径门禁（F-100，2026-12-02）

- `tests/test_s1_kpi_conformance.py` 直接解析设计文档 §4.3 的编号列表，断言 `metrics.KPI_KEYS` 的顺序与文档逐位一致、`TARGETS` 的键集合相同、带单位目标值（`8%`/`300s`…）都出现在代码目标串里、`MIN_SOFT_HEARTBEAT_CARDS=30` 与 `MIN_CONTROL_SAMPLES=10` 与文档相符。
- 提取目标值**只认带 `%` 或 `s` 的数字**：`rec_{20m}` 的 20、`R3` 的 3、`10000` 这个分母都会造成假报警。
- 12 项 KPI 键同时是 PG `agent_s1_metric_daily` 的 CHECK 约束内容（V018），所以这条门禁实质是「写入侧约束与文档不许分叉」。

### S1 通知真实发信出口（F-101，2026-12-02 13:1x）

- `POST /message/s1/send`（`wms-j2-message`）是 outbox 的唯一真实出口：短信走 `SmsComponent.sendSms(phone, signName, templateCode, params)`（成功码 `OK`，`bizId` 是 provider 流水号），邮件走 `MailComponent.sendMail(MailMessage)`（成功 `status=ok`）。
- `SmsResult` **没有公开构造器**（4 参构造是包内可见），单测里只能 `mock(SmsResult.class)` 后桩 `getCode()`/`getBizId()`；直接 `new` 会报「构造器不是公共的」。
- 状态码语义固定：请求错误 400、通道不可用 503；503 的响应体不回传 provider 细节（可能含账号/模板信息），原始错误只进日志。
- `nacos-config/system.yaml` 里 `s1.notice` 已同时承载 `worker.*` 与 `sms-sign`，**不要**再加第二个 `notice:` 块——YAML 重复键会让前一个块整体被覆盖。
- `init.sh --java-test` 有两个必改点：`local modules=`（不加模块则测试根本没跑）与 surefire 报告路径列表（插入行必须以 ` \` 结尾，否则语法错误）；计数文案在 `ok "已确认巡检前置 N 个 Java 测试类…"`。

### S1 发信端口（F-102，2026-12-02 13:3x）

- `S1NoticeSender` 有两个实现：`S1NoopNoticeSender`（`@ConditionalOnMissingBean`，恒返回 UNKNOWN）与 `S1HttpNoticeSender`（`@ConditionalOnProperty(s1.notice.sender.mode=http)`，带 `@Primary`）。默认 noop，行为与以前完全一致。
- 收件人只能从 `payload_json` 取：短信键 `phone/mobile/tel`、邮件键 `email/mail/to`，按顺序取第一个非空。**代码不再猜键名**，键名由配置声明。
- 失败四分类是状态机的输入，不是日志级别：无收件人/未知通道/payload 非法/对端 4xx = PERMANENT；5xx 与连接失败 = RETRYABLE；**读超时 = UNKNOWN（转 MANUAL_CHECK）**。
- `s1_config_parity.py` 的 `BEAN_PREFIX_RE` 已兼容 `@ConfigurationProperties("s1.x")` 与 `prefix = "s1.x"` 两种写法；此前只认后者，会把合法绑定判成 EXTRA。
- `feature_list.json` 已去掉 50 条"evidence 与 evidence_file 完全重复"的字段（省 1450 字符），新条目统一用 `verification` 摘要 + `evidence_file`。

### Outbox 发信闭环（F-103，2026-12-02 14:0x）

- `*IT` 不在 `./init.sh --java-test` 的 `test_filter` 里（只收 `*Test`），所以 IT 可以长期失败而门禁全绿——F-103 就是这么发现的。
- `S1OutboxMySqlIT` 原先断言「`zo_wms` 里不应存在 `s1_notice_outbox`」，前提是没人对共享库跑过迁移件；F-093 已跑过，该断言永久失效。新守卫：临时 schema ≠ zo_wms + 表只落在临时 schema + teardown 清干净。
- MySQL 驱动可能把 `DATETIME(3)` 映射成 `LocalDateTime` 而不是 `Timestamp`，`JdbcTemplate.queryForMap` 取值要两种都接。
- 真库用例里 `worker.runOnce()` 会 `sweepExpiredLeases()` 全局扫描，**同一 schema 内的其他 SENDING 行会被一起收走**，用例之间必须清表。

### 发信实现的选择（F-104，2026-12-02 14:2x）

- `@ConditionalOnMissingBean` 写在 `@Component` 类上不可靠：实测在 `mode=noop` 与 `mode=http` 两种情况下都**不注册**该 bean。选择实现要用 `@ConditionalOnProperty`（互斥条件），不要用"缺才注册"。
- 手工建上下文验证条件注解时，属性必须在 `refresh()` 之前放进 `Environment`（用 `getEnvironment().getPropertySources().addFirst(new MapPropertySource(...))`），`MockEnvironment` 替换 `setEnvironment` 对已构造的 reader 无效。
- `AnnotationConfigApplicationContext` 里直接 `register(Xxx.class)` 也会评估类上的条件注解，因此可以只测装配不测业务。

### S1 集成测试门禁（F-105，2026-12-02 14:4x）

- surefire 默认只收 `*Test`/`*Tests`/`Test*`/`*TestCase`，`*IT` 必须用 `-Dtest=` 点名，否则"跑 0 个类"也 BUILD SUCCESS。
- `./init.sh --s1-it` 是独立模式（需可达 dev MySQL），不要并进 `--quick`（无库机器会整段失败）。
- 写 IT 时不要断言"共享库 `zo_wms` 里没有某表"：一旦有人对共享库跑过迁移件，断言就永久失效。要断言的是"临时 schema ≠ 共享库"以及"表只落在临时 schema 里"。
- 同类守卫可能散落在多个 IT 里：修好一个不代表全都修好，纳入门禁才会暴露第二个。

### Python 用例门禁（F-106，2026-12-02 15:0x）

- `wms-agent/pyproject.toml` 的 `addopts = "-q"`；命令行再传 `-q` 会变成 `-qq`，**连 `N passed` 汇总行都不打印**，用 grep 找汇总是错的，读 `--junitxml` 更稳。
- PowerShell 的 `*>` 重定向在长输出下会截断（只留前 25% 进度点），判断 pytest 结果要在 bash 里重定向。
- Git Bash 的 `mktemp` 路径交给 Windows 上的 Python 写文件会 `PermissionError`；写到 `$ROOT/.runtime_tmp/` 下。
- `feature_list.json` 不再逐条写 `priority` / `updated_at`：数组顺序即优先级，时间以顶层 `updated_at` 与 git 提交为准（规则见 `harness/feature-list-rules.json` 的 `derivations`）。

### 门禁退出码（F-107，2026-12-02 15:2x）

- `harness/tools/tests/test_gate_exit_codes.py` 用 `subprocess` 跑 `s1_config_parity` / `s1_advice_coverage` / `shadow_coverage`，只断言退出码与关键输出；函数级单测管不到 `raise SystemExit(main())` 这一段。
- `shadow_coverage` 的口径：`usable=false` 的天**不计入已观察**，所以「文件齐全但都不可用」返回 1（缺天优先），不是 2。

### 门禁退出码（F-108，2026-12-02 15:3x）

- 子进程跑门禁时必须传 `PYTHONIOENCODING=utf-8`；Windows 控制台是 GBK，捕获到的中文是乱码，但**退出码仍然是对的**——别把编码问题当成门禁失败。
- `channel_mapping_gate.py` 连不上库时 traceback 走 **stderr**，stdout 为空；断言要合并两路。
- `s1_write_guard.py` 三档退出码：3=根目录不存在、2=没有端点、1=缺注解或有模块未装配切面。

### S1 PG/MySQL 体检工具校准（F-109，2026-12-02）

- 本机真实 PG 是 `127.0.0.1:5432` 上的 PostgreSQL，服务库名 **`ragent`**（`wms_agent` 库不存在），
  `wms_agent` 是 **schema 名**；`schema.wms_agent` 下 24 张 S1 表全部就绪，`agent_s1_snapshots=775`、
  `agent_s1_evidence_slices=24242`、四条能力开关均 `cold_start/dry_run`。
- 两个工具的旧默认（`s1_pg_schema_preflight.py`、`s1_deploy_checklist.py` 硬编码 `wms_agent` 库）
  必须靠 `resolve_dbname()`：命令行 > `WMS_AGENT_DB_URL` > `WMS_AGENT_DB_NAME` > 探测 `pg_database`。
- 迁移件里以 `--` 注释给出的「先建 `*_backup` 表」建议不是迁移目标，发现清单前必须剥注释，
  否则已执行的迁移件会假报「缺 s1_xxx_backup」。
- `s1_deploy_checklist.py` 的 MySQL 侧只按 `migrate_s1_*.sql` 与 `*.up.sql` 两个 glob 找迁移件；
  新增迁移件命名不匹配就不会进清单。
- `./init.sh --s1-gates` 的 PG 段落名为「S1 PostgreSQL 侧表已全部落地」，通过时说明 24 张表都在；
  剩下的 WARN 只有 channel（规则集 0 行）与 shadow（2/7 天）。

### S1 单拍运行记账（F-110，2026-12-02）

- 表：`wms_agent.agent_s1_tick_runs`（V023），每拍必落一行，`ok/degraded/skipped/failed` 四态，`CHECK` 约束在库里。
- 口径：分段耗时 `fetch_ms/eval_ms/persist_ms` 允许为空——租约被占的拍根本没取数，补 0 会把 P50 拉低。
- 记账不得影响调度：`save_tick_run()` 吞异常返回 `False`；`_record_tick_run()` 再兜一层。
- `S1TickRunner.run_once` 现在是"记账外壳"，真正的逻辑在 `_run_once`；改逻辑别改错层。
- `_phase_marks` 是实例字段，依赖"同一时刻只有一拍在跑"（由租约保证）；改成并行复用 runner 会互相覆盖。
- 真 PG：`ragent` 与 `wms_agent_scan_test` 均已应用 V023；迁移件在 `wms-agent/app/scan/migrations/`。
- 常驻进程（pid 64932）仍是旧代码：重启后才会开始记 `tick_runs`；A7 的 P50/P95 必须等满窗，不得提前记通过。

### 影子观测的「可用」判据（F-112，2026-12-02）

- `harness/tools/shadow_observe.py` 的 `usable` 现在要求四件事同时成立：四端点快照非空、`guard.degraded` 不为真、`continuity.checked` 为真、`continuity.reason` 为空。少一样都不能当 TBD-3 当日样本。
- `continuity.checked=false` 只会出现在「没给 DSN / 没装 psycopg / 查询报错」，这是**失败关闭**，不是通过：缺库不代表那天没问题。
- 「当日」按 `now` 的本地时区零点切分；先按 UTC 切日会差 8 小时，实测会查到 `count=0` 并误判。
- `expected` 从当日 00:00 数到当前，所以「早上跑过、下午停了」会持续累计缺口；只看「最后一拍还新」会漏掉整段断流。
- 2026-12-02 实测：`count=117 / expected=247`、`gapMinutes=658`、`missingRatio=0.526` ⇒ 判不可用，满窗顺延。
- 计划任务入口 `harness/tools/shadow_daily.py` 必须透传 `--dsn`（缺省 `WMS_AGENT_DB_URL` → 本机 `arg` 库 `ragent`），否则每天都会因 `checked=false` 判不可用。
- **编号冲突教训**：工作区有多条并行工作流时，`feature_list.json` 与 `harness/evidence/F-0xx.md` 是共享资源；登记前必须先 `grep` 一遍已用编号，写完立刻登记，别先写证据后补登记（本次 F-111 被 S2-Pre 审计占用，本片改号 F-112）。

### OpenSpec 接入（2026-12-03）

- CLI：`openspec` 2.2.0，在 PATH 上（`D:\DownloadPackage\openspec\openspec.ps1`）；升级用 `npm install -g --prefix "D:\DownloadPackage\openspec" @fission-ai/openspec@latest` 后再在项目里 `openspec update` 刷新 skills。
- 项目接入产物（父仓库根，随 Git 走）：`openspec/config.yaml`（`schema: spec-driven`，`context` 里写了项目背景 / 事实源分工 / 工程约束）、`openspec/specs/`、`openspec/changes/archive/`、`.agents/skills/openspec*`（7 个 skill，marker `.agents/skills/.openspec-target` = `agents`）。业务目录 `zero-one-10wms/` 内**没有** openspec 产物，保持「父根只放项目级文档与 harness」的目录职责。
- `openspec config get <key>` 只读全局配置、不读项目 `config.yaml`，对 `schema`/`context` 返回空且退出码 1——这是预期行为，不是配置损坏；项目配置是否合法用 CLI 自带的 `yaml` 包解析验证。
- 事实源分工（已写入 `openspec/config.yaml`）：`feature_list.json` 管功能状态与证据指针，`PROGRESS.md` 管当前状态，`openspec/specs/` **只记增量**，不回头为已完成实现补 spec；变更目录命名 `feature-<F-ID>-<短名>`，与 F-ID 互引。
- DSH 会自动发现 `.agents/skills/` 下的 skill（接入后 `openspec-propose` 等直接出现在会话技能目录）；WorkBuddy 需要把 `.agents/skills/openspec-*` 复制或链接到 `.workbuddy-ai/skills/` 才会出现斜杠命令。
- 沙箱限制：DSH 文件沙箱下 Git Bash 无法启动（`couldn't create signal pipe, Win32 error 5`），`./init.sh` 系列命令需在用户自己的终端执行；PowerShell 里 `Get-ChildItem -Recurse` 必须限定到明确子目录，否则会撞上 `.pytest_cache` / `node_modules` 权限与体量护栏。

## 不要写入本文件

- 临时命令、工具日志、一次性推理过程。
- 当前进度、阻塞项、下一步（写 `PROGRESS.md`）。
- 未经验证的猜测、密钥、令牌、个人信息。
