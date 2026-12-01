# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-12-01
- 登记队列：**53 条全部 passing**，0 blocked / 0 in_progress；M2 已落 F-039（账本 DDL）、F-040（记账核心）、F-041（PUTAWAY 钩子）、F-042（ALLOCATE 钩子）、F-043（TRANSFER_OUT/IN 钩子）、F-044（DEDUCT 钩子）、F-045（期初回填停窗作业）、F-046（小时级三方对账与冻结熔断）、F-047（出库终态白名单落表）；另 F-048（渠道映射初版导入门禁，只读工具）、F-049（M3 前置 1：统一幂等查询端点，只读对账）、F-050（M3 前置 2：通知 Outbox 状态机）、F-051（M3 前置 3：跨库补偿异步对账）、F-052（M3 首个真实写端点：外包派工 `OUTSOURCE_CALL`）、F-053（协议测试 1/2 账本侧：并发撞键与在途重试）。
- 门禁基线：全绿 —— Java `./init.sh --java-test` **51 类 504 tests**、Python 带真实 PG **982 passed / 12 skipped**、harness 工具 **51 passed**、前端 106 passed / 10 failed（既有）、`./init.sh --quick` PASS（Java files=1216, endpoints=363, baseline=349, newDeclared=14, newUndeclared=0）、权限 baseline 349/349；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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

## 本轮 M3 前置 1：统一幂等查询端点（F-049，2026-12-01 17:5x~18:2x）

- **为什么先做它**：协议测试 1~4 全挂在「同一个动作被重试」这一前提上；没有查询端点，调用方超时后只剩「认定失败」或「无条件重试」两条路，两条都可能重复执行。附录 C 给的第三条路是「先问再动」——键存在就看状态，不存在才可能是已回滚或仍在途。
- **落点**：j6-stockln 新包 `com.zeroone.star.stockln.s1.idempotency`（8 个生产类）+ `GET /stock/s1/idempotency/{key}` 与 `GET /stock/s1/idempotency?idempotencyKey=…`（后者专为 `comp:{exec_id}:{step_seq}` 这种带花括号的补偿键，`%7B` 解码后路径匹配会失败）+ `documents/02、项目需求/数据库/migrate_s1_m3_exec_safety.sql`（只建 `s1_idempotency_record` / `s1_idempotency_failure_log` 两张表，**不改任何 `execution_mode`**，M3 仍 🔴 未放行）。
- **判定契约**：`SUCCEEDED`→终态 + 原响应回放；`COMPENSATED`→终态；`COMMITTED_PENDING_RESP`→非终态、可重试；`NOT_FOUND`→非终态、可重试（原键 + 新 jti 退避重试）；`FAILED_TERMINAL`→非终态、**不可重试**（交人）；**认不出的状态一律 `HUMAN_REVIEW`**，既不当成功也不当可重试。
- **两条不妥协**：表不存在时抛 `S1IdempotencyUnavailableException` → 503，**不许伪装成 NOT_FOUND**（否则调用方会把「没验成」当「没执行过」再打一次）；null/空键在打库前就被拒（`verify(mapper, never())` 锁住）。
- **为什么不挂 `@S1HardAuthorize`**：那是「执行动作」的一次性授权（jti 一次性账），只读对账端点挂上去会与执行授权的重放账混淆；权限用 `@ResourcePermission(roles={"s1_sup"})`。
- **验证**：`S1IdempotencyLookupServiceTest` **15 passed**（0.69 s）；真库 `S1IdempotencyMySqlIT`（临时 schema `s1_idem_it`，MySQL 8.0.20）**11 passed**（2.47 s，含 DROP 两表后真实 Spring 异常翻译带 1146 上来 → Unavailable，finally 按迁移件重建并恢复 NOT_FOUND）；`./init.sh --java-test` **47 类 437 tests 全绿**；`./init.sh --quick` **PASS**；`zo_wms` 里 `s1_idempotency%` 表数前后均为 0（未污染开发库）。
- **踩坑**：`wms-java/pom.xml:59` 父 pom `<skipTests>true</skipTests>` → 不显式 `-DskipTests=false` 会**静默跳过全部测试**并打印 `Tests are skipped.`，最容易误判成「通过」；`*IT` 不在 surefire 默认 includes 内，必须 `-Dtest=` 点名；`-am` 必需（父 pom 的 `revision` 属性）。
- **证据**：`harness/evidence/F-049.md`（含 8 条未验证边界：写入侧未实现、HTTP 层未跑、j7/msgmw 对端未实现、锁等待超时 409 未覆盖、422 hash 不一致未覆盖、性能未测、角色集待会签、128 字符上限未压测）；`feature_list.json` 新增 **F-049 `passing`**（49 条 / 27052 字节）；同轮把 `passing` 条目里重复的 `verification`/`notes` 收敛为单一 `evidence` 指针（30720 上限治理）。
- **仍未验证**：`NOT_FOUND` 在途重试要等写入侧落地才能端到端验；j7 与 msgmw 的对账端点尚未实现（附录 C 要求三处一致）；M3 仍不放行——**账本总开关继续 false**。
- 下一步：M3 前置第 2 件 **Outbox**（已完成，见下一节）。
## 本轮 M3 前置 2：通知 Outbox 状态机（F-050，2026-12-01 18:2x~19:0x）

- **为什么现在做**：协议测试 4（Outbox 崩溃与人工恢复）唯一依赖它；且「通知重复发送」在客服侧比漏发更难解释，所以整片设计偏向「宁可停下问人，也不自动再发一次」——租约过期（发信途中崩溃，无法判定是否已送达）一律转 `MANUAL_CHECK`，只有确定没送达的可重试失败才进退避。
- **落点**：`wms-j2-msgmw` 新包 `com.zeroone.star.msgmw.s1.outbox`（17 个生产类）+ `migrate_s1_m3_exec_safety.sql` 追加 `s1_notice_outbox`（19 列 / 2 唯一键 / 1 轮询索引），文件头「待建」只剩 `s1_outsource_dispatch`；`MsgmwApplication` 补 `@EnableScheduling`。
- **状态机**：`PENDING →(claim 租约+fence+1)→ SENDING → markSent(SENT 终态) / reschedule(PENDING，30/60/120/240/480s 退避，5 次后 DEAD) / markDead / markManualCheck`；`PENDING →cancel→ CANCELLED`；`SENDING →(租约过期 sweep，唯一无 token 推进)→ MANUAL_CHECK →(RETRY_ONCE 递增 token / ABANDON)→ PENDING / DEAD`。
- **不妥协的两条**：所有状态推进都是 `WHERE status=? AND fencing_token=?` 的比较并交换，影响 0 行只 WARN 不覆盖；租约过期**绝不自动重试**，人工裁决必须带 `manual_evidence`（空白也拒），证据写成 `RETRY_ONCE|ABANDON；operator=<id>；<证据>`。
- **发信端口**：`S1NoticeSender` 四分类 `SENT/RETRYABLE/PERMANENT/UNKNOWN`；默认 `S1NoopNoticeSender` 返回 `UNKNOWN`（→ MANUAL_CHECK），不谎报已发；`s1.notice.worker.enabled` 默认 **false**。
- **修掉的真实缺陷**：`sweepExpiredLeases` 原写法先 `lease_owner=NULL` 再 `CONCAT(...IFNULL(lease_owner,''))`，受 MySQL「UPDATE SET 从左到右求值」影响，证据永远缺 owner（真库实测 `LEASE_EXPIRED:O1:f1:`）→ 已把 `manual_evidence` 挪到置空之前；`resolveManual` 只拒 null 不拒空白 → 改 `trim()` 判空并把动作名/操作人写进证据。
- **验证**：单测 **44 passed**（退避 9 / 服务 24 / worker 11）；真库 `S1OutboxMySqlIT`（临时 schema `s1_outbox_it`，MySQL 8.0.20）**14 passed**（含两连接 SKIP LOCKED 不重叠、token 双条件 CAS、租约过期转人工、两个唯一键 1062）；`./init.sh --java-test` **50 类 481 tests 全绿**；`./init.sh --quick` **PASS**；`zo_wms` 里 `s1_notice_outbox` 前后均为 0 张（未污染开发库）。
- **踩坑**：`init.sh --java-test` 的 `-pl` 模块列表是第四处要同步的地方（前三处 `test_filter` / surefire 报告清单 / 计数文案），漏加会报「巡检前置 Java 测试执行记录不完整」；本机 Git Bash 对 `cd /d/Learning/code/AIWSMSproject` 报 No such file（`ls` 却能看到），可行的跑法是先用 PowerShell `Push-Location` 到目录再调 `bash -lc './init.sh …'`。
- **证据**：`harness/evidence/F-050.md`（含 8 条未验证边界：真实发信未接、HTTP 层未跑、worker 未真实运行、退避时间线未验、并发未压测、resolve-manual 角色集待会签、payload_json 未脱敏、`s1_outsource_dispatch` 未建）；`feature_list.json` 新增 **F-050 `passing`**（50 条 / 27800 字节）。
- **仍未验证**：真实通道（`POST /message/s1/send`）不存在，所以「发出去」目前只到 MANUAL_CHECK 为止；msgmw 侧幂等对账端点未实现，附录 C 的三处对账还不齐；M3 仍不放行——账本总开关继续 false。
- 下一步：M3 前置第 3 件 **跨库补偿对账器**（`S1CompensationReconciler` 60s 收敛、`/resume` 强守卫 `PARTIAL_FAILED`）；再之后协议测试 1~4。

## 本轮 M3 前置 3：跨库补偿异步对账（F-051，2026-12-01 19:1x~19:4x）

- **为什么现在做**：补偿做在 MySQL、状态记在 PG，两边会错开（MySQL 补偿已提交、PG 的 `UPDATE` 失败）。没有对账器时执行会永久卡在 `COMPENSATING`，卡片回不到 `PENDING_ACTION`，恢复台看起来像"正在补偿"而实际早已补完。设计文档 §6.3 契约 3 的解法是让对账器做幂等查询的消费者：拿 `comp:{exec_id}:{step_seq}` 每 60 秒问一次。
- **落点**：`wms-agent/app/s1/` 新增 `compensation.py`（367 行领域层：键工厂 / 视图分类 / 收敛计划 / `/resume` 守卫 / `S1CompensationReconciler`）、`compensation_store.py`（160 行 PG 端口）、`idempotency_source.py`（68 行网关端口）、`compensation_runner.py`（92 行 60 秒调度）；`config.py` 三条设置；`main.py` 装配；`router.py` 两个端点。
- **判定契约**：`SUCCEEDED`/`COMPENSATED` → 收敛；`NOT_FOUND`/`COMMITTED_PENDING_RESP` → 在路上等下一轮；`FAILED_TERMINAL` → 写 `COMPENSATION_STUCK` 证据并升级、**不动执行状态**；认不出的状态一律按"卡死"升级（猜成已收敛是伪造，猜成在路上是拖延）。
- **三条硬规则**：① 只在**全部**步骤收敛时才把执行推到 `COMPENSATED`（部分收敛只写步骤行）；② 没有步骤事实时给 `ESCALATE NO_STEP_FACTS`，既不动状态也不写卡死——把"缺件"与"事故"分开；③ `/resume` 守卫按**状态白名单**而非黑名单，只有 `PARTIAL_FAILED` 可恢复，`COMPENSATED` 被允许恢复就等于把已回滚的执行再跑一遍正向 Saga。
- **端点**：`POST /s1/executions/compensation/reconcile`（手工触发一轮，管理层/主管）；`GET /s1/executions/{execution_id}/guard`（只读：状态 + 是否可恢复 + 不可恢复原因），明确不做 Saga 重放本身。
- **修掉的缺陷**：`IdempotencyView` 三个字段原为必填（改成默认值，符合"缺失按不肯定处理"）；`config.py` 用 PowerShell `Insert` 时缺末尾换行导致 `)    service_warehouse` 粘连、42 个收集期 error。
- **验证**：`tests/test_s1_compensation.py` **42 passed**；`tests/test_s1_axis4_shadow.py` 12 passed / 2 skipped（只读路径白名单补 `/stock/s1/idempotency`）；全量 **982 passed / 12 skipped**（带 `WMS_AGENT_TEST_DB_URL`，223s）。
- **证据**：`harness/evidence/F-051.md`（8 条未验证边界：真 MySQL 补偿链路未跑、`COMPENSATING` 无产生者、步骤事实表无写入方、60s 无观测、无并发压测、`COMPENSATION_STUCK` 不在设计枚举需会签、`/guard` 无进度读模型、batch 串行无测量）；`feature_list.json` 新增 **F-051 `passing`**（51 条 / 28601 字节）。
- **仍未验证**：`/compensate` 与 `/resume` 写端点未实现，`COMPENSATING` 目前是空集；M3 仍不放行——`live` 需逐动作安全评审。
- 下一步：**协议测试 1~4**（幂等并发撞键 409、NOT_FOUND 在途重试、跨库补偿 60s 收敛 + `/resume` 409、Outbox 崩溃转 MANUAL_CHECK），三件套已到齐，可以先补 1~4 的验收脚本；之后才是 M3 逐动作 `live` 评审。

## 本轮 M3 首个真实写端点：外包派工（F-052，2026-12-01 23:4x~2026-12-02 00:1x）

- **为什么是它**：F-049~F-051 落的是基础设施，仓库里到那一刻**没有任何端点同时具备**「一次性 ExecGrant 票据 + 幂等门闩 + 业务表写 + 可逆补偿」。协议测试 1（并发撞键）与 2（`NOT_FOUND` 在途重试）需要真实靶子才能开跑。选 `OUTSOURCE_CALL` 的硬理由来自设计文档 §6.5：归属 `wms-j7`、**本侧新表**、不动 C++ 计费，补偿只是 `DISPATCHED → CANCELLED` 一条可逆迁移。
- **落点**：`migrate_s1_m3_exec_safety.sql` 追加第 4 表 `s1_outsource_dispatch`（`uk_outsource_exec` 是「一次执行只能派一次工」的数据库级落点）+ j7 新包 `s1/exec`（Service / Row / Properties）+ `s1/dto`、`s1/vo`、`s1/mapper` 各若干 + `POST /outbound/s1/outsource-dispatch` 与 `.../compensate`。
- **补偿复用同一动作码**：动作码 = 「这份授权允许干什么」，补偿与正向改的是同一张派工单，区别只在方向与幂等键（`comp:{exec_id}:{step_seq}`）；给补偿新造动作码等于要签发方多学一个码。
- **默认 dry_run**：`s1.m3.write-enabled=false`。两个端点能被打穿、被演练，但一行业务表都不写，且照常算费用与单号——只读演练要能看到「真写会写成什么」。改成 true 属 M3 逐动作评审的放行动作，不是代码动作。
- **本片修掉的两个真缺陷**（测试先发现）：① 补偿把 `executed` 硬编码成 `true`，「已撤销过、本次什么都没做」的回执也报执行了；② `markForwardCompensated` 因 `S1IdempotencyContext.current()==null` 早退，非 HTTP 上下文永远不把正向记录置 `COMPENSATED`。
- **验证**：`S1OutsourceCallServiceTest` **23 passed**；真库 `S1OutsourceCallMySqlIT`（临时 schema `s1_m3_outsource_it`，MySQL 8.0.20）**6 passed**，证明新加建表语句在真库可执行、唯一键真在库层挡重复、`cancel` 条件更新只影响 `DISPATCHED`；`./init.sh --java-test` **51 类 504 tests 全绿**；`./init.sh --quick` **PASS**。
- **踩坑**：`wms-java/pom.xml:59` 的 `<skipTests>true</skipTests>` 让 `mvn test` 打印 `Tests are skipped.` 仍 BUILD SUCCESS —— 必须显式 `-DskipTests=false`；`*IT` 不在 surefire 默认 includes 内，要 `-Dtest=` 点名。
- **证据**：`harness/evidence/F-052.md`（含 8 条未验证边界：write-enabled 未放行、未接 `agent_s1_execution_steps`、并发撞键未压测、`COMPLETED` 无正向路径、金额只入台账、网关白名单未对齐、前端未接、角色串未与种子表交叉验证）；`feature_list.json` 新增 **F-052 `passing`**（52 条 / 29308 字节）。

## 本轮协议测试 1/2 账本侧取证（F-053，2026-12-02 00:2x~00:4x）

- **为什么先做它**：§4.4 的 7 项协议测试只做了 5/6/7；而 `S1IdempotencyGate` 此前没有任何直接测试——F-052 的单测把门闩 mock 掉了，只验了切面调用顺序，可这条协议的全部难点都在数据库里（唯一键什么时候冲突、败者在 RR 下读不读得到冠军、锁等待是 1205 还是 1213、`FOR UPDATE` 是不是必需）。
- **交付**：`S1IdempotencyConcurrencyMySqlIT`（549 行 / 9 例），驱动真 MySQL，**未改任何生产代码**——这一片是取证，不是实现。
- **锁住的关键实现**：`SQL_SELECT_LATCH` 的 `FOR UPDATE` 不能删。REPEATABLE READ 下普通 SELECT 用事务开始时的快照，败者的第一次读早于冠军提交，快照里没有那行，于是「撞到唯一键却查不到记录」只能报 503 `RECORD_VANISHED`，把一次本该回放的调用打成失败。并发用例就是这条的回归网。
- **确认的两条语义**：锁等待超时确实是 1205 且映射成 409（不是 500），调用方据此知道可原键重试；`NOT_FOUND` 的物理来源就是「未提交事务的行对别的事务不可见」，因此它同时意味着「已回滚」和「仍在途」，唯一正确动作是原键退避重试。第 9 例连同「重试不产生第二次业务写」一起验了。
- **验证**：`Tests run: 9, Failures: 0, Errors: 0`（3.905 s），MySQL 8.0.20，临时 schema `s1_idem_conc_it`，结束 DROP 并断言 `zo_wms` 未被创建 `s1_idempotency_record`。`./init.sh --quick` **PASS**（Java files=1216, endpoints=363, newDeclared=14）。
- **未验证**：HTTP 层没跑（无容器）、Python 退避重试编排未实现、死锁 1213 与 `RECORD_VANISHED` 未构造、并发只 2 线程、大响应未测、网关与令牌未参与。
- **证据**：`harness/evidence/F-053.md`；`feature_list.json` 新增 **F-053 `passing`**（53 条 / 30165 字节）。
