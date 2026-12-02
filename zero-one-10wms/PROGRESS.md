# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-12-02
- 登记队列：**78 条 passing，1 条 in_progress（F-074）**，0 blocked；M2 已落 F-039（账本 DDL）、F-040（记账核心）、F-041（PUTAWAY 钩子）、F-042（ALLOCATE 钩子）、F-043（TRANSFER_OUT/IN 钩子）、F-044（DEDUCT 钩子）、F-045（期初回填停窗作业）、F-046（小时级三方对账与冻结熔断）、F-047（出库终态白名单落表）；另 F-048（渠道映射初版导入门禁，只读工具）、F-049（M3 前置 1：统一幂等查询端点，只读对账）、F-050（M3 前置 2：通知 Outbox 状态机）、F-051（M3 前置 3：跨库补偿异步对账）、F-052（M3 首个真实写端点：外包派工 `OUTSOURCE_CALL`）、F-053（协议测试 1/2 账本侧：并发撞键与在途重试）、F-054（Saga 步骤写入路径：`agent_s1_execution_steps` 生命周期）、F-055（Saga 调度器：按序推进、失败即停、逆序补偿）、F-056（协议测试 3：跨库补偿异步对账的 Python 侧端到端）、F-057（协议测试 4：Outbox 崩溃与人工恢复的真库端到端）、F-058（j2 的 S1 硬鉴权闭环：Outbox 写端点补 `@S1HardAuthorize`）、F-059（S1 配置登记：`system.yaml` 的 `s1` 开关块与一致性门禁）、F-060（状态机与 SLA 表的文档一致性校准）、F-061（影子观察窗口覆盖门禁）、F-062（三条 S1 证据门禁接进 `init.sh`：必过与只报告分流）、F-063（M2 第六类写点：撤销通知单释放占用 `RELEASE`）、F-064（协议测试 1/2 的 HTTP 侧：票据→幂等→业务写→回放）、F-065（M3 动作入口：`TTL_RELEASE` 释放高门槛预留，默认 dry_run）、F-066~F-069（Outbox 入队 + 客户通知 / `TTL_PROMO_LOCK` / `TTL_RESTORE` / 货主清货通知）、F-070~F-073（守恒性质用例 / M3 放行闸门验证 / 能力开关写入 / 执行前策略复核）、F-074（灰区清货转移，in_progress：`TRANSFER_IN` 只接受 `IN_TRANSIT` 桶，同桶转移口径待会签）、F-075（前端 S1 动作端点接口层 `src/apis/s1`）、F-076（前端 S1 执行台只读页 `views/s1/execution`）、F-077（恢复台只读步骤视图 `GET /agent/s1/executions/{id}/steps`）、F-078（执行台步骤与守卫抽屉）、F-079（S1 动作级权限 `use-s1-permission.ts`）、F-080（对账 2 单位换算误报取证，只读工具 + A9 会签项）。
- 门禁基线（2026-12-02 07:46 复跑）：全绿 —— Java `./init.sh --java-test` **60 类 592 tests**（surefire 聚合 files=60 / tests=592 / failures=0 / errors=0 / skipped=0）、Python 带真实 PG **1103 passed / 12 skipped**（2026-12-02 07:53 复跑）、harness 工具 **128 passed**、前端 106 passed / 10 failed（既有）、`./init.sh --quick` PASS（Java files=1222, endpoints=364, baseline=349, newDeclared=15, newUndeclared=0）、权限 baseline 349/349；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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
- **生产上线待办（与 dev 收口无关）**：业务确认 prod 温度词表/阈值/间隔；518 接口角色矩阵落库后开启 `deny-unregistered`；prod 独立凭据初始化与轮换；定时巡检 / 失败恢复 / 监控 / 保留期观察。

## 下一步

- M1a 十片（F-018、F-019~F-027）与 **M1b 十一项 F-028~F-038** 已收口；F-004 运行时基线已闭环。**影子取证已工具化**（F-038）：每天跑一次 `python harness/tools/shadow_observe.py capture --token-file <令牌文件> --out-dir harness/data/shadow-observations` 并在收口时 `verify`，连续 7 天的 `shadow.status` 才是 TBD-3 的证据，缺日或降级日要重跑窗口。**TBD-1/TBD-3 退出证据现受数据量阻塞**：测试环境 `wm_ops_state_event` 仅 10 行/1 天、显式扫描 0.50、仅 `NORMAL` 一桶、0 峰值日，且含 `TEST-*`/`PROBE-*` 探针行（回放闸门整批拒绝）；`wm_om_notice_h/i`、`wm_notice_conf` 均 0 行，`md_cus` 仅 3 个货主。**2026-11-30 已由工程侧创建生产只读账号 `wms_s1_ro`（8 张表仅 SELECT，口令只存用户级环境变量与 gitignored 文件，不入库）并按用户指定把窗口定为 2026-11-30→2026-12-14**；预检 `NO-GO`（未来窗口无数据，回溯窗口仍只有 1 天/10 行/0.50），即**本环境无 14 天历史**，到期后需重跑预检或换有历史的生产库，不得为凑门槛造数。**渠道映射承接方案已出**（`harness/plans/s1-channel-mapping-acceptance.md`）：四级优先级规则表（`ORDER_CHANNEL`→`OWNER_THIRD`→`OWNER_CLASS_ORDER`→`OWNER_ONLY`→未命中 `UNKNOWN` Fail-Safe）+ TBD-3「京东/猫超 ≥40%」= 分层过采样配比（高门槛 ≥80 单）+ 小样本兜底条款（<80 单则高门槛 100% 全量复核、其余补足或拉长窗口）；**规则内容属业务前置门禁**（规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人），工程侧只承接求值器与留痕，5 条待实施项列在方案 §7，本轮未实施。**影子取证已挂计划任务**：Windows `S1-Shadow-Daily-Capture` 每天 22:00 调 `harness/tools/shadow_daily.py`（dev-only 护栏 + 专用只读账号 `s1_shadow_ro` 取令牌→写 Redis `s1_shadow_ro:token`→`capture`→`verify`），日志 `harness/data/shadow-observations/daily.log`；2026-11-30 计划任务实测 `exit=0`，`admin:token` 未被覆写。**M2 冻结前预审材料已补齐**：`harness/plans/M2-interface-contract-draft.md`、`M2-state-machine-draft.md`、`M2-test-plan-draft.md`、`M2-freeze-review-agenda.md`（含 D1~D6 待裁与 TBD-1/3/4 证据仪表盘）。缺口报告 `harness/evidence/EVIDENCE-GAP.md`、采集协议 `harness/plans/M1b-exit-evidence-plan.md`、生产入口 `harness/tools/prod_sampling.py`、闸门 `harness/tools/replay_backtest.py`。M2 冻结评审清单已备并于 2026-11-30 完成 31 项预审（`A/A-` 4 项、`B` 9 项、`C` 18 项，报告 `harness/evidence/M2-freeze-pre-review.md`）；预审四项前置：按真实库修订附录 F 列名、补「账本 DDL 草案（V023+）」作为评审附件、对账 1 口径去掉 `kuctype` 中文依赖、`TEST-*`/`PROBE-*` 数据一律不得作为数量比对证据。**2026-11-30 16:20 已产出评审输入三件套草案（20:20 按外部评审纠偏：早期 PG 版 V023 作废、`PUTAWAY`/`ALLOCATE` 以 §6.6 为准、擅增的两张设计外表撤销、`chl_shl` 语义待生产样本判定）**：`harness/plans/M2-appendix-F-revision-draft.md`（附录 F 修订）、`harness/plans/M2-ledger-ddl-mysql-draft.sql`（账本 DDL 草案，**MySQL `zo_wms`**，未纳入迁移目录）、`harness/plans/M2-reconciliation-sql-draft.sql`（对账 1~3 + 守恒自检）；18 项 C 的「载体缺失」已解除，但**载体齐备 ≠ 冻结通过**，仍需评审会逐项判定。评审会待裁四项：1.1 八列主键 `(warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id, goods_batch, pro_data)`（`location_code`←`ku_wei_bian_ma`、`pallet_id`←`wm_to_up_goods.bin_id`，不用 `um_id`）、2.1 `PUTAWAY`/`TRANSFER_*` 触发点范围、6.1/6.2 容忍度、6.3 **`chl_shl` 语义**（实测附录 F 的 `goods_qua × chl_shl = base_goodscount` 6 行仅 2 行成立，同单位比较 6/6 成立 → 裁定前 RECON_2 只告警不熔断）。另实测修正：批次事实源是收货 `wm_in_qm_i.goods_batch`（四张作业表都有 `goods_batch`，`wv_stock` 没有）；污染标记列是 `id`（`TEST-UP-0-*`/`TEST-DOWN-0-*`），`wm_to_down_goods.order_id` 46/46 为 NULL；批次维度 dev 6/6 全 unmatched，须等生产只读数据。其余可推进项：`psycopg-pool` 待性能证据；F-002 的导入 xlsx / FastDFS / 托盘删除成功路径未覆盖。
- **M1b 仅限 dev 影子；M2 已于 2026-11-30 22:44 会签「架构可冻结 / 运行态不放行」，可按附录 F 拆片实施（默认开关关闭、逐片合入）；M3 live 未放行——不得开工。**

- 11-28 harness 重构小节已归档，见 `harness/progress-archive/2026-11-28.md`
- 11-28 真实浏览器验收小节已归档，见 `harness/progress-archive/2026-11-28.md`
- F-027 五角色验收小节已归档，见 `harness/progress-archive/2026-11-29.md` 与 `harness/evidence/F-027.md`
- F-028 轴四 dev 影子小节已归档，见 `harness/progress-archive/2026-11-29.md` 与 `harness/evidence/F-028.md`
- F-029 常驻 dev tick 调度小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-029.md`

- F-030 批次效期可信度来源接入小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-030.md`

- F-031 TBD-3 分层抽检协议小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-031.md`

- F-032 降级总闸自动滞回小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-032.md`。
- F-033 每日 12 项 KPI 聚合小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-033.md`
- F-034 协议级必测 5/6/7 小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-034.md`
- F-035 TBD-1 轴一退出证据评估器小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-035.md`

- F-002 C++ 储位修复与真实 8103 验收小节已归档，见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-002.md`

- M2 冻结准备三件套（附录 F 修订草案 / 账本 DDL 草案 V023 / 对账口径 SQL）小节已归档，见 `harness/progress-archive/2026-11-30.md`，正文在 `harness/plans/M2-*.{md,sql}`

- F-036 渠道映射工程片小节已归档，见 `harness/progress-archive/2026-11-30.md`。

## 2026-11-30 下午至晚上的四节本轮记录（已外置）

- F-037 渠道未映射占比观测、M2 跨栈写入点核查、`bin_sta` 分表写死、`file:line` 断言机器复核
  → 正文见 `harness/progress-archive/2026-11-30.md`。

- M2 冻结会签（D1~D6 + Q1~Q5）与 F-039 开工小节已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/M2-freeze-signoff-2026-11-30.md`。

- F-039 交付（M2 切片 1：三份 MySQL 迁移 + 独立 schema 冒烟）小节已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-039.md`。

- M2 切片 2：账本记账核心小节已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-040.md`。
- M2 切片 2 补验：真实 MySQL 集成验证小节已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-040.md`。

- 本轮 M2 切片 3：上架（PUTAWAY）钩子接入小节已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-041.md`。
- M2 切片 4（ALLOCATE 钩子 + 账本上移 wms-common）正文已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-042.md`
- M2 切片 5（TRANSFER_OUT + TRANSFER_IN 钩子）正文已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-043.md`
- M2 切片 6（DEDUCT 钩子）正文已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-044.md`
- M2 切片 7（期初回填停窗作业）正文已归档，见 `harness/progress-archive/2026-12-01.md` 与 `harness/evidence/F-045.md`

> 本轮 M2 切片 7：小时级三方对账与冻结熔断（2026-12-01 16:0x~16:3x） —— 正文已外置到 `harness/progress-archive/2026-12-01.md`。

> 本轮 M2 切片 8：出库终态白名单落表（2026-12-01 16:4x~17:1x） —— 正文已外置到 `harness/progress-archive/2026-12-01.md`。

> 本轮 M2 数据源整改：渠道映射初版导入门禁（F-048，2026-12-01 17:2x~17:4x） —— 正文已外置到 `harness/progress-archive/2026-12-01.md`。

## M3 前置 1 与 2（F-049 幂等查询端点 / F-050 通知 Outbox 状态机，已外置）

> 正文已外置到 `harness/progress-archive/2026-12-02.md`（本节 3 行）；此处只留指针，避免热路径超 150 行。

## 本轮 M3 Saga 写入与调度器（F-054 / F-055，已外置）

正文见 `harness/progress-archive/2026-12-02.md`。摘要：F-054 落 `app/s1/execution_steps.py`（步骤生命周期 +
执行状态推导，19 例）；F-055 落 `app/s1/saga.py`（按序推进、失败即停、逆序补偿，11 例），并修掉
"正向键会伪造收敛"与"无可逆动作却置 COMPENSATING"两个缺陷。

## 本轮协议测试 3：跨库补偿的端到端取证（F-056，已外置）

正文已归档至 `harness/progress-archive/2026-12-02.md`：四个用例（收敛/查补偿键不查正向键/部分补偿不收敛/网关失败不算收敛）

## 本轮协议测试 4：Outbox 崩溃与人工恢复（F-057，已外置）

正文已归档至 `harness/progress-archive/2026-12-02.md`：六个用例（崩溃行绝不自动重发 /
迟到写回落 0 行 / 人工 RETRY_ONCE 递增栅栏 / 新栅栏被另一 worker 发出 / ABANDON 断链 /
裁决必须处于 MANUAL_CHECK 且有凭证）。

## F-058 ~ F-062（正文已外置到 `harness/progress-archive/2026-12-02.md`）

- **F-058 j2 的 S1 硬鉴权闭环**：`MsgmwApplication` 的 `@ComponentScan` 漏扫 `com.zeroone.star.project.s1.authorize` ⇒ `@S1HardAuthorize` 在 j2 是空注解；补扫 + 给 `cancel`/`resolve-manual` 加注解，8 例证明切面真拦截（401/403/放行/透传/只读不拦）。
- **F-059 配置登记与一致性门禁**：`system.yaml` 补 24 个 `s1` 键（值=代码默认值、ASCII-only），新增 `s1_config_parity.py` 判 MISSING/EXTRA/非 ASCII。
- **F-060 状态机与 SLA 校准**：61 条断言直接解析设计文档 §6.4 的两张表，与 23 条 `RULES`、9 类 `SLA_MINUTES` 逐行比对，结论全部对齐。
- **F-061 影子窗口门禁**：`shadow_coverage.py` 以索引最新日为锚点回溯 7 天、重算 sha256，当前 **2/7 天 ⇒ INCOMPLETE**。
- **F-062 门禁接入 `init.sh`**：三条门禁收进 `s1_gates.py`；配置一致性进默认路径、不一致直接 FAIL，其余打 `[WARN]`，`S1_GATES_STRICT=1` 才升级为失败。

## 本轮 F-063 ~ F-076（正文已外置到 `harness/progress-archive/2026-12-02.md`）

## 本轮恢复台只读步骤视图（F-077，2026-12-02 07:5x）

- **补的是什么**：`/executions/{id}/guard` 只说「能不能续跑」，不说「错在哪一步」；新增 `GET /agent/s1/executions/{execution_id}/steps` 读出 `agent_s1_execution_steps` 的逐步骤事实（`stepSeq/actionCode/status/idempotencyKey/errorCode/errorMessage`）。
- **装配**：`app/main.py` 只在 `store_backend == postgres` 且 `db_url` 存在时构造 `PostgresExecutionStepStore` 并放进 `app.state.s1_execution_step_store`，其余情况端点回 503 而不是假装空列表。
- **口径**：空表返回 200 + `stepCount: 0`（执行是否存在由 `/guard` 回答）；鉴权与 `/guard` 一致（服务令牌 403、非 `AUDIT_ROLES` 403、仓库范围不符 403）；读库异常只回异常类型名，不回 SQL。
- **验证**：新文件 `tests/test_s1_execution_steps_api.py` **7 passed**；全量带真实 PG **1103 passed / 12 skipped**；`./init.sh --quick` PASS。
- **未验证**：路由用例用假 store（真库 `steps()` 路径由 F-054 覆盖但未经此路由）、未经网关与 JWT、步骤无时间戳与分页、权限未按主责岗细分 —— 见 `harness/evidence/F-077.md` §5。

## 本轮执行台步骤与守卫抽屉（F-078，2026-12-02 08:0x）

- **补的是什么**：执行台只能看卡片状态，答不了「卡在哪一步」「现在能不能续跑」。抽屉把 F-077 的 `/steps`（逐步骤状态与失败码）与 F-052 的 `/guard`（只有 `PARTIAL_FAILED` 放行）并排放，二者语义不同必须分开显示 —— 把「不能续跑」画成「没有步骤」会把人往错误方向排查。
- **改动**：`src/apis/s1/index.js` 增 `fetchExecutionGuard`/`fetchExecutionSteps`；`views/s1/execution/index.vue` 增「操作 → 步骤」列（无执行号禁用）与 `el-drawer`（守卫标签 + 挂起步骤表 + 空态 + 两个独立错误块）。
- **实现要点**：`Promise.allSettled` 并发取两个端点，任一失败只影响自己那块；执行号兼容 `executionId`/`sagaId`，步骤载荷兼容 `steps`/`stepList`；空步骤不是错误。
- **验证**：`corepack pnpm build` → `✓ built in 25.77s`，产物 `dist/static/execution-DZxh1mUE.js` 含「不可续跑」；构建前该 chunk 不含此文案。
- **未验证**：两个端点未经网关与真实登录态联调（响应信封解包假设沿用 F-075/F-076）、快照卡片是否有执行号未核实、无浏览器端到端证据、步骤无时间戳列 —— 见 `harness/evidence/F-078.md` §5。

## 本轮 S1 动作级权限（F-079，2026-12-02 08:1x）

- **补的是什么**：文档 §6.5 第 3 条点名的 `use-s1-permission.ts` 根本不存在，S1 的 14 项原子动作在前端只有全站 `WRITABLE_ROLES`（cg/ckjl/gly）这种粗粒度判断，于是 `s1_ops` 看不到自己的 TTL 动作、`ckjl` 反而能看到只属于 `s1_cs` 的客户通知。
- **改动**：新增 `src/composables/use-s1-permission.ts`（`S1_ACTION_ROLES` 13 个动作、`MANUAL_ONLY_ACTIONS=["GRAY_SPECIAL_RELEASE"]`、`canDoS1Action/s1ActionsFor/isKnownAction/isManualOnlyAction/useS1Permission`，全部纯函数可测，**不扩大** `WRITABLE_ROLES`）；`menu-access.ts` 增 `PENDING_SENSITIVE_PREFIXES=["/outbound/load-check","/s1/execution"]` 与 `isPendingSensitivePath()`，`SENSITIVE_PATH_PREFIXES` 仍只有 `/inspection`。
- **为什么不直接启用前缀**：菜单来自后端 `t_s_function`，这两条前缀还没有菜单行，加进去会把仓库经理与管理员一起挡在 403 外；先登记意图，等菜单登记完成再整段搬。
- **验证**：新增 20 例（15 + 5）全绿；全量 vitest **142 passed / 1 failed**（唯一失败是既有 `src/apis/daycheck/temperature.test.ts` 真实 HTTP 404，与本片无关）。
- **未验证**：`LoginVO.roles` 返回编码还是名称未核实、页面尚未接入 `useS1Permission()`、待启用前缀依赖后端菜单登记 —— 见 `harness/evidence/F-079.md` §5。

## 本轮对账 2 误报取证（F-080，2026-12-02 08:2x）

- **发现的问题**：`applyDriftControl` 把「有修复单」等同于「要冻结」，而「修复单」来自 `goods_qua × chl_shl ≠ base_goodscount`。dev 库实测 **4 条不一致行，100% 是疑似口径误报**（`RL001` 数量与基本单位数量相等 150/60/40/90，`md_goods.chl_shl='50'`）⇒ 每小时对账都会给这 4 行开修复单并**冻结整仓**、账本停止写入。
- **本片不做的事**：**没改生产代码**。文档 §6.6 写「命中差异立即冻结关联储位/托盘/批次」，`feature_list` 的 F-046 行为文本写「单位换算不一致只出修复单」，两处口径冲突，属会签决策，不由代码单方面挑一边。
- **交付**：`harness/tools/reconcile_unit_probe.py`（245 行只读诊断 + `--json`）+ 8 例单测；把冲突登记为 `harness/plans/s1-open-signoffs.md` 的 **A9**，含 3 个待答问题（chl_shl 是否是这些行的换算系数、公式适用行、冻结粒度）。
- **顺带确认**：`md_goods.shp_bian_ma = wv_stock.goods_id` 命中 6 行、`id = goods_id` 命中 0 行 ⇒ mapper 的 join 键是对的；`chl_shl`/`goods_qua`/`base_goodscount` 非数字行均为 0 ⇒ 不是脏数据。
- **验证**：工具单测 8 passed；真库输出已贴进 `harness/evidence/F-080.md` §4。
