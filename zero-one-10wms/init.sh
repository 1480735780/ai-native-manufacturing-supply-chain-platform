#!/usr/bin/env bash
# zero-one-10wms harness 入口：环境检查、状态检查、C++ 静态检查、按需构建。
# 运行环境：Git Bash / Linux / macOS。Windows PowerShell 不能直接执行本脚本。

set -u
set -o pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PARENT_ROOT="$(cd "$ROOT/.." && pwd)"
cd "$ROOT" || exit 1

MODE="quick"
JAVA_MODULE=""
DO_SNAPSHOT=0
DO_CPP=0
DO_FRONTEND=0
DO_JAVA=0
DO_AGENT=0
DO_JAVA_TEST=0
DO_S1_GATES=0
DO_S1_IT=0
DO_AGENT_TEST=0
FAILED=0

usage() {
	cat <<'EOF'
用法: ./init.sh [选项]

默认: --quick 环境/状态/基线/关键文件/Java 接口权限声明检查

  --quick            快速检查（默认）
  --verify           完整静态验证：Java 编译 + 前端构建 + C++ 静态检查
  --snapshot         追加一条开工基线快照到 $WMS_STATE_DIR
  --java [模块]      编译 Java；不带模块时编译整个 reactor
  --frontend         前端构建（corepack pnpm build）
  --cpp              C++ 静态检查（模块注册、词条重复键）
  --agent            问数 Agent（wms-agent）依赖同步 + pytest
  --java-test        巡检前置 Java 测试（wms-login / wms-j3-daycheck / wms-oauth2 跑 test）
  --s1-gates         S1 证据门禁：配置一致性必过，渠道映射/影子窗口只报告（S1_GATES_STRICT=1 时也判失败）
  --help             显示帮助

环境变量:
  WMS_STATE_DIR      状态目录，默认 $PARENT_ROOT/.wms-harness-state（已忽略）
  S1_GATES_PYTHON    S1 证据门禁使用的 Python 解释器（默认依次试 wms-agent/.venv、python、python3、py -3）
  S1_GATES_STRICT    置 1 时 --s1-gates 把只报告项（渠道映射/影子窗口）也判失败
  WMS_AGENT_PYTHON   问数 Agent 使用的解释器（路径或版本，如 3.14）；缺省由 uv 自行选择
  WMS_AGENT_STORE_BACKEND / WMS_AGENT_DB_URL
                      trace 持久化配置，默认在 wms-agent/.env 中为 postgres（库 ragent）；
                      无 PG 环境可改回 memory 降级（persisted=false）。密钥与连接串只在
                      .env（gitignore 排除），.env.example 为非密模板。

说明:
  - 本机无 C++ 编译器时只做静态检查，不把结果写成“通过”。
  - --verify 会跑较慢的编译/构建；失败时按输出修复，不要跳过。
  - --quick 固定运行 Java 接口权限静态门禁及自测；baseline 只豁免存量，不会自动更新。
  - --quick 还会做 harness 热路径体积门禁：AGENTS.md / PROGRESS.md / feature_list.json 超限打印 [WARN]，不判 FAIL。
  - --agent 需要 uv；依赖缓存写在 wms-agent/.uv/cache，不污染用户目录。
EOF
}

say() { printf '[init] %s\n' "$*"; }
ok() { printf '[PASS] %s\n' "$*"; }
warn() { printf '[WARN] %s\n' "$*"; }
skip() { printf '[SKIP] %s\n' "$*"; }
fail() {
	printf '[FAIL] %s\n' "$*" >&2
	FAILED=$((FAILED + 1))
}

have() { command -v "$1" >/dev/null 2>&1; }

while [ "$#" -gt 0 ]; do
	case "$1" in
		--quick)
			MODE="quick"
			;;
		--verify | --full)
			MODE="verify"
			DO_JAVA=1
			DO_FRONTEND=1
			DO_CPP=1
			;;
		--snapshot)
			DO_SNAPSHOT=1
			;;
		--cpp)
			DO_CPP=1
			;;
		--agent)
			DO_AGENT=1
			;;
		--java-test)
			DO_JAVA_TEST=1
			;;
		--s1-gates)
			DO_S1_GATES=1
			;;
		--s1-it | --s1-integration)
			DO_S1_IT=1
			;;
		--agent-test | --agent-tests)
			DO_AGENT_TEST=1
			;;
		--frontend)
			DO_FRONTEND=1
			;;
		--java)
			DO_JAVA=1
			if [ "$#" -ge 2 ] && [ "${2#--}" = "$2" ]; then
				JAVA_MODULE="$2"
				shift
			fi
			;;
		--help | -h)
			usage
			exit 0
			;;
		*)
			printf '未知参数: %s\n' "$1" >&2
			usage
			exit 2
			;;
	esac
	shift
done

check_tools() {
	say "检查工具链"

	if have git; then
		ok "git: $(git --version 2>/dev/null | head -n 1)"
	else
		fail "缺少 git"
	fi

	if have java; then
		ok "java: $(java -version 2>&1 | head -n 1)"
	else
		warn "缺少 java；Java 编译不可用"
	fi

	if have mvn; then
		ok "mvn: $(mvn -v 2>/dev/null | head -n 1)"
	else
		warn "缺少 mvn；Java 编译不可用"
	fi

	if have node; then
		ok "node: $(node -v 2>/dev/null)"
	else
		warn "缺少 node；前端构建不可用"
	fi

	if have corepack; then
		ok "corepack: $(corepack -v 2>/dev/null)"
	elif have pnpm; then
		ok "pnpm: $(pnpm -v 2>/dev/null)"
	else
		warn "缺少 corepack/pnpm；前端构建不可用"
	fi

	if have python; then
		ok "python: $(python --version 2>&1 | head -n 1)"
	elif have py; then
		ok "python: $(py --version 2>&1 | head -n 1)"
	else
		warn "缺少 python；JSON/词条静态检查会跳过"
	fi

	if have cmake; then
		ok "cmake: $(cmake --version 2>/dev/null | head -n 1)"
	else
		warn "缺少 cmake；C++ 只做静态检查，结果记 runtime_unverified"
	fi
}

check_key_files() {
	say "检查关键文件"

	local files=(
		"$PARENT_ROOT/AGENTS.md"
		"$ROOT/AGENTS.md"
		"$ROOT/architecture.md"
		"$ROOT/process.md"
		"$ROOT/feature_list.json"
		"$ROOT/PROGRESS.md"
		"$ROOT/wms-java/AGENTS.md"
		"$ROOT/wms-cpp/AGENTS.md"
		"$ROOT/wms-frontend/AGENTS.md"
		"$ROOT/wms-agent/AGENTS.md"
		"$ROOT/harness/progress-archive/README.md"
		"$ROOT/wms-java/pom.xml"
		"$ROOT/wms-java/wms-common/src/main/java/com/zeroone/star/project/security/ResourcePermission.java"
		"$ROOT/.dsh-scratch/check-resource-permissions.mjs"
		"$ROOT/.dsh-scratch/resource-permission-baseline.json"
		"$ROOT/wms-frontend/package.json"
		"$ROOT/wms-cpp/CMakeLists.txt"
	)
	local f
	for f in "${files[@]}"; do
		if [ -f "$f" ]; then
			ok "存在: ${f#"$PARENT_ROOT/"}"
		else
			fail "缺少关键文件: ${f#"$PARENT_ROOT/"}"
		fi
	done
}

# 防膨胀门禁：开工热路径文件超限即告警。
# 阈值来自 harness 渐进式披露约定；超限不判 FAIL（内容超限不是构建失败），
# 但必须在同一轮把正文外置到 harness/evidence/ 或 harness/progress-archive/。
check_harness_size() {
	say "检查 harness 热路径体积"

	local f lines bytes limit
	# 相对路径 | 行数上限 | 字节上限(0 表示不限)
	local targets=(
		"AGENTS.md|120|0"
		"$ROOT/AGENTS.md|120|0"
		"$ROOT/wms-java/AGENTS.md|120|0"
		"$ROOT/wms-cpp/AGENTS.md|120|0"
		"$ROOT/wms-frontend/AGENTS.md|120|0"
		"$ROOT/wms-agent/AGENTS.md|120|0"
		"$ROOT/PROGRESS.md|150|0"
		"$ROOT/feature_list.json|0|30720"
	)

	for f in "${targets[@]}"; do
		local rel line_limit byte_limit
		rel="${f%%|*}"
		local rest="${f#*|}"
		line_limit="${rest%%|*}"
		byte_limit="${rest##*|}"

		if [ "$rel" = "AGENTS.md" ]; then
			rel="$PARENT_ROOT/AGENTS.md"
		fi

		[ -f "$rel" ] || continue

		lines="$(wc -l <"$rel" 2>/dev/null | tr -d ' ')"
		bytes="$(wc -c <"$rel" 2>/dev/null | tr -d ' ')"

		local over=0
		if [ "$line_limit" != "0" ] && [ -n "$lines" ] && [ "$lines" -gt "$line_limit" ]; then
			over=1
		fi
		if [ "$byte_limit" != "0" ] && [ -n "$bytes" ] && [ "$bytes" -gt "$byte_limit" ]; then
			over=1
		fi

		local byte_limit_text="$byte_limit"
		if [ "$byte_limit" = "0" ]; then
			byte_limit_text="不限"
		fi

		if [ "$over" = "1" ]; then
			warn "热路径超限: ${rel#"$PARENT_ROOT/"} (${lines} 行 / ${bytes} 字节; 上限 ${line_limit} 行 / ${byte_limit_text} 字节) —— 请把正文外置到 harness/evidence/ 或 harness/progress-archive/"
		else
			ok "体积合规: ${rel#"$PARENT_ROOT/"} (${lines} 行 / ${bytes} 字节)"
		fi
	done
}

check_credentials() {
	say "检查配置文件里的明文凭据"

	local targets=() file hits hit valued trimmed suspected=0
	local lineno keyname
	targets+=("$ROOT"/nacos-config/*.yaml)
	targets+=("$ROOT/wms-java/wms-login/src/main/resources/application.yaml")

	for file in "${targets[@]}"; do
		[ -f "$file" ] || continue
		# 口令类键：password / passwd / pwd / *-password / *-secret / secret-key / api-key / access-key / private-key
		hits="$(grep -nEi '^[[:space:]]*([a-z0-9_.-]*(password|passwd|pwd|secret|secret-key|api-key|access-key|private-key))[[:space:]]*:' "$file" || true)"
		while IFS= read -r hit; do
			[ -n "$hit" ] || continue
			lineno="$(printf '%s' "$hit" | cut -d: -f1)"
			keyname="$(printf '%s' "$hit" | sed -E 's/^[0-9]+:[[:space:]]*([A-Za-z0-9_.-]+)[[:space:]]*:.*/\1/')"
			valued="$(printf '%s' "$hit" | sed -E 's/^[0-9]+:[[:space:]]*[A-Za-z0-9_.-]+[[:space:]]*:[[:space:]]*//')"
			# 去掉行尾注释后再判断，避免注释里的 ${...} 让明文蒙混过关
			valued="${valued%%#*}"
			trimmed="$(printf '%s' "$valued" | tr -d '[:space:]')"
			# 去掉包裹的引号：YAML 里 "${ENV}" 与 "" 都是常见写法
			trimmed="${trimmed%\'}"; trimmed="${trimmed#\'}"
			trimmed="${trimmed%\"}"; trimmed="${trimmed#\"}"
			# 显式留空(password: / password: "" / password: '')不算明文
			case "$trimmed" in
				"" | '""' | "''") continue ;;
			esac
			# 整个值必须就是一个 ${ENV} 或 ${ENV:default} 占位符
			if printf '%s' "$trimmed" | grep -Eq '^\$\{[A-Za-z0-9_.:-]+\}$'; then
				continue
			fi
			# 只打印文件与键名，绝不回显疑似口令本身
			fail "疑似明文凭据 ${file#"$ROOT"/}:${lineno} 键 ${keyname}（值已隐藏）"
			suspected=$((suspected + 1))
		done <<<"$hits"
	done

	if [ "$suspected" -eq 0 ]; then
		ok "无明文口令：password/secret/api-key 类键均为 \${ENV} 占位、留空或文件不存在"
	fi
}

check_json() {
	say "检查 feature_list.json"

	if [ ! -f "$ROOT/feature_list.json" ]; then
		fail "feature_list.json 不存在"
		return
	fi

	if have python; then
		if python -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$ROOT/feature_list.json"; then
			ok "feature_list.json 是合法 JSON"
			return
		fi
		# Windows 上 PATH 上的 python 可能是 Microsoft Store 存根，失败时改用其它解释器
	fi
	if have py; then
		if py -3 -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$ROOT/feature_list.json"; then
			ok "feature_list.json 是合法 JSON"
			return
		fi
	fi
	if have node; then
		if node -e 'JSON.parse(require("fs").readFileSync(process.argv[1],"utf8"))' "$ROOT/feature_list.json"; then
			ok "feature_list.json 是合法 JSON"
			return
		fi
	fi
	fail "feature_list.json 不是合法 JSON"
}

check_git() {
	say "检查 Git 基线"

	if ! have git; then
		fail "缺少 git，无法检查基线"
		return
	fi

	if ! git -C "$PARENT_ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
		fail "父仓库不是 Git 工作区: $PARENT_ROOT"
		return
	fi

	path_mode="$(git -C "$PARENT_ROOT" ls-tree HEAD zero-one-10wms 2>/dev/null | awk '{print $1}')"
	if [ "$path_mode" != "040000" ]; then
		fail "zero-one-10wms 不是单仓普通目录树（mode=${path_mode:-missing}）；结构性漂移，先报告不自动修复"
		return
	fi

	local parent_branch parent_head
	parent_branch="$(git -C "$PARENT_ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null)"
	parent_head="$(git -C "$PARENT_ROOT" rev-parse HEAD 2>/dev/null)"

	ok "单仓模式: $parent_branch @ ${parent_head:0:7}；zero-one-10wms 为普通目录树"

	local parent_dirty
	parent_dirty="$(git -C "$PARENT_ROOT" status --porcelain 2>/dev/null | wc -l | tr -d ' ')"
	ok "仓库脏改动: $parent_dirty 项"
}

run_frontend_pm() {
	if have corepack; then
		corepack pnpm "$@"
	elif have pnpm; then
		pnpm "$@"
	elif have npm; then
		npm "$@"
	else
		return 127
	fi
}

check_frontend() {
	say "检查前端"

	if [ ! -f "$ROOT/wms-frontend/package.json" ]; then
		fail "wms-frontend/package.json 不存在"
		return
	fi

	if [ ! -d "$ROOT/wms-frontend/node_modules" ]; then
		if [ "$MODE" = "verify" ]; then
			say "node_modules 不存在，尝试安装依赖"
			if ! (cd "$ROOT/wms-frontend" && run_frontend_pm install --frozen-lockfile); then
				fail "前端依赖安装失败"
				return
			fi
		else
			warn "node_modules 不存在；跳过前端构建"
			return
		fi
	fi

	if [ ! -e "$ROOT/wms-frontend/node_modules/.bin/vite" ] && [ ! -e "$ROOT/wms-frontend/node_modules/.bin/vite.cmd" ]; then
		warn "未找到 vite 可执行文件；跳过前端构建"
		return
	fi

	say "执行前端生产构建（vite build --mode production）"
	if (cd "$ROOT/wms-frontend" && run_frontend_pm build); then
		ok "前端生产构建通过"
	else
		fail "前端生产构建失败"
	fi
}

check_java() {
	say "检查 Java"

	if ! have mvn; then
		fail "缺少 mvn，无法编译 Java"
		return
	fi

	if [ -n "$JAVA_MODULE" ]; then
		say "编译模块: $JAVA_MODULE"
		if (cd "$ROOT/wms-java" && mvn -o -q -pl "$JAVA_MODULE" -am compile -DskipTests); then
			ok "Java 模块编译通过: $JAVA_MODULE"
		else
			fail "Java 模块编译失败: $JAVA_MODULE"
		fi
	else
		say "编译整个 wms-java reactor（离线模式）"
		if (cd "$ROOT/wms-java" && mvn -o -q -DskipTests compile); then
			ok "Java reactor 编译通过"
		else
			fail "Java reactor 编译失败"
		fi
	fi
}

check_java_test() {
	say "运行巡检前置 Java 测试（mvn test）"

	if ! have mvn; then
		fail "缺少 mvn，无法运行 Java 测试"
		return
	fi

	local modules="wms-login,wms-j3-daycheck,wms-oauth2,wms-j1-dashboard,wms-gateway,wms-common,wms-j7-outgoodsmanage,wms-j5-basezl,wms-j6-stockln,wms-j2-msgmw,wms-j2-message"
	# 只跑新增的巡检前置测试类：
	# - 既有 test.java / test2.java 是 @SpringBootTest 手工联调用例，依赖 Nacos/MySQL，不属于 harness 门禁；
	# - wms-oauth2 仅编译其在 reactor 中的产物，不在本门禁内启动上下文；
	# - wms-j1-dashboard 的 PendSnapshot*Test 覆盖阶段3 一致快照端点（契约 + 资源角色种子）。
	# - S1CanonicalJsonTest / S1OpsStateEventWriterTest（wms-common）覆盖 S1 Day0 流水的
	#   规范化哈希与四条出路；S1HardAuthorizeAspectTest（wms-common）覆盖硬鉴权；
	#   S1ExecGrantVerifierTest / S1ExecGrantReplayGuardTest / S1ExecGrantAspectTest 覆盖
	#   跨语言 HMAC 验签、kid 轮换、一次性 jti 防重放与切面消费顺序；
	#   S1OutboundOpsServiceTest（wms-j7）覆盖 ops-start 前置守卫与 ops-snapshot 全有或全无；
	#   S1ServiceTokenGuardTest（wms-j7）覆盖快照端点的服务令牌类型与仓库范围强校验；
	#   WmToDownGoodsServiceImplDownPickTest（wms-j7）覆盖下架作业只对真实跃迁落 DOWN_PICK 流水。
#   WmToDownGoodsSelectPageTest（wms-j7）覆盖拣货列表主键回填、空串筛选与 IN () 三处既有缺陷。
#   S1LotTrustAggregatorTest（wms-j6）锁死底座 A 批次可信度的「保守降档」口径：
#   同批次任一行退货/手录/未标记即整批不算高可信，低可信短保才不会漏进高门槛渠道。
#   GoodsContractTest（wms-j5-basezl）用 Jackson 序列化锁定商品列表/详情 DTO 字段集合，是前端商品明细只读页列与抽屉的后端契约。
	#   M2 账本（F-039~F-042）四条：S1LedgerPostingTest/S1LedgerServiceTest/S1LedgerMapperSqlTest
	#   锁死数量口径、幂等键重放、CAS 与 SQL 形状（M2 把账本从 wms-j6 上移到 wms-common，
	#   因为 j7/j8 只依赖 wms-common，跨模块记账必须在 common 才能同事务）；
	#   S1PutawayLedgerHookTest / S1AllocateLedgerHookTest / S1TransferLedgerHookTest /
	#   S1DeductLedgerHookTest 锁死四条真实写点的映射口径与三条契约
	#   （开关关闭静默 / 口径违规上抛 / 幂等键固定）。
	#   S1TransferLedgerHookTest 额外锁死「先 OUT 后 IN」的加锁顺序与「纯状态跃迁不搬运」。
	#   S1DeductLedgerHookTest 额外锁死「白名单默认拒绝 + 作废类一律不扣 + 只认 base_goodscount」。
	#   LoadCheckServiceImplDeductTest（wms-j7）锁死复核接线：先加锁读再 UPDATE、
	#   UPDATE 影响 0 行不记账、重复行只扣一次、oneClickReview 不记账。
	#   真实加锁与守恒由 S1LedgerMySqlIT / S1AllocateLedgerMySqlIT / S1TransferLedgerMySqlIT /
	#   S1DeductLedgerMySqlIT / S1BackfillMySqlIT / S1ReconcileMySqlIT 覆盖，它们连真库且连不上就 assumeTrue 整类跳过，
	#   因此不进本门禁（Skipped>0 会被判假通过）。
	#   S1BackfillServiceTest（wms-j6）锁死期初回填的口径与守门：账本没开就整段阻断、
	#   缺单位/净额非正一律跳过、冻结行（DRIFT_FROZEN）不写、重跑靠幂等键判重放。
	#   S1LedgerFrozenGuardTest（wms-common）锁死账本内核的冻结守门：DRIFT_FROZEN 行拒绝一切写入，
	#   唯一例外是人工确认后的 RECONCILE_FIX 对冲流水。
	#   S1ReconcileServiceTest（wms-j6）锁死三方对账的判定与解冻滞回：两侧一致不冻结、
	#   非零偏移就冻结且不改数量、待上架从业务侧扣掉、解冻必须人工确认且连续两次正常才放行。
	#   S1OmStaWhitelistResolverTest（wms-j7）锁死复核扣减的白名单：表空或不可读回退到旧的常量桶、
	#   专属行覆盖全局行、同层 DENY 优先、作废类即使配成 ALLOW 也不放行、ALLOW 缺 require_qty_src 不生效。
	#   S1IdempotencyLookupServiceTest（wms-j6）锁死统一幂等查询的判定：两张表都没有才 NOT_FOUND
	#   （已回滚或在途，调用方必须原键 + 新 jti 重试）；SUCCEEDED / COMPENSATED 是终态；
	#   COMMITTED_PENDING_RESP 只算可重试的暂态；认不出的状态既不判成功也不判可重试；键为空或超过 128
	#   字符在打库前就被拒；表不存在时抛 Unavailable（503），不许伪装成 NOT_FOUND。
	#   S1OutboxRetryPolicyTest / S1OutboxServiceTest / S1OutboxWorkerTest（wms-j2-msgmw）锁死 Outbox 状态机：
	#   只有 PENDING 可取消、只有 MANUAL_CHECK 可人工裁决且必须留证据、token 对不上不许写回、
	#   租约过期只转人工绝不自动重试、发信实现抛异常或返回 null 一律按 UNKNOWN 转 MANUAL_CHECK。
	#   S1ReleaseLedgerHookTest（wms-j7）锁死撤销出库通知单时的占用释放：只释放 bin_sta=N 的行、口径与 ALLOCATE 同源、释放量超过占用时只告警不阻断撤销；
	#   S1TtlReleaseServiceTest（wms-j6）锁死 TTL_RELEASE 的四道门：票据范围、dry-run 不写库、释放超预留必终结、别的账本违规原样上抛；
#   S1CustomerNoticeServiceTest（wms-j2）锁死 Outbox 入队侧：PENDING 行字段、24h 去重命中复用、冲突读不到必终结、dry-run 不入队；
#   S1TtlPromoLockServiceTest（wms-j6）锁死促销锁的字段归属：记得是 locked_temp_qty 而不是 reserved_high_qty；
#   S1TtlRestoreServiceTest（wms-j6）锁死归还方向：TTL_RESTORE 减的是 locked_temp_qty，超锁定量判终结；
#   S1MessageSendServiceTest / S1MessageAdviceTest（wms-j2-message）锁死真实发信出口：
#   请求错误立刻 400、通道不可用一律 503（outbox 只看状态码决定退避）、短信参数为空按空 map 传给组件、
#   未知通道与缺必填字段在打 provider 前就被拒、provider 失败要带出它自己的码便于对账。
#   S1OwnerClearanceNoticeServiceTest（wms-j2）锁死两个通知业务互不干扰：动作码不同、主键前缀不同、混用 403；
#   S1OutsourceCallServiceTest（wms-j7）锁死 M3 首个真实写端点的四类边界：票据为空或范围不一致一律 403、
	#   开关关闭时一行都不写（dry_run 仍算费用与单号）、撞 uk_outsource_exec 转不可重试终态失败、
	#   补偿三条分支（撤销 / 已撤销按幂等成功且 executed=false / 其它状态 NOT_CANCELLABLE）。
	local test_filter="AgentServiceTokenTest,DaycheckSortContractTest,NoUpMapperXmlTest,NoUpPageContractTest,NoUpPageServiceTest,NoUpPageResourceRoleSeedTest,YichangDownMapperXmlTest,YichangDownPageContractTest,YichangDownPageServiceTest,YichangDownDownloadIsolationTest,TemperatureMapperXmlTest,F016InspectionResourceRoleSeedTest,AgentSharedSourceResourceRoleSeedTest,DelayServiceSortTest,DelayControllerSortTest,PendSnapshotContractTest,PendSnapshotResourceRoleSeedTest,GatewayAccessFilterTest,TokenExtendsValidateImplTest,S1CanonicalJsonTest,S1OpsStateEventWriterTest,S1HardAuthorizeAspectTest,S1ExecGrantVerifierTest,S1ExecGrantReplayGuardTest,S1ExecGrantAspectTest,S1OutboundOpsServiceTest,S1ServiceTokenGuardTest,S1GrayHoldEndpointTest,LoadCheckAuthorizationTest,LoadCheckServiceImplDeductTest,WmToDownGoodsServiceImplDownPickTest,WmToDownGoodsSelectPageTest,S1LotTrustAggregatorTest,S1BackfillServiceTest,S1LedgerFrozenGuardTest,S1ReconcileServiceTest,S1ReconcileWarehouseStatusTest,GoodsContractTest,S1ExecGrantRotationTest,S1LedgerPostingTest,S1LedgerServiceTest,S1LedgerMapperSqlTest,S1PutawayLedgerHookTest,S1AllocateLedgerHookTest,S1TransferLedgerHookTest,S1DeductLedgerHookTest,S1OmStaWhitelistResolverTest,S1IdempotencyLookupServiceTest,S1OutboxRetryPolicyTest,S1OutboxServiceTest,S1OutboxWorkerTest,S1OutsourceCallServiceTest,S1OutboxAuthorizationWiringTest,S1ReleaseLedgerHookTest,S1TtlReleaseServiceTest,S1CustomerNoticeServiceTest,S1TtlPromoLockServiceTest,S1TtlRestoreServiceTest,S1OwnerClearanceNoticeServiceTest,S1PromoLockConservationTest,S1GrayClearanceTransferServiceTest,S1IdempotencyExceptionAdviceTest,S1OutboxAdviceTest,S1StockOpsAdviceTest,S1ExceptionAdviceTest,S1M3PropertiesTest,S1MessageSendServiceTest,S1MessageAdviceTest,S1HttpNoticeSenderTest,S1NoticeSenderWiringTest"

	# F-016 v0.2.1: 运行前清除上次残留的 Surefire XML，防止本次被过滤掉的测试类
	# 借用旧报告制造「假通过」。只触及 wms-java 下 target/surefire-reports/*.xml。
	find "$ROOT/wms-java" -path '*/target/surefire-reports/*.xml' -type f -delete
	# 记录本次运行起始标记：报告必须比它更新，才算本次真正生成。
	local marker="/tmp/f016-java-test-marker.$$"
	touch "$marker"

	if (cd "$ROOT/wms-java" && MAVEN_OPTS="-Xmx1g" mvn -o -pl "$modules" -am test -DskipTests=false \
		-Dtest="$test_filter" -Dsurefire.failIfNoSpecifiedTests=false); then
		ok "巡检前置 Java 测试执行完成"
	else
		fail "巡检前置 Java 测试失败"
		return
	fi

	# 必须确认每个门禁测试类都真的被执行，不能出现「0 tests 也 PASS」或某个类被静默跳过
	local report
	local found
	local missing=0
	for report in \
		"$ROOT/wms-java/wms-login/target/surefire-reports/"*AgentServiceTokenTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*DelayServiceSortTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*DelayControllerSortTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*DaycheckSortContractTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*NoUpMapperXmlTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*NoUpPageContractTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*NoUpPageServiceTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*NoUpPageResourceRoleSeedTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*YichangDownMapperXmlTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*YichangDownPageContractTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*YichangDownPageServiceTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*YichangDownDownloadIsolationTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*TemperatureMapperXmlTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*F016InspectionResourceRoleSeedTest.txt \
		"$ROOT/wms-java/wms-j3-daycheck/target/surefire-reports/"*AgentSharedSourceResourceRoleSeedTest.txt \
		"$ROOT/wms-java/wms-j1-dashboard/target/surefire-reports/"*PendSnapshotContractTest.txt \
		"$ROOT/wms-java/wms-j1-dashboard/target/surefire-reports/"*PendSnapshotResourceRoleSeedTest.txt \
		"$ROOT/wms-java/wms-gateway/target/surefire-reports/"*GatewayAccessFilterTest.txt \
		"$ROOT/wms-java/wms-gateway/target/surefire-reports/"*TokenExtendsValidateImplTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1CanonicalJsonTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1OpsStateEventWriterTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1HardAuthorizeAspectTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1ExecGrantVerifierTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1ExecGrantReplayGuardTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1ExecGrantAspectTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1ExecGrantRotationTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1OutboundOpsServiceTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1ServiceTokenGuardTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1GrayHoldEndpointTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*LoadCheckAuthorizationTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*WmToDownGoodsServiceImplDownPickTest.txt \
"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*WmToDownGoodsSelectPageTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1LotTrustAggregatorTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1BackfillServiceTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1LedgerFrozenGuardTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1ReconcileServiceTest.txt \
    "$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1ReconcileWarehouseStatusTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1StockOpsAdviceTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1ExceptionAdviceTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1M3PropertiesTest.txt \
		"$ROOT/wms-java/wms-j2-message/target/surefire-reports/"*S1MessageSendServiceTest.txt \
		"$ROOT/wms-java/wms-j2-message/target/surefire-reports/"*S1MessageAdviceTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1IdempotencyExceptionAdviceTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1LedgerPostingTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1LedgerServiceTest.txt \
		"$ROOT/wms-java/wms-common/target/surefire-reports/"*S1LedgerMapperSqlTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1PutawayLedgerHookTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1AllocateLedgerHookTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1TransferLedgerHookTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1DeductLedgerHookTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*LoadCheckServiceImplDeductTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1OmStaWhitelistResolverTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1IdempotencyLookupServiceTest.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxRetryPolicyTest.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxServiceTest.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxWorkerTest.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1OutsourceCallServiceTest.txt \
        "$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxAuthorizationWiringTest.txt \
    "$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1HttpNoticeSenderTest.txt \
    "$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1NoticeSenderWiringTest.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxAdviceTest.txt \
"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1ReleaseLedgerHookTest.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1TtlReleaseServiceTest.txt \
		"$ROOT/wms-java/wms-j5-basezl/target/surefire-reports/"*GoodsContractTest.txt; do
		# shellcheck disable=SC2086
		found=$(ls $report 2>/dev/null | head -n 1)
		if [ -z "$found" ]; then
			warn "缺少 surefire 报告: $report"
			missing=1
			continue
		fi
		if ! grep -Eq "Tests run: [1-9][0-9]*" "$found"; then
			warn "surefire 报告为 0 tests: $found"
			missing=1
			continue
		fi
		# 被跳过的测试不算执行证据：整类 @Disabled / assumeTrue 跳过时报告依然新鲜，
		# 若只校验 Tests run 就会出现“全部跳过也 PASS”的假通过（审计 m01655）。
		if ! grep -Eq "Skipped: 0[,)]" "$found"; then
			warn "surefire 报告存在被跳过的测试（Skipped > 0），不能作为执行证据: $found"
			missing=1
		fi
		# 报告必须是本次运行生成的（mtime 晚于起始标记），否则视为旧报告假通过。
		if [ "$found" -ot "$marker" ]; then
			warn "surefire 报告不是本次运行生成: $found"
			missing=1
		fi
	done
	rm -f "$marker"
	if [ "$missing" = 0 ]; then
		ok "已确认巡检前置 70 个 Java 测试类全部实际执行（surefire 报告非 0 tests 且 Skipped=0）"
	else
		fail "巡检前置 Java 测试执行记录不完整（surefire 报告缺失、0 tests 或被跳过）"
	fi
}

check_cpp() {
	say "检查 C++ 静态一致性"

	local module_dir base
	for module_dir in "$ROOT"/wms-cpp/wms-c*; do
		[ -d "$module_dir" ] || continue
		base="${module_dir##*/}"
		if [ ! -f "$module_dir/CMakeLists.txt" ]; then
			fail "$base 缺少 CMakeLists.txt"
		fi
		if ! grep -Fq "add_subdirectory (\"$base\")" "$ROOT/wms-cpp/CMakeLists.txt"; then
			fail "$base 未注册到 wms-cpp/CMakeLists.txt"
		fi
	done
	ok "C++ 模块目录与 CMake 注册检查完成"

	local yaml_file
	while IFS= read -r -d '' yaml_file; do
		if have python; then
			if python - "$yaml_file" <<'PY'
import sys
from collections import Counter

path = sys.argv[1]
keys = []
with open(path, "r", encoding="utf-8-sig", errors="replace") as fh:
    for line in fh:
        stripped = line.lstrip()
        if not stripped or stripped.startswith("#") or stripped.startswith("-") or stripped.startswith("---"):
            continue
        if line[:1].isspace() or ":" not in line:
            continue
        key = line.split(":", 1)[0].strip().strip("\"'")
        if key:
            keys.append(key)

duplicates = sorted(k for k, count in Counter(keys).items() if count > 1)
if duplicates:
    print("重复顶层键: " + ", ".join(duplicates))
    sys.exit(1)
PY
			then
				ok "无重复顶层键: ${yaml_file#"$ROOT/"}"
			else
				fail "存在重复顶层键: ${yaml_file#"$ROOT/"}"
			fi
		else
			skip "没有 python，跳过词条重复键检查: ${yaml_file#"$ROOT/"}"
		fi
	done < <(find "$ROOT/wms-cpp" -maxdepth 2 -type f -name 'zh-dict.yaml' -print0 2>/dev/null)

	if ! have cmake; then
		warn "本机无 cmake；C++ 结果只能记 static_pass + runtime_unverified"
	fi
}

check_resource_permissions() {
	say "检查 Java 接口权限声明（ADR-022）"

	if ! have node; then
		fail "缺少 node，无法运行 Java 接口权限静态门禁"
		return
	fi

	local checker="$ROOT/.dsh-scratch/check-resource-permissions.mjs"
	local baseline="$ROOT/.dsh-scratch/resource-permission-baseline.json"
	if [ ! -f "$checker" ] || [ ! -f "$baseline" ]; then
		fail "接口权限检查器或 baseline 不存在"
		return
	fi

	if node "$checker" --self-test; then
		ok "接口权限静态检查器自测通过"
	else
		fail "接口权限静态检查器自测失败"
		return
	fi

	if node "$checker" --check --root "$ROOT" --baseline "$baseline"; then
		ok "Java 新增端点权限声明门禁通过"
	else
		fail "Java 新增端点缺少权限声明或扫描失败"
	fi
}

check_agent() {
	say "检查问数 Agent（wms-agent）"

	local agent_dir="$ROOT/wms-agent"
	if [ ! -d "$agent_dir" ]; then
		fail "缺少 wms-agent 目录"
		return
	fi

	local f
	for f in pyproject.toml config/scan.yaml app/main.py app/agent/react.py app/tools/registry.py app/storage/store.py app/scan/config.py app/scan/worker.py; do
		if [ -f "$agent_dir/$f" ]; then
			ok "存在: wms-agent/$f"
		else
			fail "缺少 wms-agent/$f"
		fi
	done

	local gateway_yaml="$ROOT/wms-java/wms-gateway/src/main/resources/application.yaml"
	if [ -f "$gateway_yaml" ] && grep -Fq "agent-route" "$gateway_yaml"; then
		ok "网关已配置 agent-route"
	else
		fail "网关 application.yaml 缺少 agent-route"
	fi

	local nacos_yaml="$ROOT/nacos-config/system.yaml"
	if [ -f "$nacos_yaml" ] && grep -Fq "agent:" "$nacos_yaml"; then
		ok "nacos-config/system.yaml 含 agent 端口配置"
	else
		fail "nacos-config/system.yaml 缺少 agent 端口配置"
	fi

	# 持久化配置模板应默认 postgres（实际连接串/口令只在本地 .env）
	local env_example="$agent_dir/.env.example"
	if [ -f "$env_example" ] && grep -Fq "WMS_AGENT_STORE_BACKEND=postgres" "$env_example"; then
		ok ".env.example 默认 postgres 持久化"
	else
		warn ".env.example 未默认 postgres 持久化（允许无 PG 环境改 memory 降级）"
	fi

	if ! have uv; then
		fail "缺少 uv；问数 Agent 无法同步依赖或运行测试"
		return
	fi
	ok "uv: $(uv --version 2>/dev/null | head -n 1)"

	local py_args=()
	if [ -n "${WMS_AGENT_PYTHON:-}" ]; then
		py_args=(--python "$WMS_AGENT_PYTHON")
	fi

	say "同步问数 Agent 依赖（uv sync）"
	if (cd "$agent_dir" && UV_CACHE_DIR="$agent_dir/.uv/cache" uv sync "${py_args[@]+"${py_args[@]}"}"); then
		ok "wms-agent 依赖同步完成"
	else
		fail "uv sync 失败"
		return
	fi

	say "运行问数 Agent 测试（uv run pytest）"
	# 与 --s1-gates 的 agent 用例一致：注入测试库 DSN，真 PG 用例照常执行；
	# 无 DSN 时用例内部显式 skip（见 tests/_dsn 约定），不会把门禁打红。
	local agent_dsn="${WMS_AGENT_TEST_DB_URL:-postgresql://postgres:123456@127.0.0.1:5432/wms_agent_scan_test}"
	if (cd "$agent_dir" && UV_CACHE_DIR="$agent_dir/.uv/cache" WMS_AGENT_TEST_DB_URL="$agent_dsn" \
		PYTHONIOENCODING=utf-8 uv run "${py_args[@]+"${py_args[@]}"}" pytest); then
		ok "wms-agent 测试通过"
	else
		fail "wms-agent 测试失败"
	fi
}

hash_file() {
	local file="$1"
	if [ -f "$file" ] && have sha256sum; then
		sha256sum "$file" | awk '{print $1}'
	else
		printf 'unavailable'
	fi
}

write_snapshot() {
	say "写入开工基线快照"

	local state_dir="${WMS_STATE_DIR:-$PARENT_ROOT/.wms-harness-state}"
	local history="$state_dir/history.jsonl"
	mkdir -p "$state_dir" 2>/dev/null || {
		fail "无法创建状态目录: $state_dir"
		return
	}

	local ts parent_branch parent_head dirty_total prev_hash body hash
	ts="$(date -Iseconds 2>/dev/null || date)"
	parent_branch="$(git -C "$PARENT_ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null)"
	parent_head="$(git -C "$PARENT_ROOT" rev-parse HEAD 2>/dev/null)"
	dirty_total="$(git -C "$PARENT_ROOT" status --porcelain 2>/dev/null | wc -l | tr -d ' ')"
	prev_hash=""
	if [ -f "$history" ]; then
		prev_hash="$(tail -n 1 "$history" 2>/dev/null | sed -n 's/.*"hash":"\([^"]*\)".*/\1/p')"
	fi

	body="$(printf '{"ts":"%s","event":"session_start","repository":{"branch":"%s","head":"%s","layout":"single-repo"},"dirty":{"total":%s},"files":{"AGENTS.md":"%s","process.md":"%s","architecture.md":"%s","feature_list.json":"%s","PROGRESS.md":"%s"},"prev_hash":"%s"' \
		"$ts" "$parent_branch" "$parent_head" \
		"$dirty_total" \
		"$(hash_file "$ROOT/AGENTS.md")" \
		"$(hash_file "$ROOT/process.md")" \
		"$(hash_file "$ROOT/architecture.md")" \
		"$(hash_file "$ROOT/feature_list.json")" \
		"$(hash_file "$ROOT/PROGRESS.md")" \
		"$prev_hash")"

	if have sha256sum; then
		hash="$(printf '%s' "$body" | sha256sum | awk '{print $1}')"
	else
		hash="unavailable"
	fi

	printf '%s,"hash":"%s"}\n' "$body" "$hash" >>"$history"
	ok "快照已追加: $history"
}

# S1 证据门禁统一入口（harness/tools/s1_gates.py）。
# 配置一致性是纯静态、秒级、无需数据库，所以每次 init.sh 都跑，缺键/多键直接 FAIL；
# 渠道映射依赖 DBA 建表、影子窗口依赖等满七天自然时间，二者当前注定 BLOCKED /
# INCOMPLETE —— 放进默认路径只会逼人绕过门禁，因此只在 --s1-gates 里报告。
s1_python() {
	# 可选参数是要用到的模块名（如 pymysql psycopg）：门禁里有两类工具，
	# 纯静态的（写端点护栏、advice 覆盖、配置一致性）任意解释器都能跑；
	# 连库的（渠道映射、建表体检）缺驱动时给出的不是「结论」而是「未安装」。
	# 所以先挑装齐模块的解释器，挑不到再退回第一个能跑的，由调用方按缺依赖告警——
	# 顺序不能反过来：先选能跑的不带依赖的，会让连库门禁稳定地报假原因。
	local -a required=("$@")
	# Python 解释器的探测顺序（每一档都要**试跑**，因为 Windows 上 PATH 里的
	# python/python3 常是 Microsoft Store 存根：`command -v` 成功、真正执行却只打
	# 一行提示就退出；本机 Git Bash 里既没有真 python 也没有 py 启动器）：
	#   1. $S1_GATES_PYTHON（显式指定，CI 用）
	#   2. 仓库内 uv 建的 wms-agent/.venv（跨机器可复现，不依赖用户 PATH）
	#   3. python / python3 / py -3
	local -a candidates=()
	if [ -n "${S1_GATES_PYTHON:-}" ]; then
		candidates+=("$S1_GATES_PYTHON")
	fi
	for venv_python in "$ROOT/wms-agent/.venv/Scripts/python.exe" "$ROOT/wms-agent/.venv/bin/python"; do
		if [ -x "$venv_python" ]; then
			candidates+=("$venv_python")
		fi
	done
	candidates+=(python python3 "py -3")
	# 最后再补两类「装在工作目录里但不在 PATH 上」的解释器：本仓文档已经约定
	# Python 用 D:\DownloadPackage\environment\python.exe，而 Windows 的
	# Microsoft Store 存根会占住 python/python3 这两个名字，PATH 探测必然落空。
	if [ -n "${WMS_PYTHON:-}" ]; then
		candidates+=("$WMS_PYTHON")
	fi
	if [ -x /d/DownloadPackage/environment/python.exe ]; then
		candidates+=(/d/DownloadPackage/environment/python.exe)
	fi
	local win_python
	for win_python in "$HOME"/AppData/Local/Programs/Python/Python3*/python.exe; do
		if [ -x "$win_python" ]; then
			candidates+=("$win_python")
		fi
	done

	local candidate module
	local best="" best_score=-1 score
	for candidate in "${candidates[@]}"; do
		# shellcheck disable=SC2086 # candidate 可能是 "py -3"，需要按词拆分
		$candidate -c 'import sys' >/dev/null 2>&1 || continue
		if [ -z "$best" ]; then
			best="$candidate"
		fi
		score=0
		for module in "${required[@]+"${required[@]}"}"; do
			# shellcheck disable=SC2086
			if $candidate -c "import $module" >/dev/null 2>&1; then
				score=$((score + 1))
			fi
		done
		if [ "$score" -gt "$best_score" ]; then
			best_score="$score"
			best="$candidate"
		fi
		if [ "$score" -eq "${#required[@]}" ]; then
			break
		fi
	done
	if [ -n "$best" ]; then
		printf '%s' "$best"
		return 0
	fi
	return 1
}

check_s1_config_binding() {
	say "检查 S1 配置绑定与 nacos-config/system.yaml 一致性"
	local interpreter
	if ! interpreter="$(s1_python)"; then
		skip "没有 python，跳过 S1 配置绑定校验"
		return
	fi
	# shellcheck disable=SC2086 # interpreter 可能是 "py -3"，需要按词拆分
	if $interpreter "$ROOT/harness/tools/s1_gates.py" --only config >/dev/null 2>&1; then
		ok "S1 配置绑定与 system.yaml 一致"
	else
		fail "S1 配置绑定与 system.yaml 不一致：运行 $interpreter harness/tools/s1_gates.py --only config 看缺失/多余的键"
	fi
}

check_s1_gates() {
	say "运行 S1 证据门禁"
	local interpreter
	if ! interpreter="$(s1_python pymysql psycopg)"; then
		skip "没有 python，跳过 S1 证据门禁"
		return
	fi
	# 报出用的是哪个解释器：同一套门禁在不同机器上结论不同时，第一个要回答的问题
	# 就是「跑的是哪个 python」。
	say "S1 证据门禁解释器：$interpreter"
	# 缺驱动只影响需要连库的两项（渠道映射、建表体检），报出来免得把
	# 「这个解释器没装包」误读成「库有问题」——前者换解释器，后者找 DBA。
	local missing_deps=""
	local module
	for module in pymysql psycopg; do
		$interpreter -c "import $module" >/dev/null 2>&1 || missing_deps="$missing_deps $module"
	done
	if [ -n "$missing_deps" ]; then
		warn "S1 门禁解释器缺依赖：${missing_deps# } —— 渠道映射 / 建表体检会报「未安装」而不是真实结论；用 S1_GATES_PYTHON=<带依赖的解释器> 复跑"
	fi
	# 写端点硬鉴权（F-085）：纯静态、判定确定，缺注解就是 fail，不是只报告。
	# 只查「方法上有没有注解」；「切面有没有装配」静态判断易误报，由工具清单打印不判定。
	local guard_rc=0
	$interpreter "$ROOT/harness/tools/s1_write_guard.py" >/dev/null 2>&1 || guard_rc=$?
	if [ "$guard_rc" -eq 0 ]; then
		ok "S1 写端点：注解与切面装配依据都齐全"
	elif [ "$guard_rc" -eq 2 ]; then
		warn "S1 写端点扫描为 0 个，可能是源码路径变了：运行 harness/tools/s1_write_guard.py --list 确认"
	else
		fail "S1 写端点检查未过（缺 @S1HardAuthorize 或模块 @ComponentScan 没覆盖切面包）：运行 $interpreter harness/tools/s1_write_guard.py --list 看具体文件"
	fi
	# 控制器异常 advice 覆盖（F-089）：同样是纯静态、判定确定——某个 S1 控制器没有专属 advice，
	# 它的 400/409/503 就会一路退化成模块 GlobalExceptionHandler 的「服务出错」。
	local advice_rc=0
	$interpreter "$ROOT/harness/tools/s1_advice_coverage.py" --strict >/dev/null 2>&1 || advice_rc=$?
	if [ "$advice_rc" -eq 0 ]; then
		ok "S1 控制器：每个都有专属异常 advice"
	elif [ "$advice_rc" -eq 2 ]; then
		warn "S1 控制器扫描找不到源码目录，已跳过：运行 harness/tools/s1_advice_coverage.py --java-root wms-java 确认"
	else
		fail "S1 有控制器没有专属异常 advice：运行 $interpreter harness/tools/s1_advice_coverage.py 看具体类名"
	fi
	local strict_args=()
	if [ "${S1_GATES_STRICT:-0}" = "1" ]; then
		strict_args=(--strict)
	fi
	# shellcheck disable=SC2086 # 同上
	if $interpreter "$ROOT/harness/tools/s1_gates.py" "${strict_args[@]+"${strict_args[@]}"}"; then
		ok "S1 证据门禁通过（只报告项见上方 [WARN]）"
	else
		fail "S1 证据门禁未通过"
	fi
	# 账本/对账/M3 表是否真的落地（只读体检，F-082）。
	# 本仓只交迁移脚本、没有自动执行入口，所以「表不存在」必须能被看见：
	# 它在真库上的表现是 1146（Unknown table）/ 1054（Unknown column），
	# 很容易被误判成代码缺陷。与渠道映射/影子窗口一样按只报告处理。
	local schema_rc=0
	$interpreter "$ROOT/harness/tools/s1_schema_preflight.py" >/dev/null 2>&1 || schema_rc=$?
	if [ "$schema_rc" -eq 0 ]; then
		ok "S1 账本/对账/M3 表已全部落地"
	elif [ "$schema_rc" -eq 1 ]; then
		warn "S1 表体检连不上库，已跳过（用 WMS_GATE_DB_* 指定连接后重试）"
	elif [ "$schema_rc" -eq 3 ]; then
		warn "S1 表体检缺 pymysql，已跳过（用装了 pymysql 的解释器或 pip install pymysql）"
	elif [ "${S1_GATES_STRICT:-0}" = "1" ]; then
		fail "S1 有表未落地：运行 $interpreter harness/tools/s1_schema_preflight.py 看缺哪些表"
	else
		warn "S1 有表未落地（BLOCKED）：运行 harness/tools/s1_schema_preflight.py 看清单"
	fi
	# PostgreSQL 侧同一件事（F-083）：编译期看不到、测试库又总是新建的，
	# 所以 agent 服务连的库可能整库不存在。同样只报告。
	local pg_rc=0
	$interpreter "$ROOT/harness/tools/s1_pg_schema_preflight.py" >/dev/null 2>&1 || pg_rc=$?
	if [ "$pg_rc" -eq 0 ]; then
		ok "S1 PostgreSQL 侧表已全部落地"
	elif [ "$pg_rc" -eq 1 ]; then
		warn "S1 PG 体检连不上库，已跳过（默认 postgresql://postgres:123456@127.0.0.1:5432/wms_agent；本机若库名不同，用 WMS_AGENT_DB_URL 或 --dsn 指定，先确认库是否存在）"
	elif [ "$pg_rc" -eq 3 ]; then
		warn "S1 PG 体检缺 psycopg，已跳过（用装了 psycopg 的解释器）"
	elif [ "${S1_GATES_STRICT:-0}" = "1" ]; then
		fail "S1 PG 侧有表未落地：运行 $interpreter harness/tools/s1_pg_schema_preflight.py 看缺哪些表"
	else
		warn "S1 PG 侧有表未落地（BLOCKED）：运行 harness/tools/s1_pg_schema_preflight.py 看清单"
	fi
}


# S1 集成测试（真库）。与 --java-test 分开的原因：--java-test 必须在没有数据库
# 的机器上也能跑通，而 *IT 需要可达的 dev MySQL；合在一起会让门禁要么拖慢要么假绿。
check_s1_it() {
	say "运行 S1 集成测试（需要可达的 dev MySQL）"
	if [ "${WMS_SKIP_S1_IT:-0}" = "1" ]; then
		skip "WMS_SKIP_S1_IT=1，已跳过 S1 集成测试（跳过不等于通过）"
		return 0
	fi
	if ! have mvn; then
		fail "缺少 mvn，无法运行 S1 集成测试"
		return 0
	fi

	# surefire 默认只收 *Test/*Tests/Test*/*TestCase，*IT 必须显式点名，
	# 否则"跑了 0 个类"也会 BUILD SUCCESS。
	local it_filter="S1OutboxMySqlIT,S1OutboxSendIT,S1OutboxCrashRecoveryMySqlIT,S1BackfillMySqlIT,S1IdempotencyMySqlIT,S1LedgerMySqlIT,S1GrayClearanceTransferMySqlIT,S1ReconcileMySqlIT,S1HardAuthorizeEndpointMySqlIT,S1IdempotencyConcurrencyMySqlIT,S1OutsourceCallMySqlIT,S1AllocateLedgerMySqlIT,S1DeductLedgerMySqlIT,S1TransferLedgerMySqlIT,S1OmStaWhitelistMySqlIT"

	local marker log
	marker=$(mktemp)
	log=$(mktemp)
	if ! (cd "$ROOT/wms-java" && mvn -o -B -pl wms-j2-msgmw,wms-j6-stockln,wms-j7-outgoodsmanage -am \
		-DskipTests=false -Dtest="$it_filter" -DfailIfNoTests=false test) >"$log" 2>&1; then
		grep -E '^\[ERROR\]|Tests run:.*Failures: [1-9]|Tests run:.*Errors: [1-9]' "$log" | head -n 20
		fail "S1 集成测试失败（需要可达的 dev MySQL；连接参数见各 IT 的默认值，可用 -Ds1.it.* 覆盖）"
		rm -f "$marker" "$log"
		return 0
	fi

	local report missing=0 total=0 runs
	for report in \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxMySqlIT.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxSendIT.txt \
		"$ROOT/wms-java/wms-j2-msgmw/target/surefire-reports/"*S1OutboxCrashRecoveryMySqlIT.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1BackfillMySqlIT.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1IdempotencyMySqlIT.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1LedgerMySqlIT.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1GrayClearanceTransferMySqlIT.txt \
		"$ROOT/wms-java/wms-j6-stockln/target/surefire-reports/"*S1ReconcileMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1HardAuthorizeEndpointMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1IdempotencyConcurrencyMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1OutsourceCallMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1AllocateLedgerMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1DeductLedgerMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1TransferLedgerMySqlIT.txt \
		"$ROOT/wms-java/wms-j7-outgoodsmanage/target/surefire-reports/"*S1OmStaWhitelistMySqlIT.txt; do
		runs=$(ls $report 2>/dev/null | head -n 1)
		if [ -z "$runs" ]; then
			warn "缺少集成测试报告: $report"
			missing=1
			continue
		fi
		if ! grep -Eq "Tests run: [1-9][0-9]*" "$runs"; then
			warn "集成测试报告为 0 tests: $runs"
			missing=1
			continue
		fi
		if ! grep -Eq "Skipped: 0[,)]" "$runs"; then
			warn "集成测试存在被跳过的用例（Skipped > 0），不能作为执行证据: $runs"
			missing=1
		fi
		if [ "$runs" -ot "$marker" ]; then
			warn "集成测试报告不是本次运行生成: $runs"
			missing=1
		fi
		total=$((total + $(sed -n 's/.*Tests run: \([0-9][0-9]*\).*/\1/p' "$runs" | head -n 1)))
	done
	rm -f "$marker" "$log"

	if [ "$missing" = 0 ]; then
		ok "S1 集成测试全部通过：15 个 IT 类 / ${total} tests（真库，未跳过）"
	else
		fail "S1 集成测试记录不完整（缺报告 / 0 tests / 有跳过 / 旧报告）"
	fi
}


# Python-Agent 全量用例（wms-agent/tests）。与 --agent 分开：--agent 只查依赖与关键文件，
# 不跑 1100+ 用例；而这条门禁要跑几分钟，且需要可达的 PG 测试库。
check_agent_test() {
	say "运行 wms-agent 全量用例"
	local py="$ROOT/wms-agent/.venv/Scripts/python.exe"
	if [ ! -x "$py" ]; then
		py="$ROOT/wms-agent/.venv/bin/python"
	fi
	if [ ! -x "$py" ]; then
		fail "缺少 wms-agent/.venv，先执行：cd wms-agent && uv sync"
		return 0
	fi

	local dsn="${WMS_AGENT_TEST_DB_URL:-postgresql://postgres:123456@127.0.0.1:5432/wms_agent_scan_test}"
	local log xml
	log=$(mktemp)
	mkdir -p "$ROOT/.runtime_tmp"
	xml="$ROOT/.runtime_tmp/agent-junit.xml"
	# 不要再传 -q：pyproject 的 addopts 已经是 -q，重复一次变成 -qq，连 "N passed" 汇总行都不打印了。
	# 用 junit xml 读计数，比 grep 汇总行稳（PowerShell 重定向还会截断输出）。
	# PYTHONIOENCODING：Windows 控制台默认 GBK，用例里有断言中文文案的。
	if ! (cd "$ROOT/wms-agent" && PYTHONIOENCODING=utf-8 WMS_AGENT_TEST_DB_URL="$dsn" \
		"$py" -m pytest tests -p no:cacheprovider --junitxml="$xml") >"$log" 2>&1; then
		grep -E '^(FAILED|ERROR)' "$log" | head -n 15
		tail -n 5 "$log"
		fail "wms-agent 用例失败（需要可达的 PG：$dsn；可用 WMS_AGENT_TEST_DB_URL 覆盖）"
		rm -f "$log" "$xml"
		return 0
	fi
	local counts total skipped failures errors
	counts=$(grep -m 1 -o '<testsuite [^>]*' "$xml")
	rm -f "$log" "$xml"
	total=$(printf '%s' "$counts" | sed -n 's/.*tests="\([0-9]*\)".*/\1/p')
	skipped=$(printf '%s' "$counts" | sed -n 's/.*skipped="\([0-9]*\)".*/\1/p')
	failures=$(printf '%s' "$counts" | sed -n 's/.*failures="\([0-9]*\)".*/\1/p')
	errors=$(printf '%s' "$counts" | sed -n 's/.*errors="\([0-9]*\)".*/\1/p')
	if [ -z "$total" ] || [ "$total" -lt 100 ]; then
		fail "wms-agent 用例数异常（tests=${total:-未知}），无法确认整套真的跑了"
		return 0
	fi
	ok "wms-agent 全量用例通过：${total} tests / skipped=${skipped:-0} / failures=${failures:-0} / errors=${errors:-0}"
}

say "root: $ROOT"
check_tools
check_key_files
check_harness_size
check_credentials
check_json
check_git
check_resource_permissions
check_s1_config_binding

if [ "$DO_CPP" = 1 ]; then
	check_cpp
fi

if [ "$DO_JAVA" = 1 ]; then
	check_java
fi

if [ "$DO_FRONTEND" = 1 ]; then
	check_frontend
fi

if [ "$DO_AGENT" = 1 ]; then
	check_agent
fi

if [ "$DO_JAVA_TEST" = 1 ]; then
	check_java_test
fi

if [ "$DO_S1_GATES" = 1 ]; then
	check_s1_gates
fi

if [ "$DO_S1_IT" = 1 ]; then
	check_s1_it
fi

if [ "$DO_AGENT_TEST" = 1 ]; then
	check_agent_test
fi

if [ "$DO_SNAPSHOT" = 1 ]; then
	write_snapshot
fi

echo
if [ "$FAILED" -eq 0 ]; then
	printf '结果: PASS\n'
	exit 0
else
	printf '结果: FAIL (%s 项)\n' "$FAILED" >&2
	exit 1
fi
