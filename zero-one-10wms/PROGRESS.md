# Progress

> 热路径状态摘要（上限 80 行）。功能级验证步骤与证据全文在 `zero-one-10wms/harness/evidence/<ID>.md`；逐轮历史在 `zero-one-10wms/harness/progress-archive/`；稳定事实与决策在 `zero-one-10wms/.workbuddy-ai/memory/MEMORY.md`。
> 状态机与规则以 `zero-one-10wms/feature_list.json` 为唯一事实源；本文件只做摘要，不重复第二份事实。

## 当前已验证状态

- 日期：2026-11-29
- 登记队列：**29 条全部结项** —— 27 条 `passing`、2 条 `blocked`（F-002 运行时不可用、F-004 环境缺失），**当前无 in_progress**。
- 门禁基线（全绿）：Java `./init.sh --java-test` 32 类 249 tests；Python 带真实 PG 799 passed / 12 skipped；前端全量 vitest 106 passed / 10 failed（10 个失败与开工前基线逐条相同，均为依赖真实 HTTP 的既有用例）；`./init.sh --quick` 53 PASS / 0 FAIL / 1 WARN（cmake 缺失，C++ runtime_unverified）；权限 baseline 349/349 + 2 个已声明端点。
- 已通过项（逐条证据见 `harness/evidence/<ID>.md`）：
  - harness：F-001、F-005（static_pass）、F-013（e2e_pass）。
  - AI-Agent 问数：F-006/F-007/F-011/F-012/F-013（e2e_pass）、F-008/F-009/F-010（unit_pass）。
  - 异常巡检：F-014/F-015/F-016（e2e_pass）。
  - S1 M0：F-017（e2e_pass）。
  - S1 M1a：F-018（e2e_pass）；F-019~F-025（unit_pass）、F-026（**e2e_pass**，真实浏览器验收）、F-027（**e2e_pass**，五角色真实浏览器矩阵 + 越权/服务令牌 403）—— PG 迁移地基 / ExecGrant 与 23 边状态机 / 三轴引擎与 tick 冻结 / 卡片落库与抽屉 feed / tick 运行链路 / 灰区挂起受理端点 / `/zc-check/**` 鉴权加固 / 前端形态 B 右侧抽屉 / 五角色验收收口。
  - S1 M1b：F-028（**e2e_pass**，轴四 dev 影子：只读评估 + `MANUAL_CONSERVATIVE`/`DEV_FIXTURE` 标识 + 不硬锁/不切线/不外发 + `axis4_*` 一键 `disabled` 回滚且保留观察记录；证据全部来自 dev 与 dev_fixture 数据，不作生产验收证据）。
  - S1 M1b 第二片：F-029（**e2e_pass**，常驻 dev 5 分钟 tick 调度：槽位贴边界连跑、崩溃后重启/接管、数据源间歇不可用降级、`axis4_*` 停发保留观察记录、库存三表行级摘要前后一致；证据仅 dev）。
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

- M1a 十片（F-018、F-019~F-027）与 **M1b 前两片 F-028（轴四 dev 影子）、F-029（常驻 tick 调度）** 已收口。**下一步需用户放行**：可选轴四后续（批次可信度来源接入、影子抽检口径 TBD-3）、M1a/M1b 硬化项（`psycopg-pool`、能力开关种子进生产配置、真实角色数据）仍待性能证据触发，不提前；F-002/F-004 待 C++ 环境。
- **M1b 仅限 dev 影子；M2（库存账本架构）待独立冻结；M3 live 未放行——三者均不得开工。**

## 本轮 harness 重构（2026-11-28）

- 开工热路径瘦身：feature_list.json 161.7 KB → 18.0 KB（证据外置到 `harness/evidence/`）；PROGRESS.md 141.6 KB → 本文件，历史归档到 `harness/progress-archive/`。
- 规则层下沉：四栈局部 AGENTS.md 建于 `wms-java/` `wms-cpp/` `wms-frontend/` `wms-agent/`；父根与子仓 AGENTS.md 退回目录页。
- 冲突修正：`architecture.md` gitlink 决策、`MEMORY.md` 的 `git add -A` 口径、`enforcement-capability.md` 死链均已修复。
- 防膨胀门禁：`init.sh --quick` 新增体积告警（AGENTS.md / PROGRESS.md / feature_list.json 越限即 `[WARN]`）。
- 检索面治理：`.gitignore` / `.ignore` 补齐 `.venv/`、`.uv/`、`node_modules/`、`pytest-of-*/` 等（父根与子仓各一份 `.ignore`）；`wms-agent/pyproject.toml` 增 `norecursedirs`，pytest 收集面收敛到 `tests/`——对拍默认配置收集数 769 = 769（= 757 passed + 12 skipped），无用例丢失。

## 本轮真实浏览器验收（2026-11-28）

- 环境修复：10001 网关（陈旧 46h，端口在听但全部请求挂起）与 11200 Agent（陈旧 45h，早于 F-022 router，feed 直连/经网关均 404）经用户批准重启后恢复；同轮启动 j7（10710）、j5（10510）与前端 vite（3000）。
- 真实链路取证：服务令牌 → 网关 → j7 → MySQL → 轴引擎 → PG 的真实 tick 落卡（第 1 拍 created=1、第 2 拍 replayed=1 幂等、第 3 拍 STALL_SUP）；`S1LifecycleScheduler` 在真实 deadline 后把卡从 `PENDING_ACTION` 推进到 `FALLBACK_TRIGGERED`；`GET /agent/s1/drawer/feed` 返回 1 张卡与后端 `serverNow`。
- 浏览器取证（`agent-browser` + 真实 Chrome 158，截图在 `harness/evidence/assets/`）：F-026 抽屉渲染该真实兜底卡（标题「管理层 · 异常熔断抽屉」+ `management` 徽标 + `P1 R2` + 「兜底 已超时」+ 页脚服务器时间）；F-003 商品明细页渲染 j5 真实 3 行数据。
- 未覆盖与边界：登录表单带行为验证码，浏览器会话用真实 `/auth/oauth/token` 取得的令牌注入 `localStorage.token` 建立（该令牌同时写入网关校验键 `admin:token`）；四类非管理层角色本环境无账号，仍只有 vitest 证据；F-002 三端点经网关实测 500，如实记 blocked。

## 本轮 F-027 五角色验收收口（2026-11-29）

- 用户 m06131 指定：只补 dev 验收数据，不做生产配置；验收通过后再转 M1b dev 影子；F-002/F-004 继续 blocked；`psycopg-pool` 不提前。网关 10001 与 Agent 11200 保留复验，j5/j7/vite 按需拉起。
- dev 验收数据（幂等可回滚，脚本在 `.runtime_tmp/f027_seed_{accounts,scopes,cards}.py`）：MySQL `zo_wms` 新增 4 角色 `s1_sup/s1_ldr/s1_ops/s1_cs` + 4 账号 `s1_*_acc`（密码 `S1-accept-2026`）；PG `ragent` 新增 `agent_user_team_scope(s1_ldr_acc→TEAM-1)`、`agent_user_customer_scope(s1_ops_acc/s1_cs_acc→C001)` 与 4 张 `dev_fixture` 角色卡（`STALL_LEADER/ECON_GRAY/TTL_NOTICE/CS_NOTIFY`，走生产 `create_card` 路径）。能力开关沿用 F-023 的 3 条 `dry_run/cold_start`。
- API 矩阵（经真实网关）：admin(gly) 只见 `STALL_SUP/FALLBACK_TRIGGERED`（摘要 7 键全量）；`s1_sup` 见 `STALL_LEADER(TEAM-1)+STALL_SUP+WIP_TRAFFIC_LIGHT`（全量）；`s1_ldr` 只见 `TEAM-1` 的 `STALL_LEADER`（摘要脱敏为 `policyVersion/tickAt`）；`s1_ops` 只见 `C001` 的 `ECON_GRAY+TTL_NOTICE`（脱敏）；`s1_cs` 只见 `C001` 的 `CS_NOTIFY`（脱敏）；insp 服务令牌 → 403 `9997`「服务令牌不可访问人类 S1 抽屉」；`s1_ops @W99` → 403「仓库 W99 不在允许范围内」；无令牌 → 401。
- 真实浏览器（`agent-browser` + Chrome 158，五个账号各自注入令牌 → `/base-data/Commodity-detail` → 点「S1 巡检抽屉」）：五张截图 `harness/evidence/assets/f027-drawer-{supervisor,leader,ops,cs,management}.png`，抽屉标题、角色徽标、卡型与数量与 API 矩阵逐行一致；浏览器内 `fetch` 走 vite 代理复跑越权 403 / 服务令牌 403 / 无令牌 401 三条路径。
- 登录链路事实：`POST /auth/oauth/token` 是 oauth2 端点，不经 captcha、**不写** Redis `username:token`；只有 `/login/authLogin` 写该键；网关 `isLogout` 据此比对。脚本令牌须经 `f027_inject_all.py` 注入 Redis 才能过网关。
- 门禁：`wms-agent` 全量 pytest **757 passed / 12 skipped**（与基线持平，本片无源码改动）；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=27、ids 升序、priority 连续、in_progress=0。
- 未覆盖：登录按钮（含验证码）未由自动化通过；抽屉内动作按钮仍是 M1a 只读提示，未点击取证；tick 未启用，真实 tick 落卡证据沿用 F-026 的 11/28 小节。
## 本轮 F-028 轴四 dev 影子（2026-11-29）

- 用户 m06715 放行并严格限定范围：只读/影子评估、`MANUAL_CONSERVATIVE` 与 `DEV_FIXTURE` 标识、**不硬锁库存、不自动切线、不对外发送**、`axis4_*` 可一键置 `disabled` 回滚、影子数据不得作为生产验收证据；M2/M3 继续冻结。
- 落码（新增 3 + 修改 5）：`wms-agent/app/s1/axis4.py`（纯函数评估：TTL 窗 `0 ≤ remaining_days ≤ 1`、清货窗 `≤ 7` 天、过期 → P0、`trust_level` 缺失只出 warning 不判低可信、`default_team_key` 只取库区前缀不推断工位）、`app/s1/expiry_source.py`（只读 `GET /stock/expiry-warning/query-all`，服务令牌 + 分页完整性校验）、`tests/test_s1_axis4.py`（20 例）、`tests/test_s1_axis4_shadow.py`（14 例）；改 `app/s1/tick.py`（`CAP_AXIS4` + 轴四三分支：disabled 停发留 warning、live（M2/M3 冻结）不出卡、其余出影子卡）、`app/s1/card_service.py`（plan 附 `decisionMode`/`evidenceGrade=DEV_FIXTURE`/`productionEvidence=false`、影子卡 `timeout_fallback_action=MANUAL_ONLY`、网关拒绝可执行影子卡、指纹剔除 `remaining_days`/`quantity`）、`app/s1/tick_runner.py`（数据源不可用只跳过影子不阻断主拍）、`app/main.py`（装配）；前端 `src/apis/s1-drawer.ts`、`src/components/s1-drawer/index.vue`（`影子·DEV_FIXTURE` 标签 + 「仅留痕待人工确认，不自动执行、非生产验收证据」提示条）、`src/components/s1-drawer/index.test.ts`（+1 例）。
- 真实 dev 取证（无 mock）：j6 stockln 起于 10610 → 服务令牌取数 → 真实 `mv_stock_yj` **6 行**（货主 1250/710500/X00001）；真实 tick → `created=3`（3 张 `CLEARANCE_PROPOSAL` 影子卡，`executable=false`、`MANUAL_ONLY`、`badge=dev_fixture`）→ 再拍 `created=0 replayed=4`（幂等）→ `axis4_expiry=disabled` 后 `created=0` 且既有 3 张卡 `card_id`/`created_at`/`state` 原样保留（观察记录不删），验证后恢复 `dry_run`。视图无「效期来源」字段 → 6 批次一律不判低可信（不虚构来源）。
- 真实浏览器（Chrome 158，`agent-browser`）：`s1_ops_acc` 抽屉渲染 3 张轴四卡，均带「影子·DEV_FIXTURE」+「M1b MANUAL_CONSERVATIVE 影子：仅留痕待人工确认…」+「超时兜底：MANUAL_ONLY」，页脚服务器时间 `2026-11-29T20:58:00+08:00`；截图 `harness/evidence/assets/f028-drawer-ops-shadow.png` sha256 `30226f80c397a77036fa0276481ac3fc4faeb5b647e0159087134dc2eff0b03b`。
- 门禁：`wms-agent` 全量 pytest **791 passed / 12 skipped**（基线 757，+34）；前端全量 vitest **106 passed / 10 failed**（基线 105/10，10 个失败逐条相同）；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=28、in_progress=0。
- 未覆盖：证据全部来自 dev 与 dev_fixture 数据，**不作生产验收证据**；低可信只有纯函数与单测证据（无真实来源字段）；轴四写口与审批未实现（M3）；tick 常驻调度未开启；抽屉内动作按钮仍只读。

## 本轮 F-029 常驻 dev 5 分钟 tick 调度（2026-11-29）

- 用户 m07156 放行：先让轴四影子在 dev 连续运行，验证重启恢复、数据源间歇不可用、开关停发与长期影子观察；范围仍限 dev 影子（`executable=false`、不写库存、不外发），M2/M3 继续冻结，批次可信度与 TBD-3 暂不做。
- 落码（新增 1 + 修改 3）：`app/s1/tick_runner.py`（单拍异常隔离：`CardPersistenceError` → 跳过不覆盖审计快照、其它异常 → `RUN_FAILED` 后循环继续；新增 `seconds_to_next_slot()` 把固定 sleep 换成对齐下一槽位的自适应 sleep，避免每拍耗时累加成漂移漏拍；每拍把 `outcome.warnings` 逐条写 WARNING）、`app/main.py`（`configure_logging` 在 lifespan 开头装 root handler，否则应用 logger 的 INFO 被 uvicorn 丢弃、常驻节拍无轨迹）、`app/config.py`（`log_level` / `WMS_AGENT_LOG_LEVEL`）、新增 `tests/test_s1_tick_resident.py`（8 例）。
- 真实 dev 常驻取证（真实网关+Agent+PG+j6/j7，无 mock）：设计节拍 300s 连跑 `21:40/21:45/21:50` 三槽位全部 `ok 快照=True 新卡=0 重放=5` 且贴墙钟边界；杀进程重启 → 下一槽位立即接管；`f029-dead-owner` 强占租约（fencing 18）→ 连续三拍 `lease_held_by_other_worker` → 90s 过期后 `21:25` 以 fencing 19 接管，旧 token 续约被拒；停 j6 → 轴四 `source:error:http_503` 跳过、主拍仍 ok（重放 5→2），停 j7 → 本拍 `skipped ops_source_unavailable` 且不落快照，两服务重启后 21:31 自动恢复；`axis4_expiry=disabled` → 下一拍重放 2、卡片与事件数不变，恢复 `dry_run` → 重放 5。
- 只读证明：`agent_s1_snapshots` 13→28（21:20→21:51），cards 仍 9、card_events 仍 19、租约每拍释放；`wm_om_notice_h`/`wm_to_down_goods`/`wm_om_qm_i` 三表行级 sha256 **前后完全一致**。
- 门禁：`wms-agent` 全量 pytest **799 passed / 12 skipped**（基线 791，+8）；`./init.sh --quick` **53 PASS / 0 FAIL / 1 WARN**；`check-feature-json` features=29、in_progress=0。
- 已知行为（非缺陷）：同一槽位内改过能力开关时，上一进程已按旧开关写过该槽位快照 → 本进程 `capability_snapshot` 不一致判 `SnapshotConflict` 并跳过该槽位（不覆盖审计事实），下一槽位恢复；实测 21:35 槽位、21:40 恢复。
- 未覆盖：观测窗口约 30 分钟（3 个设计槽位），非 7 天级长跑；批次可信度来源与 TBD-3 抽检按用户指令未做；生产部署形态（`WMS_AGENT_S1_TICK_ENABLED` 默认 false、进程守护、日志轮转）未配置；单进程多仓未覆盖。
