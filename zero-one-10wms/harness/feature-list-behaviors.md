# 功能对用户可见的行为（feature_list.json 外置正文）

> `feature_list.json` 有 30720 字节上限（`init.sh:210`），而每条功能的
> `user_visible_behavior` 正文是文档性内容。这里按功能号保存正文，JSON 里只留
> `id`/`title`/`status` 等机器字段。新增功能时：先在 JSON 里加条目，再把行为正文
> 追加到本文件对应小节。

## F-001 建立可执行的初始化、状态与验证入口

新会话在 Git Bash 执行 zero-one-10wms/init.sh --quick 后，

## F-002 储位管理前端页面（仓位图/储位信息/空储位/可用储位）

用户可在储位管理菜单查看仓位图与储位信息，查询空储位和可用储位，并导入导出储位明细。

## F-003 商品明细只读页面

用户可在基础资料中按商品名称/编码查询商品明细，并打开详情抽屉查看字段。

## F-004 建立可复现的运行时/端到端验证基线

在具备 Nacos、MySQL、Redis 和 C++ 编译环境的机器上，可按文档启动并走通至少一条登录→基础资料→库存…

## F-005 其他配置 25 项（品牌/港口/箱规/箱型）

用户可在其他配置菜单完成品牌、港口、箱规、箱型的列表、录入、修改、批量删除、导入、导出。

## F-006 wms-agent Python 服务骨架与 /agent/health 健康检查

开发者在 zero-one-10wms/wms-agent 使用系统 Python 3.14.7 执行 uv sync…

## F-007 网关 /agent/** 静态路由与前后端可达

通过网关访问 /agent/health 可达 Python Agent 服务并返回成功码，

## F-008 LLMProvider 抽象与可回放的模型路由

Agent 通过统一 LLMProvider 调用模型；

## F-009 6 个 L0 只读工具接入（STOCK-QUERY 等）

Agent 可调用 6 个只读工具获取库存、效期、未上架、待办、趋势、延时数据，

## F-010 ReAct 循环与 /agent/query 同步问数（按方案 LLMProvider 契约自研，未引入 AgentScope）

用户通过 POST /agent/query 提问（如“当前待上架多少件”），

## F-011 前端全局悬浮 AI 对话框

用户在任意业务页面右下角点击“AI 助手”按钮，即可弹出对话窗提问并看到回答与工具溯源。

## F-012 PostgreSQL wms_agent 状态持久化（sessions/traces/tool_calls）

每次问数都会落库，用户可在 GET /agent/trace/{traceId} 查到该次运行的完整步骤与工具调用记录。

## F-013 init.sh --agent harness 集成与 Agent 回放验证

开发者在 Git Bash 执行 zero-one-10wms/init.sh --agent 后，

## F-014 异常巡检 v0.2.0 前置项与测试基线（service-token / sort=oldest / 角色 / 菜单 / 索引）

管理员可配置巡检只读服务账号；

## F-015 异常巡检 v0.2.0 四类巡检实现（效期/未上架/延时/待办积压）

主管可手动或定时发起巡检，查看分级告警、证据链、责任人与建议动作，并完成认领/关闭/忽略。

## F-016 异常巡检 v0.2.1 出货异常与温度巡检

主管可独立开启出货异常和温度巡检，查看分级告警、证据链、责任人与建议动作，并完成认领、关闭和忽略。

## F-017 S1 每日巡检与异常自愈 Agent（M0 Day 0 作业状态流水）

现场作业的开始/派工/确认/复核/回单等状态变更被确定性落库为 wm_ops_state_event 流水（含作业人、代…

## F-018 S1 M1a 第一片：三槽服务令牌与网关三路分流

巡检读取、S1 自动执行与保守兜底分别使用独立服务令牌槽位；

## F-019 S1 M1a 第二片：PG V013–V019 持久化地基

S1 巡检快照、节拍租约、卡片与冷热证据、状态事件、Saga 执行、用户数据范围、运行熔断、验证/回测样本、日指标和能力…

## F-020 S1 M1a 第三片：ExecGrant 与 23 边状态机持久化

S1 执行授权使用 60 秒一次性 HMAC 令牌，范围哈希绑定仓库/货主/实体且防重放；

## F-021 S1 M1a 第四片：轴一/二/三引擎与 5 分钟 tick 快照冻结

系统按固定 5 分钟节拍冻结现场快照（现场队列 + 上一拍在途任务），

## F-022 S1 M1a 第五片：候选卡片落库与抽屉 feed

五分钟 tick 的冻结快照与候选卡被持久化，

## F-023 S1 M1a 第六片：tick 运行链路（能力开关→真实数据源→租约调度→persist_tick）

应用启动后每 5 分钟自动对配置仓执行一次 S1 巡检 tick：读取 agent_s1_capability_swit…

## F-024 S1 M1a 第七片：带 requireExecGrant 的灰区挂起受理端点与端点级 E2E

调度主管（ckjl）或管理层（gly）对灰区运单发起「临时挂起发运」受理时，

## F-025 S1 M1a 第八片：/zc-check/** 复核写端点后端鉴权加固

任何绕过前端直接调用装车复核写接口（POST /zc-check/batch-check、POST /zc-check/…

## F-026 S1 M1a 第九片：前端形态 B 右侧 AI 抽屉（对接 drawer feed）

登录后的 WMS 任意页面右上角常驻一个「S1 巡检」抽屉开关；

## F-027 S1 M1a 收口：五角色验收（dev 验收数据 + 真实浏览器角色矩阵 + 越权/服务令牌 403）

管理层、调度主管、班组长、货主运营、客服五类角色登录后打开右上角「S1 巡检抽屉」，各自只看到允许的卡型与脱敏摘要；无角色账号、越权仓库与服务令牌一律 403。

## F-028 S1 M1b：轴四 dev 影子（只读/影子评估 + MANUAL_CONSERVATIVE/DEV_FIXTURE 标识）

轴四在 dev 影子模式下只做只读评估：到期留痕、低可信复核与清货提案以影子卡进入抽屉，全部标 MANUAL_CONSERVATIVE/DEV_FIXTURE，不硬锁库存、不自动切线、不对外发送；能力键置 disabled 可一键停发。

## F-029 S1 M1b：常驻 dev 5 分钟 tick 调度（只读影子长期运行）

S1 tick 调度在 dev 常驻运行：每 5 分钟正点一拍，逐拍落快照并重放既有卡片（不重复建卡），每拍结果与拍内告警写入服务日志；进程被杀后重启自动接管（租约过期后以更大 fencing_token 接管），上游服务停掉时本拍明确跳过而未崩，axis4_expiry 置 disabled 时轴四影子停发而既有观察记录保留；全程不写库存、不对外发送。

## F-030 S1 M1b 第三片：底座 A 批次效期可信度来源接入（只读聚合 + 影子降档）

效期影子按「批次」拿到可信度档位：同一批次若存在任一手录/退货/无标记行，整批不计为高可信；低可信批次在轴四抽屉里多出一张「批次可信度复核」影子卡（归班组长，不锁库存、不外发）。没有来源记录的批次不判低可信，宁可不判也不错判。

## F-031 S1 M1b 第三片：TBD-3 分层抽检与双人复核协议

调度主管/管理层可按当前效期批次发起抽检批次（分层随机抽 200 单、京东/猫超高门槛渠道合计保底 40%），两位复核人各自登记档位，分歧必须第三人仲裁；接口返回总准确率、高门槛识别率与严重漏保护计数，并可按 7 天影子窗口查询是否达标。候选不足或分层超目标时直接拒绝建批次，绝不抽少凑数。全程只写 wms_agent 审计面，不锁库存、不切线、不对外发送。

## F-032 S1 M1b 第五片：降级总闸自动滞回（2 分钟拉闸 / 10 分钟解除）

调度主管/管理层可在 GET /agent/s1/runtime/guard 看到总闸状态、触发原因与最近每分钟的告警数/待处理卡片数；系统按「连续 2 分钟告警速率或待处理队列越限」自动拉响 degraded（只落快照、不新建卡片），并在降级起点之后连续 10 分钟双指标回落时自动解除；降级与解除都写回 agent_s1_runtime_guard，阈值自相矛盾时保持现状并告警而不崩拍。

## F-033 S1 M1b 第六片：每日 12 项 KPI 聚合（agent_s1_metric_daily）

调度主管/管理层可按仓按日聚合 12 项 KPI 并查看最近 N 天；缺数据时如实记不可计算

## F-034 S1 M1b 第七片：协议级必测 5/6/7（三槽并发 / ExecGrant 双密钥轮换 / SAVEPOINT 原子性）

无新增端点；保证并发刷新不重复换令牌、密钥轮换后旧令牌失效、事务半途失败不留半写

## F-036 S1 M1b 第九片：渠道映射五级规则求值 + 抽样小样本兜底 + UNKNOWN 留痕

抽检批次返回渠道来源、规则条数与未映射占比；高门槛渠道真实单不足 40% 时按小样本兜底执行并如实记 floorMet=false；新增只读端点 GET /agent/s1/audit/channel-rules 供调度主管与管理层查看生效规则集

## F-037 S1 M1b 第十片：渠道未映射占比并入每日 KPI rollup 观测

每日 rollup 与 KPI 面板新增 observations.channelMapping（样本数/未映射数/未映射占比/规则与降级来源/高门槛样本数/已复核数），无抽检样本时标 INSUFFICIENT 而不是给 0

## F-038 S1 M1b 第十一片：影子期每日观测登记与校验工具

每天运行一次只读取证工具，把降级总闸、抽屉卡片分布、KPI 观测（含渠道未映射占比）、TBD-3 影子窗口与 TBD-1 退出证据各抓一份快照写进 harness/data/shadow-observations/<日期>.json，并在 index.json 登记 sha256；verify 可校验文件未被改动且四份快照齐全

## F-039 S1 M2 第一片：库存账本 DDL（余额主表 + 预留流水表 + 渠道映射表，默认不落库）

仓库新增三份可执行的 MySQL 迁移：s1_stock_lot_balance（8 列复合主键 + version 乐观锁 + 双桶物理量与四类占用）、s1_stock_reservation_ledger（biz_idem_key 唯一键的只追加流水）、s1_channel_mapping（P2~P5 五级规则表）；任一环境可在独立 schema 内按序建表并由冒烟脚本断言主键列序、唯一键、字段类型与红线条数，跑完即销毁临时 schema，不触碰 zo_wms

## F-040 S1 M2 切片 2：账本记账核心（余额 + 流水同事务，默认关闭）

新增 s1.ledger 配置与记账核心：PUTAWAY/ALLOCATE/RELEASE/TRANSFER_OUT/TRANSFER_IN/TRANSFER_REVERT/DEDUCT 七类操作以「余额行 FOR UPDATE + version 乐观锁 + 流水只追加」在单个本地事务内落账；非负、四类占用之和不超过实物量、在途桶不得承载预留、高门槛预留不得来自 UNKNOWN 渠道四条红线在写入前拒绝；同一 biz_idem_key 重放返回既有流水而不重复记账；s1.ledger.enabled=false 时任何写入调用都显式失败且不触库

## F-041 S1 M2 切片 3：上架（PUTAWAY）钩子接入，账本与业务同事务

上架（batchShelf）写入 wm_to_up_goods 后，在同一个事务里调用 S1LedgerService.post 记 PUTAWAY；s1.ledger.enabled=false 时静默跳过，口径违规时上架与账本一起回滚；同一 upGoodsId 重放不二次加量

## F-042 S1 M2 切片 4：分波次（ALLOCATE）钩子接入，账本与业务同事务；账本上移 wms-common

分波次（genWave）置 bin_sta='N' 后同事务逐行记 ALLOCATE（只增占用、不动实物）；开关关闭静默、违规整笔回滚、同 id 重放不加量、bin_sta='Y' 不占用。详见 F-042.md

## F-043 S1 M2 切片 5：下架（TRANSFER_OUT + TRANSFER_IN）钩子接入，双边同事务

下架拣货修改（共用 appendDownPickEvents）在 base_goodscount 真变时同事务记 TRANSFER_OUT（在库减）+ TRANSFER_IN（在途增），总量守恒；开关关闭静默、违规一起回滚、重放不二次搬运、只改 down_sta 不搬货。详见 F-043.md

## F-044 S1 M2 切片 6：复核扣减（DEDUCT）钩子接入，在途实物扣减与复核同事务

装车复核（updateBatchCheck）在同事务里先按主键加锁读下架明细、UPDATE 成功后按 base_goodscount 扣减在途实物并记 DEDUCT 流水；终态不在白名单、缺数量/单位一律不扣，作废类终态禁止先扣后冲正；重复复核不二次扣减。详见 F-044.md

## F-045 S1 M2 切片 7：期初回填（停窗作业），把业务真账搬进账本

停窗窗口跑 POST /stock/s1/backfill/plan 出行数核对、差异清单与跳过原因（不写账本）；plan 核对无误后带 confirm=true 跑 apply，按 wv_stock 五路来源聚合的实物量、wm_om_qm_i 的已分配占用、wm_to_down_goods 未回单的在途三段分别记 PUTAWAY/ALLOCATE/TRANSFER_IN 入账本并留流水；账本未开启整段阻断、apply 未带 confirm 拒绝执行、缺单位或净额非正一律跳过、已冻结（DRIFT_FROZEN）行不写、重跑靠 BACKFILL: 幂等键判重放。详见 F-045.md

## F-046 S1 M2 切片 7：小时级三方对账，漂移即冻结并停写

每小时对账本 vs 业务真账 vs 在途，漂移即冻结该仓并停掉账本写入、禁止自动抹平；解冻须人工确认后再连续两次对账正常；单位换算不一致只出修复单。详见 F-046.md

## F-047 S1 M2 切片 8：出库终态白名单落表，DEDUCT 改读表

复核扣减在途实物前先查白名单表，默认拒绝；作废类即使在表里被配成允许也绝不扣减；表空或表不可读时回退到与改造前一致的常量规则并打 WARN。详见 F-047.md

## F-048 渠道映射初版导入门禁（只读可执行门禁 + 真库实测 BLOCKED）

一条命令给出渠道映射能否放行的结论：缺表/未装载/缺上游 channel_code/无分母一律 BLOCKED（exit 2），数据不达标 FAIL（exit 1），全达标 PASS（exit 0）；不再靠人肉跑文档里的 SQL。详见 F-048.md

## F-049 S1 M3 前置 1：统一幂等查询端点（只读对账，NOT_FOUND 在途可重试）

GET /stock/s1/idempotency/{key} 回答“这个键现在怎么样了”：SUCCEEDED 返缓存响应、COMPENSATED 停止推进、COMMITTED_PENDING_RESP 可退避重试、只有失败表有记录返 FAILED_TERMINAL、两表都没有返 NOT_FOUND（已回滚或在途，必须原键+新 jti 重试）；表未建返 503 而不是伪装成 NOT_FOUND。详见 F-049.md

## F-050 S1 M3 前置 2：通知 Outbox 状态机（PENDING/SENDING/SENT/CANCELLED/MANUAL_CHECK/DEAD）

通知先落 Outbox 再由 worker 幂等投递：SKIP LOCKED 抢占、租约 + fencing_token 双条件回写；可重试失败按 30/60/120/240s 退避重试 5 次后转 DEAD，确定性失败直接 DEAD；租约过期（发信中途崩溃）一律转 MANUAL_CHECK 绝不自动重试，须人工带证据裁决 RETRY_ONCE（递增 token）或 ABANDON；/cancel 只对 PENDING 生效。详见 F-050.md

## F-051 S1 M3 前置 3：跨库补偿异步对账（S1CompensationReconciler，60s 收敛）

补偿做在 MySQL、状态记在 PG，两边会错开：对账器每 60 秒拿 comp:{exec_id}:{step_seq} 去问幂等端点，全部步骤都收敛才把执行从 COMPENSATING 推到 COMPENSATED；NOT_FOUND 与 COMMITTED_PENDING_RESP 只等待，终态失败与认不出的状态写卡死证据并升级、绝不动执行状态；没有步骤事实时不猜。另给只读守卫 GET /s1/executions/{id}/guard，只有 PARTIAL_FAILED 可恢复，COMPENSATED 等一律给出不可恢复原因。详见 F-051.md

## F-052 S1 M3 首个真实写端点：外包派工 OUTSOURCE_CALL（票据 + 幂等门闩 + 可逆补偿）

外包派工第一次把「一次性票据 → 幂等门闩 → 业务表写 → 可逆补偿」串成一条链：同一执行重复派工被 uk_outsource_exec 在数据库层拒绝、重试回放首次响应、补偿只影响 DISPATCHED 行且已撤销按幂等成功返回 executed=false；默认 s1.m3.write-enabled=false，两个端点都能演练但一行业务数据都不写。详见 F-052.md

## F-053 S1 协议测试 1/2（账本侧）：并发撞键、锁等待超时与 NOT_FOUND 在途重试

两个线程同时用同一个幂等键打进来时，只有一条业务记录落库、败者拿到与首次逐字节相同的响应；账本行被别的事务锁住超过等待时间返回 409 而不是 500，调用方据此知道可以原键重试；首事务未提交时对账看不到门闩行（这就是 NOT_FOUND），按原键重试只会回放、不会产生第二次业务写；已补偿、终态失败、请求指纹不一致三种情况一律拒绝重放。详见 F-053.md

## F-054 S1 M3 Saga 步骤写入路径：agent_s1_execution_steps 生命周期

外包派工第一次把「一次性票据 → 幂等门闩 → 业务表写 → 可逆补偿」串成一条链：同一执行重复派工被 uk_outsource_exec 在数据库层拒绝、重试回放首次响应、补偿只影响 DISPATCHED 行且已撤销按幂等成功返回 executed=false；默认 s1.m3.write-enabled=false，两个端点都能演练但一行业务数据都不写。详见 F-054.md

## F-055 S1 M3 Saga 调度器：按序推进、失败即停、逆序补偿

一次执行的多步下游调用按序推进并逐步落库；某步失败后不再调后续步骤，已成功的步骤逆序撤销，补偿失败不抛给调用方而是留给对账器；重跑时已成功步跳过、已失败步不会被翻成成功。详见 F-055.md

## F-056 协议测试 3：跨库补偿异步对账（Python 侧端到端）

补偿在 MySQL 侧提交成功后，对账器在后续几轮里把执行收敛为 `COMPENSATED`，之后 `/resume` 物理拒绝；
只提交了一部分时保持 `COMPENSATING` 继续等；网关查不到时算等待、绝不算已落地；
已收敛的执行再对账不再改变任何东西。

## F-057 协议测试 4：Outbox 崩溃与人工恢复（真库端到端）

通知发送进程崩溃后，那条通知只会转人工待判、不会被任何后台进程自动重发；
人工裁决必须留下凭证，选「再发一次」会强制换一个新的租约栅栏号，迟到的旧回执无法覆盖结果。

## F-058 S1 硬鉴权装配进 j2，Outbox 写端点补 @S1HardAuthorize

Outbox 的取消与人工裁决是写动作（RETRY_ONCE 会把已停止的通知重新发给客户，ABANDON 会终止投递链），
必须由方法级硬鉴权拦住，而不是只靠"页面没有按钮"。没登录态 401、角色不匹配 403、角色命中才真正进入业务方法；
只读查询不受硬鉴权约束。启动类必须扫到 S1 授权切面所在的包，否则注解会静默失效。

## F-059 S1 配置登记：system.yaml 的 s1 开关块与一致性门禁

运维在 Nacos 的 system.yaml 里能看到全部 S1 开关（事件流水、记账总闸、对账、通知外发、M3 写放行），
每个键的值都等于代码默认值，加块不改变行为。代码新增开关却没登记、登记了却没有代码读取、
或该文件被写成非 ASCII，都会被门禁工具判失败——不需要靠人记得同步。

## F-060 状态机与 SLA 表的设计文档一致性校准

23 条状态迁移与 9 类卡片 SLA 不再各存两份：测试直接读设计文档 §6.4 的两张表，
与 `state_machine.RULES`、`card_service.SLA_MINUTES`、`axis4.shadow_sla_minutes` 逐行比对。
文档改了代码没改、代码改了文档没改、状态名拼错、某类卡片退出 SLA 表，都会立刻变红；
文档文件被改名或移动也判失败，不允许静默跳过。

## F-061 影子观察窗口覆盖门禁：连续 7 天与抽样充分性

「连续 7 天影子观察」不再是一句口头进度：工具按索引里最新的一天往回数 7 天，
回答凑够没有、缺哪几天、有没有降级或抽样不足、定时任务是不是停了（最新一天距今几天），
并重算每个日期文件的 sha256 与索引比对。缺天判 1、文件不可用判 2、抽样不足判 3，
三者同时出现时先说"缺了哪几天"。当前真实状态是 2/7 天，工具如实报 INCOMPLETE。

## F-062 三条 S1 证据门禁接进 init.sh（必过项与只报告项分流）

`./init.sh` 现在会跑 S1 证据门禁：配置绑定与 `nacos-config/system.yaml` 不一致直接 FAIL，
每次默认检查都跑；渠道映射（缺表/连不上库）与影子窗口（未满七天/抽样不足）如实打印 WARN
但不阻断，发版前用 `S1_GATES_STRICT=1 ./init.sh --s1-gates` 才升级为失败。
门禁脚本自己崩掉（非预期退出码、无 JSON）一律算失败，哪怕是只报告项。
