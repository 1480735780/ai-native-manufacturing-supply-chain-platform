# S1 实施方案：未决项与放行登记（截至 2026-12-02 13:0x）

> 这份文件只登记**需要外部决策或尚未开工**的事项。已完成的实现证据在
> `harness/evidence/F-0xx.md`，状态在 `feature_list.json`。
> 原则：能由实现自行判断的，不进本表；进本表的一律**不得由代码单方面「解决」**。

## A. 必须业务/技术会签才能继续（阻塞中）

| # | 事项 | 现状 | 卡住什么 | 依据 |
|---|---|---|---|---|
| A1 | 同桶移库动作（灰区→清货） | **已落地（2026-12-02，F-096）**：新增 `LOCATION_MOVE` 复合 op + `LOCATION_MOVE_OUT/IN` 半笔；只搬无占用实物、只换库位；`TRANSFER_IN` 保持专指发运在途 | 该会签项已闭环；残留是"带预留的实物能否换库位"仍按拒绝处理 | `harness/evidence/F-074.md` |
| A2 | RELEASE 的触发点是否只限「撤销出库通知单」 | 已实现（`removeNoticeH` 前释放 `bin_sta='N'` 行） | 若还有其他删单路径，占用会漏减 | `harness/evidence/F-063.md` |
| A3 | `TRANSFER_REVERT` 是否要做 | **已签（技术口径，2026-12-04）**：本阶段**不做**，需要时走人工冲正单（一笔冲销），归 M3+；不采用「反向两笔」账本口径 | 已闭环；不再阻塞账本与门禁 | 实施方案 §6.5 |
| A4 | 渠道映射初版导入阈值（≥95% / UNMAPPED ≤10%） | 门禁工具已就绪；dev 表已于 2026-12-02 建好（F-093）但**规则集 0 行**，四条覆盖率判据无分母 | 需要业务回收并导入规则集（`harness/plans/M2-outbound-01-channel-mapping-rulesheet.md`），否则轴四渠道判定只能吃 `UNKNOWN` | `harness/evidence/F-048.md`、`F-093.md` |
| A5 | `wm_om_notice_h.channel_code`、`md_goods.unit_cost_ref` 缺列 | 共享表，本仓不 ALTER | 上游渠道轨、货值口径 | `harness/plans/M2-data-source-remediation-tracking.md` |
| A6 | `md_om_sta_whitelist` 的 4 个业务问题 | **已签（技术口径，2026-12-04）：采纳方案 A** —— `复核完成` 允许 `DEDUCT`，其余未知/未列状态**默认拒绝**；表已建、常量兜底已改为读表 | 白名单行集仍需业务按方案 A 补录确认（「复核完成≡出库确认完成」这条暂按等价处理），另 3 问不影响本阶段行为 | `harness/plans/M2-om-sta-whitelist-draft.md` §5 |
| A7 | TBD-1/TBD-3/TBD-4 退出证据 | 未采集 | M2 冻结前置 | 实施方案 §5 |
| A8 | 7 天影子观察满窗 | 当前 2/7（2026-11-30、12-01） | 需等到 2026-12-06 之后 | `harness/evidence/F-061.md` |
| A9 | 对账 2 的 `chl_shl` 口径与冻结粒度 | **已按推荐口径收严（2026-12-02，F-095）**：单位换算不一致只出人工修复单 + 摘要告警，**不再冻结整仓**；数量漂移 / 在途漂移 / 守恒违规仍整仓冻结。`chl_shl` 真实含义仍待生产样本 | 误冻风险已消除；是否进一步收紧到储位/批次粒度，等生产样本确认 `chl_shl` 含义后再定 | `harness/evidence/F-095.md` |

> **签署记录（技术口径）**：2026-12-04，由项目负责人拍板确认 A3（本阶段不做 `TRANSFER_REVERT`，走人工冲正单，归 M3+）
> 与 A6（采纳方案 A：`复核完成` 允许 `DEDUCT`，其余未知默认拒绝）。两项均为仓内可执行的决定，签后即按上表执行；
> 需要业务补录的只剩 A4 规则集、A5 两列与 A6 白名单行集（不影响本阶段行为）。

## B. 明文未放行（实现已完成但不得开）

| # | 事项 | 现状 |
|---|---|---|
| B1 | M3 逐动作 `execution_mode` 切 `live` | 现在是**两把锁**：`s1.m3.write-enabled`（总闸，默认 false）+ `s1.m3.enabled-actions`（动作白名单，默认空，F-097）。两把都开才 live；首个候选动作 `OUTSOURCE_CALL` 的评审卡见 `harness/plans/s1-m3-action-review-outsource-call.md`（F-098），卡里 5 个问题答完才谈放行 |
| B2 | `agent_s1_capability_switches` 的 live 约束 | 数据库层 `CHECK (execution_mode <> 'live' OR maturity_stage = 'ready')` 已生效并有真库测试（F-071）。**Java 侧仍不读 `execution_mode`**（跨库），Python 侧的读取+策略闸已实现但**刻意未接线**（`app/s1/exec_grant_service.py`，F-099）；放行仍取决于 B1 |

## C. 尚未开工

| # | 事项 | 备注 |
|---|---|---|
| C1 | 前端 M3 执行态（审核台 / 执行台 / 恢复台） | **部分完成**：只读执行台（F-076）、步骤与守卫抽屉（F-078）、动作级权限映射（F-079）已落地；真正的「审核台／执行态」仍缺数据源（`s1_check_queue` 未建），且前端栈规则要求浏览器 e2e 证据，否则只能记 `runtime_unverified` |
| C2 | j6 `LOW_TRUST_CREATE_CHECK`、`LOW_TRUST_TEMP_LOCK` | 依赖 M2 冻结账本，且抽取检任务需要 `s1_check_queue`（不存在）；温度等级/阈值口径未定 |
| C3 | j7 `TASK_REASSIGN`、`WAVE_DEFER`、`GRAY_SPECIAL_RELEASE` | 前两者需业务表口径（j7 mapper 里 `wave_no`/`wave_seq` **0 命中**）；`GRAY_SPECIAL_RELEASE` 明文禁自动/兜底，只允许人工，前端口径见 F-079 的 `MANUAL_ONLY_ACTIONS` |
| C4 | 底座 B（`GatewayPolicyProvider` 切换） | 文档明写「独立立项」，本仓只有 `YamlPolicyProvider` 的说法**不成立**——全仓 0 命中 |
| C5 | 底座 C（平台 ASN 三段 P90/P95）、工位硬心跳 TBD-2、物理急停旁路、Supervisor-Worker 编排、被动问数复用快照 | 文档明确不在当前路线 |

## D. 本仓已具备、但相关方需要知道的能力

- **动作端点模板**（7 个已落地，均默认 dry_run、票据+幂等+范围三件套）：
  `POST /outbound/s1/outsource-dispatch`（j7）、`POST /stock/s1/ttl-release`、
  `POST /stock/s1/ttl-promo-lock`、`POST /stock/s1/ttl-restore`、
  `POST /msgmw/s1/customer-notice`、`POST /msgmw/s1/owner-clearance-notice`、
  `POST /stock/s1/gray-clearance-transfer`（F-074，阻塞见 A1）。
- **门禁**：`./init.sh --quick`（含 S1 配置绑定校验）、`./init.sh --java-test`
  （**66 个测试类 641 tests**）、`./init.sh --s1-gates`（配置/渠道/影子三闸 + 写端点护栏 + advice 覆盖）、
  `harness/tools/` 下的 `s1_config_parity.py`、`shadow_coverage.py`、`channel_mapping_gate.py`、
  `s1_write_guard.py`、`s1_advice_coverage.py`；Python 侧 `tests/test_s1_kpi_conformance.py`
  把设计文档 §4.3 的 12 项 KPI（键名/顺序/目标值/方向）钉死在代码常量上（F-100）。
- **M3 放行语义**：总闸 + 动作白名单缺一仍是 dry_run；签发一份可执行票据还必须过
  「动作已登记 live」与「策略哈希未漂移」两道判定（`S1ExecGrantService`，未接线）。
- **前端只读面**：`/s1/execution` 执行台（F-076）、步骤与守卫抽屉（F-078，接
  `GET /agent/s1/executions/{id}/steps|guard`）、`use-s1-permission.ts` 动作级权限
  （F-079，13 个动作 + `GRAY_SPECIAL_RELEASE` 人工专用）。
- **账本口径**：`qty` 恒为正，方向由 `S1LedgerOp` 决定；增量 `PUTAWAY/RESERVE_HIGH/
  RESERVE_MID/TTL_LOCK/LOCK`，减量 `RESERVE_RELEASE/TTL_RESTORE/UNLOCK/ALLOCATE/
  TRANSFER_OUT/DEDUCT`；冻结闸只在 `S1LedgerService.post` 一处。
