# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-11-30
- 登记队列：**35 条全部 passing**，0 blocked / 0 in_progress；F-004 运行时基线已于 2026-11-30 闭环。
- 门禁基线：全绿 —— Java `./init.sh --java-test` 34 类 263 tests、Python 带真实 PG 915 passed / 12 skipped、前端 106 passed / 10 failed（既有）、`./init.sh --quick` 53 PASS / 0 FAIL / 1 WARN、权限 baseline 349/349 + 2 端点；C++ `wms-c3-chuweiguanli` 本机可编译（cmake + ninja + MSVC 14.44）并在 8103 真实运行（F-002 达 e2e）。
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

- M1a 十片（F-018、F-019~F-027）与 **M1b 八片 F-028~F-035** 已收口；F-004 运行时基线已闭环。**TBD-1/TBD-3 退出证据现受数据量阻塞**：测试环境 `wm_ops_state_event` 仅 10 行/1 天、显式扫描 0.50、仅 `NORMAL` 一桶、0 峰值日，且含 `TEST-*`/`PROBE-*` 探针行（回放闸门整批拒绝）；`wm_om_notice_h/i`、`wm_notice_conf` 均 0 行，`md_cus` 仅 3 个货主。**2026-11-30 已由工程侧创建生产只读账号 `wms_s1_ro`（8 张表仅 SELECT，口令只存用户级环境变量与 gitignored 文件，不入库）并按用户指定把窗口定为 2026-11-30→2026-12-14**；预检 `NO-GO`（未来窗口无数据，回溯窗口仍只有 1 天/10 行/0.50），即**本环境无 14 天历史**，到期后需重跑预检或换有历史的生产库，不得为凑门槛造数。**渠道映射承接方案已出**（`harness/plans/s1-channel-mapping-acceptance.md`）：四级优先级规则表（`ORDER_CHANNEL`→`OWNER_THIRD`→`OWNER_CLASS_ORDER`→`OWNER_ONLY`→未命中 `UNKNOWN` Fail-Safe）+ TBD-3「京东/猫超 ≥40%」= 分层过采样配比（高门槛 ≥80 单）+ 小样本兜底条款（<80 单则高门槛 100% 全量复核、其余补足或拉长窗口）；**规则内容属业务前置门禁**（规则集 ≥80% 覆盖、≥20 张标定单据、渠道口径确认书、归口责任人），工程侧只承接求值器与留痕，5 条待实施项列在方案 §7，本轮未实施。缺口报告 `harness/evidence/EVIDENCE-GAP.md`、采集协议 `harness/plans/M1b-exit-evidence-plan.md`、生产入口 `harness/tools/prod_sampling.py`、闸门 `harness/tools/replay_backtest.py`。M2 冻结评审清单已备并于 2026-11-30 完成 31 项预审（`A/A-` 4 项、`B` 9 项、`C` 18 项，报告 `harness/evidence/M2-freeze-pre-review.md`）；预审四项前置：按真实库修订附录 F 列名、补「账本 DDL 草案（V023+）」作为评审附件、对账 1 口径去掉 `kuctype` 中文依赖、`TEST-*`/`PROBE-*` 数据一律不得作为数量比对证据。**2026-11-30 16:20 已产出评审输入三件套草案**：`harness/plans/M2-appendix-F-revision-draft.md`（附录 F 修订）、`harness/plans/M2-ledger-ddl-draft-V023.sql`（账本 DDL 草案，**未纳入迁移目录**）、`harness/plans/M2-reconciliation-sql-draft.sql`（对账 1~4 口径）；18 项 C 的「载体缺失」已解除，但**载体齐备 ≠ 冻结通过**，仍需评审会逐项判定。评审会待裁四项：1.1 双键定义、2.1 `PUTAWAY`/`TRANSFER_*` 触发点范围、6.1/6.2 容忍度、6.3 **`chl_shl` 语义**（实测附录 F 的 `goods_qua × chl_shl = base_goodscount` 6 行仅 2 行成立，同单位比较 6/6 成立 → 裁定前 RECON_2 只告警不熔断）。另实测修正：批次事实源是收货 `wm_in_qm_i.goods_batch`（四张作业表都有 `goods_batch`，`wv_stock` 没有）；污染标记列是 `id`（`TEST-UP-0-*`/`TEST-DOWN-0-*`），`wm_to_down_goods.order_id` 46/46 为 NULL；批次维度 dev 6/6 全 unmatched，须等生产只读数据。其余可推进项：`psycopg-pool` 待性能证据；F-002 的导入 xlsx / FastDFS / 托盘删除成功路径未覆盖。
- **M1b 仅限 dev 影子；M2（库存账本架构）待独立冻结；M3 live 未放行——三者均不得开工。**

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

## 本轮 F-002 C++ 储位修复与真实 8103 验收（2026-11-30）

- 本机实测可编译：`cmake`（VS Code 内置 CMake/Ninja）+ MSVC 14.44 + 全部预编译库，既有 `out/build/windows-x64-debug` 可直接增量构建 —— 推翻此前「本机无 cmake/MSVC」的结论，`wms-cpp/AGENTS.md` 的 static-only 前提按实情更正。
- 六处缺陷修复：①详情 GET 路由缺前导 `/`（永远 404）；②托盘 DELETE 声明 `{id}` 却从 body 取参（请求挂起）；③`ChuWeiMapper` 比 SELECT 少读一列导致第 10 列起全部错位（`zui_da_ti_ji` 等恒空、`znode` 读不到）；④`listAll` 只透传 10 字段 → 25 字段；⑤`cangkudingyi/StoreDAO` 第 3 列重复 `store_code`（`store_text` 永远错值）；⑥导入控制器只保留末行结果、失败返回空响应体 → 汇总 total/failed/firstFailedRow 并以 9999 返回。
- 另修一处跨 TU 的 ODR 冲突：`dao/cangweitu/StoreMapper.h` 与 `dao/cangkudingyi/StoreMapper.h` 同名 class 的 inline 成员被链接器合并，仓位图查询把 `StoreDO` 当 `WvDO` 解释 → 栈损坏（`Run-Time Check Failure #2` / mysqlcppconn 断言）与永久挂起；改名为 `WvStoreMapper` 并重写 SQL（派生表左连接 + 参数化 + LIMIT 1000）后恢复。
- dev 验收数据（可回滚）：5 个既有储位补坐标并置 `ting_yong='Y'`，新增 `BIN-F002-E01/E02`（KW-E-01、KW-F-01，空储位）→ 空储位/可用储位各 2 行、仓位图 7 格；回滚 SQL 记在证据文件。
- 实测：`query-chuwei` 200/7 行/24 字段、`huo-qu-chu-wei-xiang-xi-xin-xi` 200、`query-store` 200/7 格（红绿正确）、`get-kongchuwei-list` 200/2 行、`query-usefulbin-list` 200/2 行、`DELETE shanchutuopan/not-exist-id` 200+9999（不再挂起）。
- 真实浏览器（Chrome 158，admin 登录态，vite 3000 → 网关 10001 → 8103）：仓位图渲染 7 个格子（KW-A-01 红、KW-E-01 绿）、储位信息 7 行含所属客户 C001/产品属性/备注、空储位 2 行、可用储位 2 行；截图 `harness/evidence/assets/f002-{cangweitu,chuwei-info,kong-chuwei,keyong-chuwei}.png`。
- 未覆盖：导入 xlsx 实传（需构造 28 列文件）、FastDFS 上传（`dfs_client_win.dll` 未实际调用）、托盘删除成功路径（无 dev 托盘数据）。

## 本轮 M2 冻结准备三件套（2026-11-30 16:20）

- 起因：用户问「还不能开工 M2 吗」。结论：**M2 实施不能开工**（冻结评审未过、M3 未放行），但评审输入可补齐。
- 三份草案（**均为评审会附件，不是 M2 实施代码**，未纳入迁移目录、不会被任何调度器或测试执行）：
  ① `harness/plans/M2-appendix-F-revision-draft.md` —— 附录 F 表 1 按真实库改列名（`bin_id`/`pro_data`/`om_notice_id`/`im_notice_id`、`bin_id_from`/`bin_id_to`）、7 类操作触发点、4 项待裁；
  ② `harness/plans/M2-ledger-ddl-draft-V023.sql` —— 账本/明细/预留/对账四表草案（`uk_ledger_biz_idem`、`uk_lot_balance_key`、`chk_lot_qty_conserve`、`chk_reservation_high_gate_channel`、期初回填模板、灰度顺序）；
  ③ `harness/plans/M2-reconciliation-sql-draft.sql` —— RECON_1~4 口径 SQL 与漂移熔断建议（RECON_1 绝对差 ≤0 且相对差 ≤0.5%；RECON_2 裁定前只告警；解除需连续 2 次 OK，滞回与 §4.1 总闸同构）。
- 真实库只读实测（账号 `wms_s1_ro`，`zo_wms@192.168.89.128:3306`）：RECON_1 通过（按 `(ku_wei_bian_ma, cus_code)` 聚合 `wv_stock.base_goodscount` → 6 行，无中文依赖）；
  RECON_2 附录 F 原表达式 6 行仅 2 行成立（4 行 DRIFT 全在 `chl_shl=50` 的 RL001），同单位比较 6/6 成立 → `chl_shl` 语义须裁定；
  RECON_3 因 `order_id` 全 NULL 在 dev 无区分度；批次左连接 6/6 全 unmatched；污染标记列是 `id`。
- 状态文件：`harness/evidence/M2-freeze-pre-review.md` 新增「冻结准备三件套」小节；`harness/plans/M2-freeze-checklist.md` 的 C 项标注「载体草案已备，待评审会判」并新增待裁四项。
- 未做：未创建任何 M2 表、未写任何 M2 实施代码、未改附录 F 正文、未改设计文档。
