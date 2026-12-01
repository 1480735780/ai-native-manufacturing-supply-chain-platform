# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-12-01
- 登记队列：**46 条全部 passing**，0 blocked / 0 in_progress；M2 已落 F-039（账本 DDL）、F-040（记账核心）、F-041（PUTAWAY 钩子）、F-042（ALLOCATE 钩子）、F-043（TRANSFER_OUT/IN 钩子）、F-044（DEDUCT 钩子）、F-045（期初回填停窗作业）、F-046（小时级三方对账与冻结熔断）。
- 门禁基线：全绿 —— Java `./init.sh --java-test` **45 类 403 tests**、Python 带真实 PG 940 passed / 12 skipped、harness 工具 30 passed、前端 106 passed / 10 failed（既有）、`./init.sh --quick` PASS（Java files=1170, endpoints=356, baseline=349, newDeclared=7, newUndeclared=0）、权限 baseline 349/349；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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
## 本轮 M2 切片 4：分波次（ALLOCATE）钩子接入 + 账本上移 wms-common（2026-12-01 12:0x~13:0x）

- **前置架构调整（本片的核心）**：账本 13 类原在 `wms-j6-stockln` 的 `com.zeroone.star.stockln.s1.ledger`，但本仓依赖图是 `wms-common ← wms-apis ← j1..j8`（**业务模块之间零依赖**）。`wms-j7-outgoodsmanage/pom.xml` 不依赖 `wms-j6-stockln`，而六类钩子里有五类的落点在 j7/j8（ALLOCATE 在 j7 `genWave`、RELEASE 载体在 j7、TRANSFER_OUT/IN 在 j7、DEDUCT 在 j8-exportmana）——**账本必须上移到 `wms-common`（`com.zeroone.star.project.s1.ledger`）才能让它们与业务同事务记账**。`S1PutawayLedgerHook` 因绑定 `WmToUpGoods` 留在 j6。
- **上移带出的两个配置问题（都已处理）**：① wms-common 无启动类、无 `@MapperScan`，`@Mapper` 不被扫 → j6/j7 启动类加 `@MapperScan` 并**把原包一并列出**（一旦存在 `MapperScannerConfigurer`，mybatis-plus 的自动扫描会整体失效，漏列会丢掉该模块全部既有 Mapper）；② wms-common 无 `META-INF/spring.factories`，`@Component` 不自动注册 → j6 `config/ComponentInit.java` 补扫 `com.zeroone.star.project.s1`（j7 与 j8-exportmana 本已扫）。
- **落点**：`WmOmQmIServiceImpl.genWave`（原**没有** `@Transactional`，本片加上 `rollbackFor = Exception.class`）；`waveGen`（`:101`）之后 `allocateForLedger`（`:102`，定义 `:120-138`）用 `selectBatchIds` 回查**占用生效后的行**再逐行记账。顺序不能反：先记账再 UPDATE，一旦 UPDATE 影响 0 行就多记一笔占用。
- **四条契约**（都配了用例）：开关关闭静默跳过；口径违规**上抛**让分波次整体回滚；幂等键 `ALLOCATE:wm_om_qm_i:<id>` 重放不二次加量；`bin_sta='Y'`（已确认下架）的行**不产生占用**。
- **数量只认 `base_goodscount`，绝不回退 `om_quat`**：出库侧 `om_quat` 是出货数量、可能按 `goods_unit`（箱）计，直接记到 `base_unit` 的账上会搅混单位口径（PUTAWAY 回退 `goods_qua` 是入库侧的另一种语义）。缺失即拒绝。
- **验证**：`S1AllocateLedgerHookTest` **11 passed**；上移后账本单测（wms-common）**29 passed**；`S1PutawayLedgerHookTest` 回归 **5 passed**；真库 `S1LedgerMySqlIT` **9 passed**、`S1AllocateLedgerMySqlIT`（临时 schema `s1_alloc_it`）**5 passed**（MySQL 8.0.20）；`./init.sh --java-test` **39 类 76 tests 全绿**（门禁新增 5 类并登记 surefire 报告存在性校验）；`./init.sh --quick` **PASS**。
- **真库取样**（随后 DROP）：`physical=20.000` 不动、`allocated=12.000`，流水 `ALLOCATE 12.000 KG`；同 id 换新 `wave_id` 再跑仍 12.000 / 1 条流水。**分波次是占用不是出库**，这是账本口径的关键区分。
- **证据**：`harness/evidence/F-042.md`（含「与冻结文档『账本归属 wms-j6』的显式偏离」说明）；`feature_list.json` 新增 **F-042 `passing`**（42 条）。
- **仍未验证**：未走 `POST /task-confirm/wave` 真实 HTTP 链路（只构造 `WmOmQmI` 喂钩子）；**未起完整 Spring Boot 服务**——`@MapperScan` 漏列会导致 j7 启动即失败，这是本片最大未验证点；并发分波次未压测；`waveGen` 的既有缺陷（UPDATE 无 `bin_sta` 过滤，会把 `Y` 改回 `N`）未修，只由账本侧守住；多仓未支持；其余五条路径仍未接——**开关继续 false**。
- 下一步：接 RELEASE（W2/W3/W4 载体）与 TRANSFER_OUT/IN（`WmToDownGoodsServiceImpl:422/439`），同一套模板；随后是期初回填 + 小时级三方对账。

## 本轮 M2 切片 5：下架（TRANSFER_OUT + TRANSFER_IN）钩子接入（2026-12-01 13:0x~13:2x）

- **落点**：`WmToDownGoodsServiceImpl.appendDownPickEvents`（`modifyAdPick:422` 与 `modifyAdPickList:439` 共用的跃迁钩子），两条入口都已有 `@Transactional(rollbackFor = Exception.class)`，账本以 `REQUIRED` 加入同一事务。事件埋点与账本搬运共用同一处「真实跃迁」判定，避免「事件说跃迁了、账本没动」。
- **本片发现并修掉一个真实缺陷**：首版把钩子无条件挂在「真实跃迁」之后，而该判定是「三字段任一变了」——**只改 `down_sta` 时 `afterBaseGoodscount` 沿用 before 值（非空），钩子看到正数就把整批货搬进在途桶**。既有 `WmToDownGoodsServiceImplDownPickTest` 一接线就 NPE 暴露出来。修法：账本触发条件收窄为 `!StrUtil.equals(afterBaseGoodscount, row.getBaseGoodscount())`，事件层语义不变。新增 4 条用例锁死分叉（数量变→搬、只改状态→不搬、同值→不搬、异常→穿透）。
- **四条契约**：开关关闭静默跳过；口径违规**上抛**让下架整体回滚；幂等键 `TRANSFER_OUT/IN:wm_to_down_goods:<id>` 各自命中即重放；只改状态不搬货。
- **映射口径**：`location_code<-ku_wei_bian_ma`、`pallet_id<-bin_id_from`（**源托盘码，不是 `bin_id_to`**）、`order_id<-order_id`；**加锁顺序固定 `ON_HAND` → `IN_TRANSIT`**（先 OUT 后 IN），后续 TRANSFER_REVERT/DEDUCT 必须沿用，否则与并发下架构成锁序反转。数量只认 `base_goodscount`，绝不拿 `goods_quaok`（那是 `goods_unit` 口径）。
- **验证**：`S1TransferLedgerHookTest` **17 passed**；`WmToDownGoodsServiceImplDownPickTest` **13 passed**（含新增 4 条）；真库 `S1TransferLedgerMySqlIT`（临时 schema `s1_transfer_it`）**6 passed**（MySQL 8.0.20，含双边原子性回滚用例）；`./init.sh --java-test` **40 类 97 tests 全绿**；`./init.sh --quick` **PASS**（Java files=1151）。
- **真库取样**（随后 DROP）：在库 `physical=0.000`、在途 `physical=20.000`，两条流水 `TRANSFER_OUT 20.000 ON_HAND` / `TRANSFER_IN 20.000 IN_TRANSIT`；**在库 + 在途 = 搬前在库，总量守恒（I-2）**；`allocated` 随 OUT 一并归零。
- **证据**：`harness/evidence/F-043.md`（含「与冻结清单 1.2 的偏离」——`IN_TRANSIT` 的 `location_code`/`pallet_id` 沿用 j6 既有实现而非按字面分叉，**需会签裁定**）；`feature_list.json` 新增 **F-043 `passing`**（43 条）。
- **仍未验证**：未走真实 HTTP 链路（只构造 `WmToDownGoods` 喂钩子）；未起完整服务；并发下架未压测（P-4 零死锁未采集）；`down_sta` 完成态无定义，与既有事件口径一致「只认跃迁不认完成」，Q2 白名单落地后需补「非完成态不搬运」用例；**dev 库无可用真实单据**（`wm_to_down_goods` 46 行 `base_goodscount` 全空、`down_sta` 全 null、42 行缺关键列）——这正是 m00001 所列「数据源缺列/缺量」的直接体现。
- 下一步：接 RELEASE（W2/W3/W4 载体，语义未闭合需先定 Q3）或 DEDUCT（`LoadCheckMapper.xml:5-16` 一键复核 + j8 回单白名单）；随后是期初回填 + 小时级三方对账。

## 本轮 M2 切片 6：复核扣减（DEDUCT）钩子接入（2026-12-01 14:0x~14:3x）

- **落点**：契约 §2.6 **路 A** —— `LoadCheckServiceImpl.updateBatchCheck`（装车复核批量），与 `LoadCheckMapper.xml:5-16` 的 JOIN UPDATE 同一事务；`oneClickReview` 只改状态不写数量 → **不记账**。
- **本片发现并修掉两个真实缺陷**：① 空入参会拼出 `WHERE a.id = ` 的必然失败 SQL → 开头早退；② 既有 `updateBatchCheck` **没有事务**（foreach 多语句逐条自动提交）→ 本片加 `@Transactional(rollbackFor = Exception.class)`。
- **顺序固定**：「加锁读 before → UPDATE → 确认影响行 > 0 → 逐行记账」；先记账后 UPDATE 会在 UPDATE 影响 0 行时凭空扣库存。
- **四条契约**：开关关闭静默跳过；口径违规**上抛**让复核整体回滚；幂等键 `DEDUCT:wm_to_down_goods:<id>` 命中即重放；终态不在白名单 / 缺数量或单位一律不扣，**作废类终态禁止先扣后冲正**。
- **映射口径**：扣的是 **`IN_TRANSIT` 桶 `physical_qty`**（DEDUCT 是在途专属操作）；数量只认 `base_goodscount`，绝不拿 `goods_quaok`（那是 `goods_unit` 口径）；`location_code<-ku_wei_bian_ma`、`pallet_id<-bin_id_from`，与切片 5 的 TRANSFER_IN 保持同一批次键。
- **白名单**：`md_om_sta_whitelist` 表尚未建（整改项 R6）→ 常量兜底：允许 `{复核完成}`，拒绝 `{已删除,作废,已作废,取消,已取消,已驳回}`，**拒绝优先**。
- **验证**：`S1DeductLedgerHookTest` **21 passed**、`LoadCheckServiceImplDeductTest` **9 passed**、真库 `S1DeductLedgerMySqlIT`（临时 schema `s1_deduct_it`）**10 passed**（MySQL 8.0.20）；`./init.sh --java-test` **42 类 127 tests 全绿**；`./init.sh --quick` **PASS**。
- **真库取样**（随后 DROP）：在途 `physical 20.000→0.000`、流水 `DEDUCT 20.000 IN_TRANSIT`；重放同幂等键不再扣、超扣被拒且余额不动、占用四列保持 0。
- **证据**：`harness/evidence/F-044.md`（含「与冻结契约的两处偏离」——幂等键改用 `DEDUCT:wm_to_down_goods:<id>`（该表无 `om_notice_item`/`om_notice_id` 列）、**路 B（j8 回单 `wm_notice_conf`）判为不可行**（13 列无任何数量列且 0 行），**均需会签裁定**）；`feature_list.json` 新增 **F-044 `passing`**（44 条）。
- **仍未验证**：未走真实 HTTP 链路（只构造 `WmToDownGoods` 喂钩子）；未起完整服务；`wm_to_down_goods` 46 行 `base_goodscount` 全空 → 真库无真实单据；并发复核未压测；既有 `selectByIdForUpdate` 仍未 select `goods_batch`（本片新增的批量 select 已补上，既有未回头改）——**开关继续 false**。
- 下一步：RELEASE 与 TRANSFER_REVERT 语义未闭合（需会签 Q3），先做期初回填 + 小时级三方对账；随后数据源整改（R4 `channel_code`、R6 白名单表、`unit_cost_ref`）；最后 M3 前置三件套。

## 本轮 M2 切片 7：期初回填（停窗作业）（2026-12-01 15:0x~15:5x）

- **落点**：j6-stockln 新包 `com.zeroone.star.stockln.s1.backfill`；两个运维端点 `POST /stock/s1/backfill/plan`（只算）与 `POST /stock/s1/backfill/apply`（必须显式 `confirm=true`）；`@ResourcePermission(roles={"s1_sup"})` + `@S1HardAuthorize(roles={"s1_sup"})`（冻结清单 9.1：只有 s1_sup / 服务令牌可写账本）。
- **三段回填**（算子/桶/幂等键段名）：实物量 → `PUTAWAY`/`ON_HAND`/`ON_HAND`；已分配占用 `wm_om_qm_i(bin_sta IN ('N','I'))` → `ALLOCATE`/`ON_HAND`/`ALLOCATED`；在途 `wm_to_down_goods WHERE order_id NOT IN (wm_notice_conf)` → `TRANSFER_IN`/`IN_TRANSIT`/`IN_TRANSIT`。幂等键 `BACKFILL:<段>:<储位|托盘|客户|商品|批次|生产日期>`，超 128 列长改 SHA-256 摘要。
- **回填走 `S1LedgerService.post` 不裸写 SQL**（借行锁、乐观锁、幂等、流水留痕与守恒校验）；数量只认 `base_goodscount`，绝不拿 `goods_qua`。
- **本片发现并修掉四个真实缺陷**：① `wv_stock.kuctype` 是**双重编码的乱码字节**（HEX=`C3A5C2BAE2809CC3A5C2ADCB9C`），按中文等值过滤恒 0 行 → 改为自建五路 UNION ALL 用 `srcClass` 区分，不复用 `kuctype` 维度；② 占用量被合并成 0（视图口径取负 + `merge` 又加带符号值）→ 占用行改传绝对值；③ 冻结守卫排在计数之后导致报告自相矛盾（planned=1 但 posted=0）→ 计数移到冻结守卫之后；④ IT 三个装配坑（`SqlSessionFactoryBean` 包名是 `org.mybatis.spring`、Mockito mock 注册成 Bean 会去填 `userHolder`、`ReflectionTestUtils.setField` 对 CGLIB 代理调 `toString()` 触发 cglib FastClass）→ 改纯反射注入。
- **取数 SQL 逐字对齐 `wv_stock` 定义链**，唯一故意的差别：`md_bin` 用 `SELECT DISTINCT ku_wei_bian_ma` 去重后关联（视图直接 join 遇重复储位会放大数量，回填不能放大，且放大必须进差异清单）。
- **五条守门**（都配了用例）：账本未开启整段阻断（连源表都不读）；`apply` 未带 `confirm` 拒绝执行；缺 `location_code`/`cus_code`/`goods_id`/`base_unit` 跳过并写明缺哪个字段；实物净额 ≤0 或占用量 ≤0 跳过；同储位两个计量单位跳过不折算；已冻结（`DRIFT_FROZEN`）行不写。
- **差异清单**：与业务视图 `wv_stock` 逐行比对（`VIEW_MISMATCH`/`VIEW_ONLY`/`BACKFILL_ONLY`）、无批次归属（`NO_BATCH`）、待上架未上架（`PENDING_NOT_SHELVED`）、占用无实物（`ALLOCATED_WITHOUT_PHYSICAL`）、读不到冻结状态（`FROZEN_CHECK_UNAVAILABLE`）。
- **验证**：`S1BackfillServiceTest` **19 passed**；真库 `S1BackfillMySqlIT`（临时 schema `s1_backfill_it`）**11 passed**（MySQL 8.0.20）；`./init.sh --java-test` **43 类 378 tests 全绿**；`./init.sh --quick` **PASS**。
- **真库取样**：IT 临时 schema 余额 `physical=120.000`、流水 `BACKFILL:ON_HAND:...` / `PUTAWAY 120.000 ON_HAND`，取样后已 DROP；**真实开发库 `zo_wms` 上跑同一套取数 SQL：SOURCE_ROWS 6 行全部 PHYSICAL、IN_TRANSIT 0 行、`wv_stock` 6 行合计 540 —— 回填口径与业务视图逐行逐量相等（6/6 MATCH）**。
- **证据**：`harness/evidence/F-045.md`（含两处会签偏离：**回填 `pallet_id` 与四个钩子不同源**（回填取 `wv_stock.bin_id`，钩子取 `wm_to_up_goods.bin_id`/`wm_om_qm_i.tin_id`/`wm_to_down_goods.bin_id_from`）→ lot 级对账暂不可行、只能按 `(cus_code, location_code)` 聚合对账；**`IN_TRANSIT` 桶键口径与冻结清单 1.2 不一致**（清单要求 `location_code='IN_TRANSIT'`+`pallet_id` 取 `bin_id_to`/`order_id`，已落地 F-043 与本片沿用 `ku_wei_bian_ma`+`bin_id_from`）→ 提请裁定）；`feature_list.json` 新增 **F-045 `passing`**（45 条）。
- **仍未验证**：未在 `zo_wms` 真实数据上跑 apply；**账本两张表在 `zo_wms` 尚未建**（`SHOW TABLES LIKE 's1%'` 只有 `s1_exec_grant_used`）；未起完整 Spring Boot 服务；dev 三段数据现实（`wm_om_qm_i` 4 行 TEST 关键列全 NULL、`wm_in_qm_i` bin_sta 全 'Y'、`wm_to_down_goods` 46 行 `base_goodscount` 全空、`wm_notice_conf` 0 行、`wm_his_stock_data` 无批次列）→ 只有历史存量 6 行可验；**停窗编排与回滚脚本未写**（冻结清单 5.4 未闭合）；`RECONCILE_FIX` 只能落 `ON_HAND` 桶 → 在途桶漂移修正无算子（F-046 前置缺口）；账本物理量（毛）vs 视图可用量（净）语义差 = `allocated_outbound_qty` → F-046 的 RECON_1 主判定须按净额比对（会签项 Q5）——**开关继续 false**。
- 下一步：F-046 小时级三方对账（RECON_1/2/3 + 守恒自检 + DRIFT_FROZEN 熔断与滞回解冻）；随后 RELEASE/TRANSFER_REVERT 会签 Q3、数据源整改（R4 `channel_code`、R6 白名单表、`unit_cost_ref`、库存↔批次关联）、M3 前置三件套（幂等端点 → Outbox → 补偿对账器）。

## 本轮 M2 切片 7：小时级三方对账与冻结熔断（2026-12-01 16:0x~16:3x）

- **落点**：j6-stockln 新包 `com.zeroone.star.stockln.s1.reconcile`（14 个类）+ 端点 `POST /stock/s1/reconcile/run`（`@ResourcePermission(roles={"s1_sup"})` + `@S1HardAuthorize(roles={"s1_sup"})`）+ 小时级定时任务（cron `s1.reconcile.cron`，默认 `0 5 * * * ?`，`s1.reconcile.enabled` 默认 **false**）；**账本内核加冻结守卫**：`wms-common` 新增 `S1ReconcileStatus`（四态常量），`S1LedgerService.post` 在取到余额行后调 `assertNotFrozen` → 冻结行上的写入一律抛 `S1LedgerViolationException`（唯一例外 `RECONCILE_FIX`）。
- **三方**：账本 `s1_stock_lot_balance` ↔ 业务真账视图 `wv_stock` ↔ 在途台账 `wm_to_down_goods` 未回单行。
- **四项判定**：RECON_1 在库实物、RECON_2 单位换算旁路（只出人工修复单）、RECON_3 在途、RECON_4 改为**守恒自检**（占用 > 实物，或 IN_TRANSIT 桶出现占用）。
- **RECON_1 主判定是「净可用量 vs 净量」**：账本侧 `SUM(physical_qty) − SUM(allocated_outbound_qty)`，业务侧 `SUM(wv_stock.base_goodscount) − SUM(待上架 wm_in_qm_i)`，按 (客户, 储位) 比。**这是会签项 Q5**（冻结清单写的是裸 `physical_qty`）—— 账本是毛量模型、视图是净量模型，直接比会系统性误判并把整仓冻死。比较粒度是 (客户, 储位)：托盘维度两侧都不唯一，lot 级对账不可行（F-045 已登记）。
- **冻结与解冻**：任一漂移/在途漂移/守恒违规/单位换算不一致 → 该仓 `reconcile_status='DRIFT_FROZEN'` 且账本停写，**禁止自动抹平**（只改状态、不改数量、不写流水）；解冻须人工 `confirm=true` → `UNFREEZE_PENDING` → 再连续两次对账正常 → `OK`（滞回），解冻复核期间又漂移则打回冻结。**对账跑不起来时状态置 `FAILED`，不谎报「一致」、不冻结**（fail-closed）。
- **本片发现并修掉一个真实缺陷**：`reconcile_status VARCHAR(16)` **装不下 `UNFREEZE_VERIFYING`（17 字符）** —— 真库 IT 第一次跑就报 `Data too long for column 'reconcile_status'`，单测 mock 掉 mapper 永远碰不到列宽；修法：迁移脚本 `migrate_s1_stock_lot_balance.sql` 改 `VARCHAR(24)` 并写明四态取值（账本表在任何环境都还没落库，改迁移脚本即可，不需要 ALTER）。
- **验证**：`S1LedgerFrozenGuardTest` **6 passed**；`S1ReconcileServiceTest` **19 passed**；真库 `S1ReconcileMySqlIT`（临时 schema `s1_reconcile_it`）**12 passed**（MySQL 8.0.20）；`./init.sh --java-test` **45 类 403 tests 全绿**；`./init.sh --quick` **PASS**（Java files=1170, endpoints=356, newDeclared=7, newUndeclared=0, stale=0；权限自检 14/14）。
- **真库取样**（随后 DROP）：账本 120（实物毛量）vs 业务真账 100 → 漂移 20 → 该仓余额行 `reconcile_status='DRIFT_FROZEN'`、`version` 1→2，**流水表 0 行**（对账绝不写流水、绝不改数量）。
- **证据**：`harness/evidence/F-046.md`（含会签偏离 Q5 与「RECON_2 命中即冻结 vs D4『只记不熔断』」的提请裁定）；`feature_list.json` 新增 **F-046 `passing`**（46 条，JSON 30437 字节，逼近 30720 上限，下一片需再外置）。
- **仍未验证**：未在 `zo_wms` 真实数据上跑过小时级作业；**账本两张表在 `zo_wms` 尚未建**（迁移脚本含本次列宽变更）；未起完整 Spring Boot 服务 → **定时任务实际触发未观测**；dev 的 `wm_in_qm_i.bin_id`/`base_goodscount` 全 NULL → **待上架扣减路径未在真实数据上验证**；冻结粒度是仓级不是行级；`RECONCILE_FIX` 只能落 `ON_HAND` 桶 → 在途桶漂移修正无算子；`chl_shl` 语义存疑 → RECON_2 误报率未知；RELEASE/TRANSFER_REVERT 待会签 Q3——**账本总开关继续 false**。
- 下一步：RELEASE 与 TRANSFER_REVERT 语义裁定（Q3）→ 数据源整改（R4 `wm_om_notice_h.channel_code`、R6 `md_om_sta_whitelist` 建表、`md_goods.unit_cost_ref`、库存↔批次关联、`s1_channel_mapping` 装载）→ M3 前置三件套（幂等端点 → Outbox → 补偿对账器）。
