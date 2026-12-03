# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-12-03
- 登记队列：**116 条全部 passing**（F-111~F-116 为 S2 前置六片），0 in_progress；M2 已落 F-039（账本 DDL）、F-040（记账核心）、F-041（PUTAWAY 钩子）、F-042（ALLOCATE 钩子）、F-043（TRANSFER_OUT/IN 钩子）、F-044（DEDUCT 钩子）、F-045（期初回填停窗作业）、F-046（小时级三方对账与冻结熔断）、F-047（出库终态白名单落表）；另 F-048（渠道映射初版导入门禁，只读工具）、F-049（M3 前置 1：统一幂等查询端点，只读对账）、F-050（M3 前置 2：通知 Outbox 状态机）、F-051（M3 前置 3：跨库补偿异步对账）、F-052（M3 首个真实写端点：外包派工 `OUTSOURCE_CALL`）、F-053（协议测试 1/2 账本侧：并发撞键与在途重试）、F-054（Saga 步骤写入路径：`agent_s1_execution_steps` 生命周期）、F-055（Saga 调度器：按序推进、失败即停、逆序补偿）、F-056（协议测试 3：跨库补偿异步对账的 Python 侧端到端）、F-057（协议测试 4：Outbox 崩溃与人工恢复的真库端到端）、F-058（j2 的 S1 硬鉴权闭环：Outbox 写端点补 `@S1HardAuthorize`）、F-059（S1 配置登记：`system.yaml` 的 `s1` 开关块与一致性门禁）、F-060（状态机与 SLA 表的文档一致性校准）、F-061（影子观察窗口覆盖门禁）、F-062（三条 S1 证据门禁接进 `init.sh`：必过与只报告分流）、F-063（M2 第六类写点：撤销通知单释放占用 `RELEASE`）、F-064（协议测试 1/2 的 HTTP 侧：票据→幂等→业务写→回放）、F-065（M3 动作入口：`TTL_RELEASE` 释放高门槛预留，默认 dry_run）、F-066~F-069（Outbox 入队 + 客户通知 / `TTL_PROMO_LOCK` / `TTL_RESTORE` / 货主清货通知）、F-070~F-073（守恒性质用例 / M3 放行闸门验证 / 能力开关写入 / 执行前策略复核）、F-074（灰区清货转移，in_progress：`TRANSFER_IN` 只接受 `IN_TRANSIT` 桶，同桶转移口径待会签）、F-075（前端 S1 动作端点接口层 `src/apis/s1`）、F-076（前端 S1 执行台只读页 `views/s1/execution`）、F-077（恢复台只读步骤视图 `GET /agent/s1/executions/{id}/steps`）、F-078（执行台步骤与守卫抽屉）、F-079（S1 动作级权限 `use-s1-permission.ts`）、F-080（对账 2 单位换算误报取证，只读工具 + A9 会签项）、F-081（仓库对账状态只读查询 `GET /stock/s1/reconcile/status`）、F-082（S1 表落地体检 `harness/tools/s1_schema_preflight.py`，接 `--s1-gates` 只报告区）、F-083（PG 侧建表体检）、F-084（部署清单 `harness/tools/s1_deploy_checklist.py`：迁移件 → 表/列 → 待执行）、F-085（S1 写端点硬鉴权静态护栏：17 个 POST 全带 `@S1HardAuthorize`，接 `--s1-gates` 必过项）、F-086（S1 切面装配静态检查：三个含写端点的模块都有 `@ComponentScan` 依据）、F-087（j6 幂等查询端点异常语义：参数错 400 / 表未建 503，作用域钉死只挂幂等控制器）、F-088（运维端点依赖异常一律 503：j6 幂等查询与 j2 Outbox 恢复台）、F-089（每个 S1 控制器都必须有专属异常 advice：静态体检接 `--s1-gates` 必过项，j6 回填/对账补 400/409/503）、F-090（j7 写端点数据库异常 503 与六种出口契约）、F-091（S1 门禁结论可归因：解释器播报、缺依赖提示、修复被拼掉的函数调用）、F-092（四项必过门禁写进 `architecture.md` §5.1）、F-093（S1 门禁可信性：dev 真库落地 8 张迁移表 + 解释器按依赖能力挑选，表体检由 BLOCKED 转 PASS）、F-094（工作区噪音治理：运行态数据退出 Git 跟踪、F-074 登记为 blocked、热路径压回 49 行）、F-095（对账 2 收严：单位换算不一致只出修复单、不冻结整仓）、F-096（会签 A1：账本同桶移库 LOCATION_MOVE，F-074 随之转 passing）、F-097（M3 逐动作放行闸：总闸之外的 `s1.m3.enabled-actions` 白名单，默认即便总闸打开也仍是 dry_run）、F-098（`OUTSOURCE_CALL` 逐动作评审卡）、F-099（M3 执行票据签发闸：模式 → 策略 → 签票，未接线）、F-100（KPI 口径一致性门禁）。
- 门禁基线（2026-12-02 13:2x 复跑）：全绿 —— Java `./init.sh --java-test` **70 类 671 tests**（surefire 聚合 files=68 / tests=657 / failures=0 / errors=0 / skipped=0）、Python 带真实 PG **1103 passed / 12 skipped**（2026-12-02 13:5x 复跑）、harness 工具 **188 passed**、前端 106 passed / 10 failed（既有）、`./init.sh --quick` PASS（Java files=1242, endpoints=370, baseline=349, newDeclared=21, newUndeclared=0）、权限 baseline 349/349；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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
  - S1 M1b 第七片：F-034（**unit_pass**，协议级必测 5/6/7：三槽服务令牌并发单飞（12 并发只 1 次换发）与分槽隔离；ExecGrant current/previous 双密钥轮换，清空 previous 后旧令牌立刻失效；SAVEPOINT 嵌套事务与仓储级原子性（卡/事件/快照失败不留半写、连接可续用）。修掉短寿命令牌每拍重换的缓存缺陷）。
- S1 M1b 第六片：F-033（**e2e_pass**，每日 12 项 KPI 聚合落 `agent_s1_metric_daily`：6 项可从卡表/事件算真实数值、5 项依赖 M2 或缺失标记如实 `UNMEASURED`、对照组不足记 `INSUFFICIENT_CONTROL`；`POST /agent/s1/metrics/daily/rollup` 与 `GET /agent/s1/metrics/daily` 仅管理/主管可用，服务令牌与班组/货主 403；真实 dev 两次聚合 12 键齐全、fixture 正向量 mtta 75s / mttr 900s / 采纳率 0.667，清 fixture 后回落不足）。
- S1 M1b 第五片：F-032（**e2e_pass**，降级总闸自动滞回：连续 2 分钟告警速率/待处理队列越限自动拉闸、只落快照不建卡；降级起点之后连续 10 分钟双指标回落自动解除并写 `recovered_at`；阈值矛盾不崩拍；`GET /agent/s1/runtime/guard` 只读可见；真实 dev 拉闸→只采不推→10 分钟解除全程取证，库存四表行级摘要一致）。
- S1 M1b 第八片：F-035（**unit_pass**，TBD-1 轴一退出证据评估器：按 14 天跨度 / 2 峰值日 / 三档各 100 单 / MAPE<0.20 / 显式扫描≥0.70 逐项判定，样本不足如实 INSUFFICIENT；`GET /agent/s1/backtest/exit-evidence` 只读，服务令牌与班组 403）。
- S1 M1b 第十一片：F-038（**e2e_pass**，影子期每日观测登记与校验：capture 四端点快照 + index sha256、verify 检出篡改与缺快照、降级日整份 `usable=false`；真实 dev 首日文件 `2026-11-30.json` sha256 `db179160…`，当日 `degraded=false`、7 张卡全 `FALLBACK_TRIGGERED`、`channelMapping.unknownRatio=0.333`、影子 1/7 天、TBD-1 样本 0）。
  - 传统队列：F-002 储位管理四页（**e2e_pass**，C++ 六处缺陷已修并真实编译进 8103；四页真实浏览器 + 真实 MySQL 数据，25 例 vitest 仍绿）、F-003 商品明细只读页（**e2e_pass**，真实浏览器 + j5 真实返回）。
- 运行时底座：本机 `192.168.101.91`；虚拟机 `192.168.89.128` 提供 Nacos 8848 / Redis 6379 / MySQL 3306（**PG 5432 未起**）；本机原生 PostgreSQL 16.15 @5432（库 `ragent`）。
- 工具链实测：Python 3.14.7 = `D:\DownloadPackage\environment\python.exe`；uv 0.13.1 = `C:\Users\a\.local\bin\uv.exe`（不在 PATH）；JDK17 = `D:\DownloadPackage\environment\jdk-17.0.20.1+1`（PATH 上的 java 是 JDK8，不能用于 Spring Boot 3）；mvn = `D:\DownloadPackage\Maven\apache-maven-3.6.3-bin\apache-maven-3.6.3\bin\mvn.cmd`；Git Bash = `D:\DownloadPackage\environment\Git\Git\bin\bash.exe`（不在 PATH）。
- Git：父仓库 `main`，**单仓模式**（`zero-one-10wms/*` 全部为 mode 100644 普通文件，无 gitlink）；历史嵌套仓库 `zero-one-10wms/.git` HEAD `7ef08d8` 不作为提交目标。
- 标准路径：启动 `cd zero-one-10wms && ./init.sh --quick`（Git Bash）；验证 `--quick` → `--cpp` → 按功能 `--java <module>` / `--frontend` / `--verify` / `--agent`。

## 当前阻塞

- **F-002 已解除**：本机具备 cmake + ninja + MSVC 14.44，`wms-c3-chuweiguanli` 已真实编译并在 8103 运行；详情/托盘删除/列错位/透传/仓库属性/导入结果六处缺陷修复后，四页在真实浏览器中正常渲染。
- **F-004 已解除**：本机 cmake + Ninja + MSVC 14.44 可真实编译 C++；Nacos/MySQL/Redis 可用，gateway/login/C++ 8103 已启动，真实登录与 `/chuweiguanli/**` 业务查询经网关返回 200，状态 `passing / e2e_pass`（证据 `harness/evidence/F-004.md`）。
- **F-074（灰区→清货区同桶转移）登记为 blocked**：`S1LedgerOp.TRANSFER_IN` 只接受源桶 `IN_TRANSIT`，灰区与清货同属 `ON_HAND`，同桶移库动作待会签（`harness/plans/s1-open-signoffs.md` A1）后再实现；证据 `harness/evidence/F-074.md`。
- **S1 tick 自 2026-12-02 09:40 起不再落快照**（租约仍在每个 5 分钟槽位轮转；网关 10001、j7 10710、login 10200 均在线且不带令牌返回 401 而非 503）：取证与恢复步骤见 `harness/plans/s1-tick-outage-2026-12-02.md`；待带 `WMS_AGENT_SERVICE_API_KEY` 的终端跑探针并用 `24e78d6` 新代码重启 11200 定性。
- **生产上线待办（与 dev 收口无关）**：业务确认 prod 温度词表/阈值/间隔；518 接口角色矩阵落库后开启 `deny-unregistered`；prod 独立凭据初始化与轮换；定时巡检 / 失败恢复 / 监控 / 保留期观察。

## 下一步

- M1a 十片（F-018、F-019~F-027）与 **M1b 十一项 F-028~F-038** 已收口；F-004 运行时基线已闭环。**影子取证已工具化**（F-038）：每天跑一次 `python harness/tools/shadow_observe.py capture --token-file <令牌文件> --out-dir harness/data/shadow-observations` 并在收口时 `verify`，连续 7 天的 `shadow.status` 才是 TBD-3 的证据，缺日或降级日要重跑窗口。**TBD-1/TBD-3 退出证据现受数据量阻塞**：测试环境 `wm_ops_state_event` 仅 10 行/1 天、显式扫描 0.50、仅 `NORMAL` 一桶、0 峰值日，且含 `TEST-*`/`PROBE-*` 探针行（回放闸门整批拒绝）；`wm_om_notice_h/i`、`wm_notice_conf` 均 0 行，`md_cus` 仅 3 个货主。**2026-11-30 已由工程侧创建生产只读账号 `wms_s1_ro`（8 张表仅 SELECT，口令只存用户级环境变量与 gitignored 文件，不入库）并按用户指定把窗口定为 2026-11-30→2026-12-14**；预检 `NO-GO`（未来窗口无数据，回溯窗口仍只有 1 天/10 行/0.50），即**本环境无 14 天历史**，到期后需重跑预检或换有历史的生产库，不得为凑门槛造数。**渠道映射承接方案已出**（`harness/plans/s1-channel-mapping-acceptance.md`）：四级优先级规则表（`ORDER_CHANNEL`→`OWNER_THIRD`→`OWNER_CLASS_ORDER`→`OWNER_ONLY`→未命中 `UNKNOWN` Fail-Safe）+ TBD-3「京东/猫超 ≥40%」= 分层过采样配比（高门槛 ≥80 单）+ 小样本兜底条款（<80 单则高门槛 100% 全量复核、其余补足或拉长窗口）；**规则内容属业务前置门禁**（规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人），工程侧只承接求值器与留痕，5 条待实施项列在方案 §7，本轮未实施。**影子取证已挂计划任务**：Windows `S1-Shadow-Daily-Capture` 每天 22:00 调 `harness/tools/shadow_daily.py`（dev-only 护栏 + 专用只读账号 `s1_shadow_ro` 取令牌→写 Redis `s1_shadow_ro:token`→`capture`→`verify`），日志 `harness/data/shadow-observations/daily.log`；2026-11-30 计划任务实测 `exit=0`，`admin:token` 未被覆写。**M2 冻结前预审材料已补齐**：`harness/plans/M2-interface-contract-draft.md`、`M2-state-machine-draft.md`、`M2-test-plan-draft.md`、`M2-freeze-review-agenda.md`（含 D1~D6 待裁与 TBD-1/3/4 证据仪表盘）。缺口报告 `harness/evidence/EVIDENCE-GAP.md`、采集协议 `harness/plans/M1b-exit-evidence-plan.md`、生产入口 `harness/tools/prod_sampling.py`、闸门 `harness/tools/replay_backtest.py`。M2 冻结评审清单已备并于 2026-11-30 完成 31 项预审（`A/A-` 4 项、`B` 9 项、`C` 18 项，报告 `harness/evidence/M2-freeze-pre-review.md`）；预审四项前置：按真实库修订附录 F 列名、补「账本 DDL 草案（V023+）」作为评审附件、对账 1 口径去掉 `kuctype` 中文依赖、`TEST-*`/`PROBE-*` 数据一律不得作为数量比对证据。**2026-11-30 16:20 已产出评审输入三件套草案（20:20 按外部评审纠偏：早期 PG 版 V023 作废、`PUTAWAY`/`ALLOCATE` 以 §6.6 为准、擅增的两张设计外表撤销、`chl_shl` 语义待生产样本判定）**：`harness/plans/M2-appendix-F-revision-draft.md`（附录 F 修订）、`harness/plans/M2-ledger-ddl-mysql-draft.sql`（账本 DDL 草案，**MySQL `zo_wms`**，未纳入迁移目录）、`harness/plans/M2-reconciliation-sql-draft.sql`（对账 1~3 + 守恒自检）；18 项 C 的「载体缺失」已解除，但**载体齐备 ≠ 冻结通过**，仍需评审会逐项判定。评审会待裁四项：1.1 八列主键 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`（`location_code`←`ku_wei_bian_ma`、`pallet_id`←`wm_to_up_goods.bin_id`，不用 `um_id`）、2.1 `PUTAWAY`/`TRANSFER_*` 触发点范围、6.1/6.2 容忍度、6.3 **`chl_shl` 语义**（实测附录 F 的 `goods_qua × chl_shl = base_goodscount` 6 行仅 2 行成立，同单位比较 6/6 成立 → 裁定前 RECON_2 只告警不熔断）。另实测修正：批次事实源是收货 `wm_in_qm_i.goods_batch`（四张作业表都有 `goods_batch`，`wv_stock` 没有）；污染标记列是 `id`（`TEST-UP-0-*`/`TEST-DOWN-0-*`），`wm_to_down_goods.order_id` 46/46 为 NULL；批次维度 dev 6/6 全 unmatched，须等生产只读数据。其余可推进项：`psycopg-pool` 待性能证据；F-002 的导入 xlsx / FastDFS / 托盘删除成功路径未覆盖。
- **M1b 仅限 dev 影子；M2 已于 2026-11-30 22:44 会签「架构可冻结 / 运行态不放行」，可按附录 F 拆片实施（默认开关关闭、逐片合入）；M3 live 未放行——不得开工。**

> F-093~F-105 的逐片小节已归档：`harness/progress-archive/2026-12-02.md`（本文件只留指针，避免两处事实分叉）。

## 单拍记账与影子观测（F-110 / F-112，正文已归档）

- F-110：`wms_agent.agent_s1_tick_runs` 每拍必落一行（`ok/degraded/skipped/failed` + 分段耗时），V023 已落 `ragent` 与 `wms_agent_scan_test`；常驻进程仍是旧代码，A7 的 P50/P95 待满窗。
- F-112：`shadow_observe.py` 新增 `snapshot_continuity()`（当日有快照 + 最近一拍 ≤30 分钟 + 缺拍 ≤10%），今日 `gapMinutes=658 / missingRatio=0.526` 判不可用；`harness/tools/tests` 216 passed。
- 两节全文见 `harness/progress-archive/2026-12-02.md`。

## S2 S0 写安全底座（F-113，2026-12-02）

- `agent_*` 四主表 + 两归档表已落 dev `zo_wms`（`migrate_s2_s0_write_safety.sql`，全 `IF NOT EXISTS`，二次执行 OK）；`AgentIdempotencyGate` 三阶段（Phase1 `REQUIRES_NEW` 占位必须活过业务回滚 / Phase2 业务事务内 `complete` / Phase3 回滚后带 `IN_PROGRESS` 守卫置 `FAILED`），读取时就地回收 30 分钟以上 Stale；**不与 `s1_*` 合并**，用 `scenario_code` 分栏。`AgentExecGrantLedger` 撞 `jti` 即重放，`isConsumed` 新表优先、缺表回落 `s1_exec_grant_used`。
- 验证：`s2_s0_ddl.py --apply --check` 退出码 0、工具单测 6 passed、`AgentIdempotencyMySqlIT` **9 passed**（MySQL 8.0.20），证据 `harness/evidence/F-113.md`。**未验证**：HTTP 事务边界、100 并发死锁率、Stale 未接调度、`s1_exec_grant_used` 仓库迁移未执行（需与 S1 约定停窗）；**坑**：`pom.xml:59` 默认 `skipTests=true`，跑 IT 必须显式 `-DskipTests=false`。

## 本轮 S2 A0 月台锁锚（F-114，12-02 21:4x 首版 / 12-03 09:2x 评审返工）

- `wm_dock_lock_anchor`（PK `warehouse_code + canonical_dock_id`）已落 dev `zo_wms`；`DockKeyResolver` 把 `plat_id` 归一到 `ba_platform.id`（`PT01`→`P01`），同码多 id 返 409，`ResolvedDock` 把该月台全部写法带给压台检查，不缓存。
- 加锁 `INSERT IGNORE` + `SELECT … FOR UPDATE`，会话级 `innodb_lock_wait_timeout` 用完还原、不碰 autoCommit；只接 `addPlatIo`/`updatePlatIo`（文档写的 cancel/arrive/depart 代码里不存在）。
- 评审返工 5 项（P0×2 漏扫 `project.s2` 启动崩、跨写法漏拦双占；P1×2 离场被挡、换台只锁单边；P2×1 会话变量不还原）已全修；`DockLockAnchorMySqlIT` 19 + 离线 11 + j7 全量 215 全绿，证据 `harness/evidence/F-114.md`。

## 本轮 S2 上架任务表（F-115，2026-12-03 09:5x~10:1x）

- `migrate_s2_up_task.sql` 落 `wm_up_task`（26 列、`uk_up_task_idem` 幂等键、`chk_up_task_qty` 直写超量返 3819）与 `wm_s2_legacy_up_anomaly`（10 列，复合 PK `(wm_in_qm_i_id, anomaly_type)`），dev 二次执行 OK；`UpTaskStatus` 十字状态跃迁表按语义推导、**待业务签署**。
- `WmUpTaskRepository` 原生 JDBC + `DataSourceUtils`：建任务靠唯一键撞键后回读，不先查后插；上架数量只增不减，命中 0 行必须区分版本冲突与超量（409 `UP_TASK_OVER_SHELVED`，首版写错被真库用例抓出）；`UpTaskStatusTest` + `WmUpTaskMySqlIT` **20 passed**，证据 `harness/evidence/F-115.md`。
- **未验证**：跃迁表未签署、HTTP 层未接、并发未压测、Stale 未接调度、历史异常分流 SQL 未实现；7 读口顺延 F-116。

## 本轮 S2 读口与异常分流（F-116~F-124，2026-12-03 10:1x~13:5x）

- 「7 读口」在文档里只有口径没有名单：按代码枚举实为 9 个（4 待办 + 4 上架下架统计 + 1 费用），登记表 `S2DashboardReadPort` 把路径/键/是否被 00:01 定时任务预热钉死，`s2_read_ports.py` 与代码逐键对账。
- 失效器经 `DashboardCacheEvictor` 接口隔离 Redis 依赖（j6/j7 无 spring-data-redis，直接 mock 实现类会 `NoClassDefFoundError`）；上架 `batchShelf`、待上架删除/改量/改储位/改日期、下架改量/硬删/删任务均只在 `affectedRows>0` 时于提交后失效。
- 验证：审计 PASS（9/9/9）、工具 8 passed、Java 11+2（F-116）与 8+8（F-117）全绿；证据 `harness/evidence/F-116.md`、`F-117.md`。**未验证**：真实 Redis 端到端、`wm_in_qm_i` 插入（收货侧，不在本仓）未接、并发未压。
- 待上架净余量三处谓词不同（A 首页 `bin_sta='N'`、B 列表 `<>'Y' OR IS NULL`、C 账本 `IN('N','I')` 且用 `base_goodscount`），`s2_pending_balance.py` 只读对账（9 例 + dev 实测），建议以 C 为准待签署；证据 `harness/evidence/F-118.md`。
- 真实 Redis 端到端（F-119）：`S2DashboardEvictorRedisIT` 连 dev Redis（需 AUTH，密码走系统属性不落库）5 例全绿——删对 8 键、不误删同前缀键、二次调用返 0、`afterCommit` 前不删；F-116 的「真实 Redis 未验证」边界就此关闭。
- 待办四口口径登记（F-120）：待收货取 `wm_im_notice_i.bin_pre='N'`，**在 S1 视图里没有对照**（通知单不是实物账）；`bin_sta` 跨表不同义（`wm_in_qm_i` 的 N=待上架，`wm_om_qm_i` 的 N=拣货中、I=待拣货）；账本视图按 `bin_id` 联接 `md_bin` 会**整行滤掉**占用——dev 4 行夹具在首页算 119 件、账本可见 0 行，`s2_todo_ports.py` 连跑两次结果稳定（退出码 2 即「判定为漂移」）。
- M0b 库位预占代码侧预研（F-121）：`wm_bin_reservation` 26 列，活跃位唯一性交给 STORED 生成列 `active_flag`（终态为 NULL，不参与唯一键比较，故释放后可再占）；回收按 `reservation_kind` 选列（隔离/移库等待只看 `max_hold_until`）；离线 16 + 真库 12 全绿，**未接线**（M2 口径未签）。
- 历史待上架异常分流（F-122）：按用户给定口径落三类判定——关联键 `COALESCE(NULLIF(TRIM(wm_to_up_id),''), NULLIF(TRIM(order_id_i),'')) = q.id`（禁按 `cus_code+bin_id` 聚合）、基数无效即短路、`bin_sta='Y'` 的「量对不上」与「超量」允许共存；写入 `INSERT IGNORE` + 带 `resolved_flag=0` 守卫的 `UPDATE ... JOIN`，**已人工裁定行的指标一并冻结**。真库 11 例全绿；dev 两表基数/关联键全空，只能靠夹具验证。证据 `harness/evidence/F-122.md`。
- 读口登记一致性检查（F-124）：把「8 读口 / 9 键」钉成一条可跑检查（枚举 9 项 = 常量 9 个、上架域 8 个、待办四口齐备、文档出现「8 读口」且未说明的「7 读口」不得复活），工具 9 例 + 真仓库断言全绿。证据 `harness/evidence/F-124.md`。

## 历史轮次（正文已外置）

- F-106~F-109 四节正文与 2026-11-28~12-02 各轮小节、F-018~F-092 逐片记录均见 `harness/progress-archive/`；归档口径：正文只留一份，此处只留指针。
