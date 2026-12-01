# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-11-30
- 登记队列：**38 条全部 passing**，0 blocked / 0 in_progress；F-004 运行时基线已于 2026-11-30 闭环，F-036 渠道映射工程片、F-037 未映射占比观测、F-038 影子期每日观测取证已收口。
- 门禁基线：全绿 —— Java `./init.sh --java-test` 34 类 263 tests、Python 带真实 PG 940 passed / 12 skipped、harness 工具 30 passed、前端 106 passed / 10 failed（既有）、`./init.sh --quick` 53 PASS / 0 FAIL / 1 WARN、权限 baseline 349/349 + 2 端点；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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

## 本轮 F-037 渠道未映射占比观测（2026-11-30）

- 补上 F-036 的最后一项未覆盖（`unknownRatio` 未进每日聚合）：rollup 与 KPI 面板每行新增 `observations.channelMapping`。
- 落码：`metrics.py` 增 `OBSERVATION_KEYS` 与 `_channel_mapping()`（0 样本→INSUFFICIENT、缺留痕→UNMEASURED）；`repository.py` 在日计数里并入抽检样本的 `RULE`/`UNKNOWN_SOURCE`/高门槛/已复核统计；`router.py` 把观测提成一等字段并转 camelCase。
- 口径：观测放在 `metrics.observations` 命名空间，**不挤进 §4.3 的 12 项 KPI**（V018 的 `?&` 断言允许多键）；10% 目标只作提示不参与硬失败。
- 测试与门禁：新增 10 例（纯函数 7 + 真实 PG 3），既有 12 项断言改为「排除 observations 后仍是 12 项」；全量 **940 passed / 12 skipped**；`init.sh --quick` 53 PASS / 0 FAIL / 1 WARN。
- 真实 dev：2026-11-29 无批次 → `INSUFFICIENT`（不给 0）；2026-11-30 三个 dev 批次 18 样本 → `unknownRatio=0.333333`、`ruleEvaluated=6`、`configMapEvaluated=12`、`highGateSamples=6`、`reviewed=4`，并带「高于 10% 目标」原因。
- 未覆盖：前端展示、业务规则集、10% 目标确认、订单级 200 单数据源（TBD-3 仍 INSUFFICIENT）。

## 本轮 M2 跨栈写入点核查与评审输入（2026-11-30 21:1x~21:3x）

- **跨栈只读核查**（Java + C++ + DB 三层，未改任何业务代码）：证据 `harness/evidence/M2-write-point-check-2026-11-30.md` —— `wm_om_qm_i` 仓内 5 个写点 W1~W5、`wm_to_down_goods`/`wm_om_notice_h` 的 T1~T5、C++ 栈 0 命中、DB 侧 7 个存储过程 0 写入 / 0 触发器、`bin_sta` 与 `om_sta` 现状（`bin_sta` 语义已按本节下一小节**分表写死**）。
- **更正 D2 两处结论**：①「ALLOCATE 本仓无写入点」**错** → 仓内写点 W1 = `waveGen`（`POST /task-confirm/wave` → `update wm_om_qm_i set wave_id=?, bin_sta="N"`）可同事务埋点，仓外插入（无 `INSERT INTO wm_om_qm_i`）走**小时级对账**汇总；②「RELEASE/TRANSFER_REVERT 无埋点载体」**错** → 删除路径 3 条载体 W2/W3/W4（W2 只删 `bin_sta='I'`；W4 硬删不回填 `wm_to_up_goods`、缺撤销原因 → 载体在、语义未闭合）。另更正 `:503` 是事件构造行（真实 UPDATE 在 `:422`/`:439`）、`LoadCheckServiceImpl:132` 改判为 `DEDUCT` 路 A 锚点。
- **7 份 M2 材料 + 渠道承接文档已同步更正**（影响面清单 / 接口契约 / 状态机 / 测试计划 §7.1 / 附录 F §四 2.1 / 冻结清单 §2.1 §5.2 / 评审议程 §1 §2 §2.1 §3）；归档 `harness/progress-archive/2026-11-30.md` 与预审证据 `harness/evidence/M2-freeze-pre-review.md` §六 已加更正块；**Q2 白名单草案** `harness/plans/M2-om-sta-whitelist-draft.md`（默认拒绝 + 配置化 `md_om_sta_whitelist` + 白名单第 1 项 `复核完成` + 路 A 优先 / 路 B 补录）。
- **两份对外清单已产出**（可直接发业务/上游）：`harness/plans/M2-outbound-01-channel-mapping-rulesheet.md`（CSV 表头 + 4 项业务交付物 + 5 个口径问题 + 验收 §7.1 ≥95% / §7.2 ≥98%≥99%）、`harness/plans/M2-outbound-02-unit-cost-ref-backfill.md`（3 个先定口径问题 + 需主数据新增列 + A/B/C 分档时限 + 硬门禁 <5%）。实测底数：`md_goods` **无 `unit_cost_ref` 列**（54 列 / dev 3 行）→ 缺失率恒 100%，D6 硬门禁必然不过；**库内无商品单价事实源**；`wm_om_notice_h` **35 列无 `channel_code`** 且 0 行。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**（既有缺 cmake 提示）；`feature_list.json` 38 条全 passing、无 in_progress。
- 未覆盖：本轮**未写任何 M2 实施代码**，Q1~Q5 仍待终签，M3 live 仍禁止；dev `wm_om_qm_i` 仅 4 行、`wm_om_notice_h` 0 行 → 端到端无法验证；TBD-3 第 2 天影子样本待今晚 22:00 计划任务首次自动执行后累积。上两轮小节（D1~D6 裁定落地、影子取证只读化、8 份材料口径对齐）见 `harness/progress-archive/2026-11-30.md` 与 `harness/evidence/F-038.md`。

## 本轮 `bin_sta` 分表写死 + 渠道验收线分两档（2026-11-30 21:4x~21:5x）

- **`bin_sta` 枚举拆开写死**（评审指令：防 F-039 把出库 `I`/`N` 写反）。两表同名列、字母语义不同：
  - **出库 `wm_om_qm_i`**：`I`=**未分波次/待拣货初值**（上游 INSERT，本仓无写入点，全仓 `set bin_sta='I'` 0 命中）、`N`=**已分波次/待下架**（W1 `waveGen`，`WmOmQmIMapper.xml:7`）、`Y`=**已确认下架**（`TaskConfirmServiceImpl:61,134`；**不是「已上架」**）。
  - **入库 `wm_in_qm_i`**：`N`=**未上架/待上架**（`AcceptServiceImpl:91`、`ToShelvesServiceImpl:167`）、`I`=**上架中**（本仓无写入点，仅 `NoUpMapper.xml:64,78` 与前端三处展示口径）、`Y`=**已上架**（`ToShelvesServiceImpl:302`，与 PUTAWAY 同事务）。
  - 出库待下架区间 = `bin_sta IN ('N','I')`（`S1OpsQueryMapper:36,43`、`S1OpsSnapshotVO:43`、视图 `wv_today_stock_move`）→ 与账本 `allocated_outbound_qty` 同源；W2 只删 `'I'`，`'N'` 无取消入口。
- **落位 6 份材料**：`harness/evidence/M2-write-point-check-2026-11-30.md` §5（重写成分表写死 + 两表对照表）、`M2-five-path-impact-list.md` 新增 **§2.0**（改 §3 为 Q1~Q5）、`M2-appendix-F-revision-draft.md` 表 1 两行 + 新增 **§二.1**、`M2-interface-contract-draft.md` §2.2/§2.3 前置条件、`M2-test-plan-draft.md` §2 造数前置 + §7.1 Q5、`M2-state-machine-draft.md` §7、`M2-freeze-checklist.md` 新增 D2 附则行、`M2-freeze-review-agenda.md` §2/§2.1/§5。
- **渠道验收线分两档（Q5，评审会顺口定）**：**≥95% = 初版映射规则表准入线（进影子模式）**；**≥98%/≥99% = TBD-3 从影子切硬预留退出线**（v2.3-rc1 §4.2，200 单 + 连续 7 天影子）；「80 单高门槛 → 允许错判 0」两档**数学同源**，不打架。落位：`M2-outbound-01-channel-mapping-rulesheet.md` §7 拆成 **§7.1 初版导入门禁 / §7.2 TBD-3 切硬预留门禁**、`s1-channel-mapping-acceptance.md` 新增 **§5.0 两档验收线**、议程 §2.1 **Q5**。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**（唯一 WARN = 既有「缺少 cmake，C++ 只做静态检查，记 runtime_unverified」）。未覆盖：仍未写 M2 实施代码；Q1~Q5 待终签；M3 live 仍禁止。

## 本轮 M2 `file:line` 断言机器复核（2026-11-30 21:5x~22:2x）

- 新增 **断言表** `harness/evidence/M2-write-point-claims.tsv`（29 条：`id / file / line / window / expect / note`）+ **复核器** `harness/tools/verify_m2_claims.py`（三编码兜底读取、窗口匹配、FAIL 即 exit 1）。
- 复跑：`python harness/tools/verify_m2_claims.py` → **29 PASS / 0 FAIL**（exit 0）；`--verbose` 可打印命中行原文。
- **首轮 5 条 FAIL 全是材料侧口径问题（源码无误）**，已修正：① `:503` 原写成 `S1OpStateEvent.builder()`，实际 `builder()` 起于 `:500`、`:503` 是 `.action(S1EventType.Action.COMPLETED)`（6 处文档精确化）；② `:422`/`:439` 是两条 `update*` 的**执行行**（方法体在 `:416`/`:432`），断言改为匹配 `updateByGoodsAndOrder`/`updateBatchByGoodsAndOrder`；③ `ToShelvesServiceImpl:266` 是 `if ("Y".equals(item.getBinSta()))` 判定行、`continue` 在 `:267`；④ `LoadCheckServiceImpl` 的 `OM_STA_REVIEWED` 在 `:56`（断言行号写错，材料本身对）。
- 证据页 `M2-write-point-check-2026-11-30.md` 新增 **§8 机器复核**（工具/断言表/复跑命令/首轮 FAIL 明细 + 「只防行号字面量漂移、不替代语义判断」的边界声明）；议程材料索引新增第 14 项。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**（同前，缺 cmake）。未覆盖：复核器只校验断言存在，`om_sta` 终态语义、`RELEASE` 是否真业务释放仍待评审会/上游确认；M2 实施代码仍未写；M3 live 仍禁止。

## 本轮 M2 冻结会签（D1~D6 + Q1~Q5）与 F-039 开工（2026-11-30 22:44）

- **会签完成**：评审会主任在会话中直接授权（「可以，开始评审会签 D1~D6 + Q1~Q5。再开始 F-039。」），记录 `harness/evidence/M2-freeze-signoff-2026-11-30.md`。
- **结论**：D1~D6 **全部通过**；Q1/Q3/Q4/Q5 **通过**；**Q2 带条件通过**（默认拒绝 + `md_om_sta_whitelist` 配置化，`复核完成` 为白名单首项，条件 = 上游出具 `om_sta` 完整枚举）。
- **二段结论**：**架构可冻结 = 是；运行态可放行 = 否**（TBD-1 NO-GO / TBD-3 1/7 天 / TBD-4 未开始 / `channel_code` 列不存在）。
- **整改项 R1~R6**：R1 `om_sta` 枚举（Q2 条件）、R2 渠道映射规则集（≥95% 准入线）、R3 `md_goods.unit_cost_ref`（`cost_missing_ratio < 5%`）、R4 `wm_om_notice_h.channel_code` 列、R5 TBD-1 生产 14 天窗口、R6 TBD-3 连续 7 天影子——验收口径见 signoff §4，**未满足的项一律不让运行态"变绿"**。
- **放行边界**：仅放开「按附录 F 拆片实施代码」（账本 DDL → 7 类操作服务 → 冲销与对账 → PolicyProvider 接入 → 影子回归）；**默认开关 `s1.ledger.enabled=false`**；`md_goods` 不 ALTER；对账 0 容忍不得自动抹平；M3 live 继续禁止。
- **登记 F-039**（`feature_list.json`，`in_progress`）：M2 第一片 = 三份可执行 MySQL 迁移（`s1_stock_lot_balance` / `s1_stock_reservation_ledger` / `s1_channel_mapping`）+ 独立 schema 建表冒烟（断言主键列序、唯一键、字段类型，跑完销毁临时 schema，不触碰 `zo_wms`）。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；断言复核 `verify_m2_claims.py` **29 PASS / 0 FAIL**。未覆盖：DDL 尚未在 dev `zo_wms` 落库（本期只做独立 schema 冒烟）；F-039 之后各片未开工；M3 live 仍禁止。

## 本轮 F-039 交付（M2 切片 1：三份 MySQL 迁移 + 独立 schema 冒烟）（2026-11-30 23:0x~23:1x）

- **三份迁移落地**（`documents/02、项目需求/数据库/`，与既有 `migrate_s1_*.sql` 同风格：`USE zo_wms;` + `CREATE TABLE IF NOT EXISTS` + 尾部注释式回滚）：
  - `migrate_s1_stock_lot_balance.sql`：8 列组合主键（D1，无 `um_id`/`balance_id` 代理键）+ `version` 乐观锁 + `storage_bucket`(ON_HAND/IN_TRANSIT) + 五个 `DECIMAL(14,3)` 数量列 + `chk_lot_qty_non_neg` / `chk_lot_qty_conserve` 两条 CHECK。
  - `migrate_s1_stock_reservation_ledger.sql`：只追加流水，`uk_ledger_biz_idem(biz_idem_key)` 幂等键 + `op_type` 13 类 + 带符号 `delta_qty`；**不建 `reconcile_run` 表**（对账结论写回余额表 `reconcile_status`，明细以 `RECONCILE_FIX` 追加）。
  - `migrate_s1_channel_mapping.sql`：D5 双轨的业务轨，`uk_channel_mapping(priority, warehouse_code, match_key)` + `is_high_gate`；P1（`wm_om_notice_h.channel_code`）仍缺列，属整改项 R4。
- **冒烟器** `harness/tools/smoke_m2_ddl.py`：把迁移里的 `USE zo_wms;` 改写成一次性 schema 后执行（仓库文件保持"原样可上线"），断言 **主键列序 / 唯一键列序 / 类型（`DECIMAL(14,3)`、`DATETIME(3)` 走 `DATETIME_PRECISION` 列）/ CHECK 存在且真的生效（违规插入必须报 3819）/ 幂等键重复报 1062**，收尾 DROP 并复核 `zo_wms` 的 `s1_stock*` 表前后一致。
- **实测**：MySQL 8.0.20（`sql_mode=STRICT_TRANS_TABLES,...`），**34 PASS / 0 FAIL / exit 0**；临时 schema `s1_m2_ddl_smoke_<stamp>` 已销毁，`zo_wms` 未被触碰。
- **证据**：`harness/evidence/F-039.md`（含完整 PASS 列表、与草案的三处收敛差异、未验证边界）；`feature_list.json` 中 **F-039 置 `passing`**（39/39 passing，`in_progress` 为空）。
- **明确未做**：未对 `zo_wms` 执行 DDL；Java 侧无 Mapper/Service 接线，`s1.ledger.enabled=false`；落位方式（Flyway / 手工 SQL / 启动 DDL）仍待评审，`wms-j6-stockln` 无迁移目录这一事实未改；期初回填未做。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**（缺 cmake，既有）；`smoke_m2_ddl.py` **34 PASS**；`verify_m2_claims.py` **29 PASS**。下一步：M2 切片 2（7 类操作服务 + 同事务记账），仍受"默认开关关闭 + 逐片证据"约束。

## 本轮 M2 切片 2：账本记账核心（2026-12-01 09:2x~09:5x）

- **新增包** `wms-java/wms-j6-stockln/src/main/java/com/zeroone/star/stockln/s1/ledger/`（13 个类、约 1.4k 行）：`S1LedgerProperties`（`s1.ledger.enabled` **默认 false**）、`S1LotKey`（8 列主键）、`S1LotBalanceRow`、`S1LedgerCounter`、`S1LedgerOp`（15 值，含 `isOnHandOnly`/`isInTransitOnly`/`requiresChannel`）、`S1LedgerCommand`、`S1LedgerPosting`（纯函数）、`S1LedgerMapper`（`FOR UPDATE` + version CAS + 幂等查询 + 流水只追加）、`S1LedgerService`（事务编排）、`S1LedgerRecord`、`S1LedgerResult`、两个异常。
- **口径落地**：数量 3 位小数（多一位拒绝、不四舍五入）、单位必须与行一致、在途桶只记物理量且 `TRANSFER_IN/TRANSFER_REVERT/DEDUCT` 只许记在在途桶、高门槛预留禁 `UNKNOWN`（I-5）、五项计数非负、占用合计 ≤ 实物量（D3 0 容忍）；`biz_idem_key` 命中即重放、不二次记账；建行遇主键冲突重试、流水唯一键冲突**整体回滚**并抛违规异常。
- **验证**：`mvn -o -pl wms-j6-stockln -am test '-DskipTests=false'` → 本模块 **35 passed / 0 failed**（新增 18 + 7，既有 10），`wms-common` 回归 **53 passed**；`test-compile` BUILD SUCCESS。父 pom 默认 `skipTests=true`，复跑必须显式 `-DskipTests=false`，单模块必须带 `-am`（否则 `${revision}` 解析不到）。
- **证据**：`harness/evidence/F-040.md`（含口径→用例对照表与 6 条未验证边界）；`feature_list.json` **F-040 置 `passing`**（40/40，`in_progress` 为空）。
- **明确未做**：未连真实 MySQL（`FOR UPDATE`/`DECIMAL` 未实测）、未起 Spring 容器（`@ConfigurationProperties`/`@Mapper` 扫描/事务代理未验）、未做并发压测、**业务钩子未接**（上架、分波次、出库确认都还没调用 `S1LedgerService.post`）、首次建账/对账与 `om_sta` 白名单/渠道规则装载未做——因此**开关不得打开**。
- 门禁：`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**（缺 cmake，既有）。下一步：把三条主路径钩子接到记账服务（各自单独切片 + 独立证据），再谈开关与实测。
## 本轮补：M2 切片 2 的真实 MySQL 集成验证（2026-12-01 10:1x~10:3x）

- **为什么补**：上一轮 F-040 的证据等级只有 `unit_pass`，`FOR UPDATE`、`DECIMAL` 精度、事务回滚都没在库上验过；评审会的放行条件要求"证据来自真实执行"。
- **怎么跑**：新增 `wms-java/wms-j6-stockln/src/test/java/com/zeroone/star/stockln/s1/ledger/S1LedgerMySqlIT.java`（540 行、7 用例）。类名以 `IT` 结尾，surefire 默认不选它 → 离线 `mvn test` 不受影响；连不上库时 `assumeTrue` 整类跳过。命令：`mvn -o -pl wms-j6-stockln -am test '-DskipTests=false' '-Dtest=S1LedgerMySqlIT' '-Dsurefire.failIfNoSpecifiedTests=false'`。
- **安全边界**：只在临时 schema `s1_ledger_it` 建表（DDL 直接读仓库两份迁移脚本，只换 `USE` 目标），跑完 DROP；`zo_wms` 中 `s1_stock*` 表**前后都是 0 张**，`@AfterAll` 用 `assertEquals` 断言。
- **真库暴露 3 个单测抓不到的缺陷**（全部已修，证据 `harness/evidence/F-040.md` §7.2）：
  1. `lot_trust_level` 被显式传 null → `Column 'lot_trust_level' cannot be null`；修法：`zeroOf` 显式填 `LEGACY`/`OK`/`version=1` 并提成常量，mapper 建行改插 `#{r.version}`。
  2. `updateByVersion` 复用查询用的 `LOT_WHERE`（绑 `#{k.*}`）→ `Parameter 'k' not found`，即**任何"给已有余额行记账"的操作都会炸**；修法：新增 `LOT_WHERE_ROW`（绑 `#{r.*}`）。
  3. 迁移脚本写的是 `USE ` + 反引号包裹的 `zo_wms`，第一版替换正则没匹配 → 两张表建进了 `zo_wms`（当场 DROP，0 行数据，并复核归零）；修法：正则兼容反引号 + 替换后仍含 `zo_wms` 即拒绝执行 + 建表前后快照比对。
- **验证**：真库 7 passed / 0 failed（MySQL 8.0.20）；新增 `S1LedgerMapperSqlTest` 4 条 SQL 静态守卫（占位符↔`@Param` 对齐、`FOR UPDATE`/`version` 条件不可省、不跨 schema、流水只追加）→ 本片单测 **29 passed**，本模块全量 **39 passed**，`wms-common` **53 passed**。
- **保留取样**：`-Ds1.it.keepSchema=true` 跑完手查，落库为 `physical_qty=0.001`、`lot_trust_level=LEGACY`、`version=1`、流水 `PUTAWAY 0.001 it-runner`，`DATETIME(3)` 毫秒齐；随后 DROP。
- **仍未验证**：完整 Spring Boot 服务（Nacos/profile）、死锁与 LockWaitTimeout、业务钩子接入、首次建账/对账、`om_sta` 白名单与渠道规则装载——**开关继续保持 false**。
- 门禁：`./init.sh --quick` 53 PASS / 0 FAIL / 1 WARN（缺 cmake，既有）。下一步：接第一条业务钩子（`ToShelvesServiceImpl.batchShelf` 的 PUTAWAY），在真库上跑通一次"真实单据 → 账本"。
