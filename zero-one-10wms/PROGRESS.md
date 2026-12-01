# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-12-01
- 登记队列：**50 条全部 passing**，0 blocked / 0 in_progress；M2 已落 F-039（账本 DDL）、F-040（记账核心）、F-041（PUTAWAY 钩子）、F-042（ALLOCATE 钩子）、F-043（TRANSFER_OUT/IN 钩子）、F-044（DEDUCT 钩子）、F-045（期初回填停窗作业）、F-046（小时级三方对账与冻结熔断）、F-047（出库终态白名单落表）；另 F-048（渠道映射初版导入门禁，只读工具）、F-049（M3 前置 1：统一幂等查询端点，只读对账）、F-050（M3 前置 2：通知 Outbox 状态机）。
- 门禁基线：全绿 —— Java `./init.sh --java-test` **50 类 481 tests**、Python 带真实 PG 940 passed / 12 skipped、harness 工具 **51 passed**、前端 106 passed / 10 failed（既有）、`./init.sh --quick` PASS（Java files=1198, endpoints=361, baseline=349, newDeclared=12, newUndeclared=0）、权限 baseline 349/349；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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

## 本轮 M2 切片 8：出库终态白名单落表（2026-12-01 16:4x~17:1x）

- **先做 R6 而不是 R4 的理由**：M2 六类钩子里只有 DEDUCT 拿「单据终态字符串」当闸门，`S1DeductLedgerHook` 的两个静态 Set 是全仓唯一「规则硬编码在 Java 里」的冻结决策点；R4 的落点是共享表 `wm_om_notice_h`，改动会外溢 C++ 与上游导入，本仓无权 ALTER。
- **落点**：`documents/02、项目需求/数据库/migrate_s1_md_om_sta_whitelist.sql`（建表 + 7 行种子 + 幂等）+ j7 新包 `s1/whitelist`（`S1OmStaWhitelistRow` / `S1OmStaWhitelistResolver`）+ `s1/mapper/S1OmStaWhitelistMapper`（单方法 `selectEffective`，可作 lambda 脱库单测）+ `S1DeductLedgerHook` 改注入 resolver。j7 的 `s1.mapper` 包已在 `@MapperScan` 里，Mapper 放进去即注册。
- **表** `md_om_sta_whitelist`：`PRIMARY KEY(warehouse_code, om_sta)`、`effect`（`DEDUCT_ALLOW|DEDUCT_DENY`）、`require_qty_src`、`effective_from/to`。种子 7 行 = 改造前常量桶逐字（1 条 `复核完成` ALLOW + 6 条作废词 DENY）⇒ **迁移跑完行为不变**，这是能切硬预留的前提。
- **判定顺序（默认拒绝）**：空终态拒绝 → 硬拒绝集合（作废类）拒绝且**即使表里配成 ALLOW 也不放行** → 查表异常 / 表为空 WARN + 常量兜底（渐进上线，空表不改行为）→ `decide`：专属行 > 全局行、同层 DENY 优先、两层都没命中即拒绝。
- **`require_qty_src` 是 ALLOW 行的必填项**（当前只 `base_goodscount`），空则整行跳过——不允许「允许扣减但说不清扣哪一列数量」的配置存在；跳过不等于反转为 DENY。
- **验证**：`S1OmStaWhitelistResolverTest` **19 passed**（含 `isAllowedByFallback` 与旧常量桶逐项一致）；真库 `S1OmStaWhitelistMySqlIT`（临时 schema `s1_om_sta_it`，MySQL 8.0.20）**9 passed**；`wms-j7-outgoodsmanage` 全量 **146 passed**（改造前 127）；`./init.sh --java-test` **46 类 422 tests 全绿**；`./init.sh --quick` **PASS**。
- **门禁同步**：`init.sh --java-test` 的硬编码测试清单加 `S1OmStaWhitelistResolverTest`（45 类 → 46 类），否则新单测不会被门禁覆盖。
- **踩坑**：`require_qty_src` 是 `NOT NULL DEFAULT ''`，IT 显式传 `null` 会撞 `SQLIntegrityConstraintViolationException` → 传空串；`*MySqlIT` 不在 surefire 默认包含模式内，必须 `-Dtest=` 显式指定。
- **证据**：`harness/evidence/F-047.md`（含 R4 为什么不在本仓 ALTER、6 条未验证边界）+ `harness/plans/M2-data-source-remediation-tracking.md`（四条整改项台账 + 渠道映射 5 段验收 SQL）；`feature_list.json` 新增 **F-047 `passing`**（47 条）。**JSON 体积治理**：`rules.agent_track_order`（全仓无读取点）外置到 `harness/feature-list-order.json` 并压排版，30437 → 29606 字节 / 118 → 66 行，为后续条目腾出预算。
- **仍未验证**：生产库是否有该表、由谁跑迁移（本仓只交脚本）；`om_sta` 全量枚举未知（只证到 `复核完成` 与 6 个作废词）；已发运/已回单/已装车/已完成 无证据仍禁止；多仓未验证（dev 只有 `''` 全局行）；白名单变更无审批与操作人留痕；dev `wm_om_notice_h` 0 行 → 复核链路端到端仍无法验证——**账本总开关继续 false**。
- 下一步：R4 `wm_om_notice_h.channel_code` 与 `md_goods.unit_cost_ref` 属共享表外部责任方，本仓只更台账；接着 `s1_channel_mapping` 装载验收（表 0 行、代码零引用）、库存↔批次关联，然后 M3 前置三件套（幂等端点 → Outbox → 补偿对账器）。

## 本轮 M2 数据源整改：渠道映射初版导入门禁（F-048，2026-12-01 17:2x~17:4x）

- **做的是"判据可执行"，不是"再写一份文档"**：台账 §3 的四条验收 SQL 原本只是文档字符串，要人肉贴进客户端、肉眼读百分比、没有退出码。本片把它固化成 `harness/tools/channel_mapping_gate.py`（只读），8 个检查、`exit 0/1/2`。
- **BLOCKED 与 FAIL 必须分开**：`FAIL` = 数据已装载但不达标（业务/本仓要改数据）；`BLOCKED` = 无法给结论（缺表、未装载、缺上游 `channel_code`、连不上、分母为 0）。混成一个非零码，运维只看到"红"，分不清"没开始"还是"不合格"。
- **短路设计**：表不存在 / 缺列 / 0 行 → 直接返回，不继续算比例（没有分母算比例就是骗自己）；`upstream.r4.channel_code` 缺失单独记 BLOCKED（P1 轨永久不可用，不得切硬预留）。
- **判据**：P2 客户轨与 P4 仓库轨 `UNMAPPED ≤ 10%`（口径与会签 Q5 初版导入准入一致）；换版重复规则 → FAIL；高门槛规则为 0 默认 WARN、`--require-high-gate` 时 FAIL（切硬预留前的严格模式）；「人工抽样一致率 ≥95%」与 TBD-3 的 ≥98%/≥99% **本工具不判**，不越界宣称。
- **结构**：纯判定函数 `evaluate(runner, schema, warehouse, ...)` + 最小执行面 `Runner.query(sql, args)`，单测用 `FakeRunner` 按 SQL 语义顶替，不 mock pymysql、不连库；SQL 以模块常量给出，与台账 §3 逐字同源。
- **真库实测纠正了一条错误结论**：此前正文写"`s1_channel_mapping` 表已建但 0 行"，实测 **`zo_wms` 里 `s1%` 只有 `s1_exec_grant_used`，该表根本不存在**（迁移从未执行）；同批确认 `md_om_sta_whitelist`（F-047 只交脚本）、`wm_om_notice_h.channel_code`（R4）、`md_goods.unit_cost_ref` 全部不存在。台账已按实测订正。
- **验证**：门禁单测 **21 passed**；harness 工具全量 **51 passed**（改造前 30）；真库运行 `BLOCKED` `exit=2`（理由：表不存在）；`./init.sh --quick` PASS（feature_list 48 条 / 30269 字节）。
- **证据**：`harness/evidence/F-048.md`（含 6 条未验证边界：PASS/FAIL 分支只有单测覆盖、P2 的 30 天窗口无真实样本、P4 依赖尚未存在的账本表、`effective_from` 未参与过滤是已知口径缺陷需会签、高门槛识别率不可机器判）；台账 §7 记录实测与订正；`feature_list.json` 新增 **F-048 `passing`**（48 条）。
- **仍未验证**：PASS 路径从未在真实数据上走过；生产库是否已建表未知；规则集格式未定 → **装载脚本刻意不写**（现在写只会写出一个猜的解析器）。
- 下一步：第 3 项余下部分（R4/`unit_cost_ref` 只更台账，库存↔批次关联）已并入台账；**第 4 项 M3 前置三件套：① 幂等查询端点已完成（F-049）→ ② Outbox → ③ 跨库补偿对账器** → 协议测试 1~4（5/6/7 已在 F-034 做过）。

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
