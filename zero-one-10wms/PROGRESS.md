# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-11-30
- 登记队列：**32 条全部结项** —— 30 条 `passing`、2 条 `blocked`（F-002 运行时不可用、F-004 环境缺失），**当前无 in_progress**。
- 门禁基线（全绿）：Java `./init.sh --java-test` 33 类 259 tests；Python 带真实 PG 866 passed / 12 skipped（含 TBD-3 抽检 31 例、降级总闸 20 例）；前端全量 vitest 106 passed / 10 failed（10 个失败与开工前基线逐条相同，均为依赖真实 HTTP 的既有用例）；`./init.sh --quick` 53 PASS / 0 FAIL / 1 WARN（cmake 缺失，C++ runtime_unverified）；权限 baseline 349/349 + 2 个已声明端点。
- 已通过项（逐条证据见 `harness/evidence/<ID>.md`）：
  - harness：F-001、F-005（static_pass）、F-013（e2e_pass）。
  - AI-Agent 问数：F-006/F-007/F-011/F-012/F-013（e2e_pass）、F-008/F-009/F-010（unit_pass）。
  - 异常巡检：F-014/F-015/F-016（e2e_pass）。
  - S1 M0：F-017（e2e_pass）。
  - S1 M1a：F-018（e2e_pass）；F-019~F-025（unit_pass）、F-026（**e2e_pass**，真实浏览器验收）、F-027（**e2e_pass**，五角色真实浏览器矩阵 + 越权/服务令牌 403）—— PG 迁移地基 / ExecGrant 与 23 边状态机 / 三轴引擎与 tick 冻结 / 卡片落库与抽屉 feed / tick 运行链路 / 灰区挂起受理端点 / `/zc-check/**` 鉴权加固 / 前端形态 B 右侧抽屉 / 五角色验收收口。
  - S1 M1b：F-028（**e2e_pass**，轴四 dev 影子：只读评估 + `MANUAL_CONSERVATIVE`/`DEV_FIXTURE` 标识 + 不硬锁/不切线/不外发 + `axis4_*` 一键 `disabled` 回滚且保留观察记录；证据全部来自 dev 与 dev_fixture 数据，不作生产验收证据）。
  - S1 M1b 第二片：F-029（**e2e_pass**，常驻 dev 5 分钟 tick 调度：槽位贴边界连跑、崩溃后重启/接管、数据源间歇不可用降级、`axis4_*` 停发保留观察记录、库存三表行级摘要前后一致；证据仅 dev）。
  - S1 M1b 第三片：F-030（**e2e_pass**，底座 A 批次可信度来源接入：按 `(货主, 商品, 生产日期)` 保守降档聚合、低可信批次出 `LOW_TRUST_CHECK` 影子卡并映射到班组、货主不可见、`axis4_*` 一键停发保留观察记录；`pro_source` 为 dev 补列，读数走服务令牌只读接口）。
- S1 M1b 第四片：F-031（**e2e_pass**，TBD-3 分层抽检与双人复核协议：分层随机抽 200 单且京东+猫超合计 ≥ 40%，候选不足或分层超目标直接拒绝不凑数，双人复核 + 分歧仲裁 + ≥98%/≥99% 达标判定 + 7 天影子窗口；真实 dev 抽 6 单跑通全流程，抽检前后业务表行级摘要一致；200 单达标需生产量级样本，未宣称达标）。
  - S1 M1b 第五片：F-032（**e2e_pass**，降级总闸自动滞回：连续 2 分钟告警速率/待处理队列越限自动拉闸、只落快照不建卡；降级起点之后连续 10 分钟双指标回落自动解除并写 `recovered_at`；阈值矛盾不崩拍；`GET /agent/s1/runtime/guard` 只读可见；真实 dev 拉闸→只采不推→10 分钟解除全程取证，库存四表行级摘要一致）。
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

- M1a 十片（F-018、F-019~F-027）与 **M1b 五片 F-028（轴四 dev 影子）、F-029（常驻 tick 调度）、F-030（批次可信度来源）、F-031（TBD-3 分层抽检协议）、F-032（降级总闸自动滞回）** 已收口。用户 m08042 授权夜间按实施方案自主推进，队列依次为 F-033（§4.3 12 项 KPI 日聚合）、F-034（§4.4 协议必测 6/7）；M1a/M1b 硬化项（`psycopg-pool`、能力开关种子进生产配置、真实角色数据）仍待性能证据触发，不提前；F-002/F-004 待 C++ 环境。
- **M1b 仅限 dev 影子；M2（库存账本架构）待独立冻结；M3 live 未放行——三者均不得开工。**

- 11-28 harness 重构小节已归档，见 `harness/progress-archive/2026-11-28.md`
- 11-28 真实浏览器验收小节已归档，见 `harness/progress-archive/2026-11-28.md`
- F-027 五角色验收小节已归档，见 `harness/progress-archive/2026-11-29.md` 与 `harness/evidence/F-027.md`
- F-028 轴四 dev 影子小节已归档，见 `harness/progress-archive/2026-11-29.md` 与 `harness/evidence/F-028.md`
- F-029 常驻 dev tick 调度小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-029.md`

## 本轮 F-030 批次效期可信度来源接入（M1b 第三片，2026-11-30）

- 用户 m07464「继续执行」承接 F-029 报告：先做批次可信度来源，TBD-3 抽检留 F-031；范围仍限 dev 影子（只读、影子卡、不外发），M2/M3 继续冻结。
- 落码（Java 5 新增 + 1 测试 / Agent 1 新增 + 4 修改）：`wms-j6-stockln` 新增 `S1LotTrustVO`/`S1LotTrustAggregator`（保守降档 LOW→UNKNOWN→MEDIUM→HIGH）/`S1LotTrustMapper`/`S1InboundSourceRow`/`ExpiryTrustController`（`GET /stock/expiry-trust/query-lot-trust`，`@ResourcePermission({"insp_read","gly"})`，`MAX_ROWS=5000`）+ `S1LotTrustAggregatorTest`（10 例）；Agent 新增 `app/s1/trust_source.py`，改 `expiry_source.py`（`apply_lot_trust`）、`tick_runner.py`（`trust_source` + 轴四 `disabled` 时不为影子付两次网关调用 + 可信度源不可用只告警不判低可信）、`main.py`（装配），新增 `tests/test_s1_trust_source.py`（15 例）。
- dev 数据补列与种子（只用于验收，不随代码发布）：`wm_in_qm_i` 加 `pro_source`，补 7 行覆盖 `SCAN+QC`/`SCAN+RETURN`/`SUPPLIER`/`MANUAL`/空值五种组合；真实接口按 `(货主, 商品, 生产日期)` 聚合出 HIGH/LOW/MEDIUM/LOW/UNKNOWN 五档。
- 真实 dev 联动（无 mock）：服务令牌 → 网关 → j6 `mv_stock_yj` + `wm_in_qm_i` → 轴四影子 → PG；一拍 `created=2`（两张 `LOW_TRUST_CHECK`：`1250→班组 KW-A`、`710500→班组 KW-C`，`MANUAL_ONLY`），第二拍 `created=0 replayed=6`（幂等），`axis4_expiry=disabled` 后 `created=0` 且 5 张轴四卡原样保留，恢复 `dry_run` 继续出卡。
- 浏览器取证：班组长抽屉渲染「影子·DEV_FIXTURE 低可信度复核 班组 KW-A」+ 只留痕提示（`f030-drawer-leader-lowtrust.png` sha256 `3d03dcc7…`）；货主抽屉只见 3 张清货折损提案、**不见低可信复核卡**（`f030-drawer-ops-lowtrust-scope.png` sha256 `6d577f90…`）。
- 门禁：`wms-agent` 全量 pytest **814 passed / 12 skipped**（基线 799，+15）；`./init.sh --java-test` **33 类**（新增聚合器 10 例）PASS；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=30、in_progress=0。
- 环境前置（dev 复现）：`wms-oauth2`(10400) 必须运行，否则 `/login/service-token` 报「服务账号认证失败」；登录服务还需 `AGENT_SERVICE_JKS_PASSWORD`/`AGENT_SERVICE_KEY_ALIAS`/`AGENT_SERVICE_KEY_PASSWORD`，缺失时报 `9994 服务签名密钥不可用`。密钥只进进程环境。
- 已修的坑：`./init.sh --java-test` 用 JDK 8 编译，Java 侧不能用 `Set.of`/`List.of`；`git -C zero-one-10wms diff` 会读嵌套历史仓库，必须在父仓用 `git diff -- zero-one-10wms/...` 复核。
- 未覆盖：TBD-3 分层抽检（200 单、达标计算、7 天影子）留 F-031；生产来源采集链路未接入；`X00001` 批次无收货行仍为 `UNKNOWN`。

## 本轮 F-031 TBD-3 分层抽检协议（M1b 第四片，2026-11-30）

- 用户 m08042「按照实施方案做，直到完成方案中的任务」：按设计文档 §4.2 TBD-3 落地抽检协议；范围仍限 dev 影子（只写 `wms_agent` 审计面，不锁库存、不切线、不外发），M2/M3 继续冻结。
- 落码：`V022__s1_audit_samples`（批次 + 样本两表，`UNIQUE (batch_id, entity_key)`、`CHECK reviewer_a <> reviewer_b`，down 先备份）；`app/s1/audit.py`（分层抽样、双人复核、仲裁、达标判定、7 天影子窗口）；`repository.py` 五个审计读写方法；`router.py` 四个端点（`/agent/s1/audit/*`，`AUDIT_ROLES = 管理层 ∪ 调度主管`，服务令牌物理拒绝）；`config.py` 三个 `WMS_AGENT_S1_AUDIT_*`。
- 真实 dev 探针抓到两处协议缺陷并修掉：①下限曾按 `min(target, pool)` 计算，`target=200/pool=6` 时静默降级成 200 建批次 → 改为按 target 计算且池不足直接拒绝；②每层保底 1 单在分层数 > target 时超选（`selected=6 > target=5`）→ 改为分层超目标直接拒绝，`selected` 恒等于 `target`。
- 真实链路（真实网关 10001 + Agent 11200 + 真实 MySQL 效期视图 + 真实 PG，无 mock）：`target=200` → 400「候选不足：池中 6 个，需 200 个…」；`target=6` → 200、`inserted=6`、`JD:3 + OTHER:1 + TMALL:2`、`floorMet=true`；复核 PENDING → 同人 400「必须由不同的人完成」→ 第二人一致 MATCH / 不一致 CONFLICT；影子窗口 1 天 `INSUFFICIENT`；`s1_ldr` 403、跨仓 403、服务令牌 403。
- 只读边界：抽检前后 `wm_in_qm_i`/`wm_to_down_goods`/`wm_om_qm_i`/`wm_om_notice_h` 行级 sha256 完全一致。
- 测试与门禁：`tests/test_s1_audit.py` 24 例 + `tests/test_s1_audit_pg.py` 7 例（真实 PG）+ 迁移用例扩到 V013–V022（18 表）；`wms-agent` 全量 **845 passed / 12 skipped**（基线 814，+31）；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=31、in_progress=0。
- 未覆盖：200 单达标本身（需生产量级样本）、7 天连续观察、真实三方仲裁（环境只有 2 个审计角色账号）、抽检结果接入前端页面。

## 本轮 F-032 降级总闸自动滞回（M1b 第五片，2026-11-30）

- 依据设计文档 §4.1：任意连续 2 分钟「告警速率 > 阈值」或「待处理队列 > 阈值」→ `degraded=true` 只采不推；必须连续 10 分钟双指标回落才解除；阈值取 `agent_s1_runtime_guard`（默认 30/100/10/30，10 分钟）。
- 落码：新增 `app/s1/guard.py`（纯函数：阈值校验 / 分钟样本 / 滞回判定）；`tick_runner.py` 每拍 `_refresh_guard()`，新增 `_minute_floor`/`_samples_since`（回落只从降级起点之后计）与 `GuardError` 兜底（阈值矛盾保持现状不崩拍）；`repository.py` 新增 `save_runtime_guard`/`list_alert_minutes`/`count_open_cards`；`router.py` 新增只读 `GET /agent/s1/runtime/guard`（管理/主管可见，服务令牌与班组/货主 403）。
- 口径：告警速率 = 每分钟新增卡片数（同指纹重放不建卡，天然去抖）；待处理队列 = 非终态卡片数。
- 真实 dev 取证（真实网关+Agent+PG+j6/j7，无 mock）：阈值调到 `queue=5`（当时 11 张非终态卡）→ `03:23:44` 拉闸，`03:23`–`03:29` 每拍 `状态=degraded 快照=True 新卡=0`、卡片总数恒为 11；阈值恢复 `100/50` 后 `03:30` 原因显示「已连续 8/10 分钟回落」、`03:31` 9/10、`03:32:00` 自动解除并写 `recovered_at`，`03:33` 起每拍 `状态=ok 重放=7`。
- dev 取证抓到三处缺陷并修掉：①**回溯解除**（首轮把降级前满足条件的分钟算进连击，`03:00` 拉闸 `03:06` 就自我解除）→ 改为只统计 `degraded_at` 之后的分钟，人工置降级未记起点时只从当前分钟计；②**原因叠加**（`8/10；9/10；9/10…`）→ 每拍剥掉旧尾巴重算；③阈值矛盾曾让每拍都失败 → 捕获 `GuardError` 保持现状并告警。
- 测试与门禁：`tests/test_s1_guard.py` 12 例 + `tests/test_s1_guard_runtime.py` 8 例（真实 PG + 端点）；`wms-agent` 全量 **866 passed / 12 skipped**（基线 845，+21）；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=32、in_progress=0。
- 已知限制：队列维度没有历史序列，样本用「当前 backlog 铺满窗口」近似（告警速率是真实逐分钟历史）；真实生产量级过载未压测；总闸状态未接前端提示条；自动解除未接「仓经理确认」分支。
