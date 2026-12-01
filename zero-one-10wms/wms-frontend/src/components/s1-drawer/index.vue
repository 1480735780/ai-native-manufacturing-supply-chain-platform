<script lang="ts" setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { storeToRefs } from "pinia";
import { ElMessage } from "element-plus";
import { Close, Refresh, WarningFilled } from "@element-plus/icons-vue";

import { useUserStore } from "stores/user";
import {
	fetchDrawerFeed,
	formatCountdown,
	makeClockAnchor,
	remainingSla,
	resolveS1Role,
	S1_CARD_TYPE_LABEL,
	S1_NEUTRAL_CAUSES,
	S1_ROLE_META,
	S1_STATE_LABEL,
	type S1Card,
	type S1ClockAnchor,
	type S1DrawerRole,
	type S1Sla,
} from "apis/s1-drawer";

/**
 * S1 每日巡检 Agent · 形态 B 右侧抽屉
 *
 * PRD L278 锁定形态 B 为唯一交互验收标准（s1_prototype_minimal_slice.html v3.1）：
 * - 默认折叠，只在全局右上角露出一个开关；
 * - 打开后右侧滑出面板，按角色只展示自己可见的卡片；
 * - 四类倒计时用服务端 serverNow 校准，不信任浏览器时钟；
 * - 所有动作按钮 M1a 只读：不发任何写请求，点击只提示。
 *
 * 后端 GET /agent/s1/drawer/feed 已按 principal.authorities 做角色—卡型—状态过滤，
 * 前端这里的角色判定只决定「标题文案」与「按钮是否可见」，真正的可见范围由后端 403 兜底。
 */

/** 连续失败多少次切红条（设计文档 §4.1：前端连续 2 次轮询失败切红条） */
const FAILURE_THRESHOLD = 2;
/** 1 秒 ticker：本地走秒，不依赖轮询 */
const TICK_MS = 1000;
/** 抽屉轮询兜底间隔：后端 pollAfterSeconds 缺失时使用 */
const DEFAULT_POLL_SECONDS = 20;

const userStore = useUserStore();
const { getUser } = storeToRefs(userStore);

/** 当前账号的抽屉角色（多角色按管理层>主管>班组>货主>客服取最高可见范围） */
const role = computed<S1DrawerRole | null>(() => resolveS1Role(getUser.value?.roles as string[] | undefined));

/** 抽屉是否展开 */
const visible = ref(false);
/** 是否正在请求 */
const loading = ref(false);
/** 当前 feed */
const feed = ref<{ serverNow: string; warehouse: string; pollAfterSeconds: number; hasMore: boolean } | null>(null);
/** 当前卡片 */
const cards = ref<S1Card[]>([]);
/** 收到最近一次成功响应时的本地单调时钟锚点 */
const anchor = ref<S1ClockAnchor | null>(null);
/** 1s ticker 推进本地时钟 */
const localNowMs = ref(0);
/** 连续失败次数 */
const failures = ref(0);
/** 最近一次错误（403 / 401 / 网络等） */
const lastError = ref<string | null>(null);
/** 是否因 403/401 被物理拒绝（此时停止轮询，避免无意义重试） */
const forbidden = ref(false);
/** 班组长中性根因勾选（卡片维度，仅前端状态，不上送） */
const selectedCauses = ref<Record<string, string[]>>({});

let pollTimer: ReturnType<typeof setTimeout> | null = null;
let ticker: ReturnType<typeof setInterval> | null = null;
let disposed = false;

/** 当前角色对应的标题 */
const title = computed(() => (role.value ? S1_ROLE_META[role.value].title : "S1 巡检"));
/** 当前角色对应的可见范围说明 */
const scope = computed(() => (role.value ? S1_ROLE_META[role.value].scope : ""));
/** 是否处于「巡检服务连接中断」状态 */
const offline = computed(() => failures.value >= FAILURE_THRESHOLD);
/** 管理层：默认静默，没有卡片时显示原型口径的空态 */
const managementSilent = computed(() => role.value === "management" && cards.value.length === 0 && !offline.value);
/** 待办数（角标） */
const pendingCount = computed(() => cards.value.filter((card) => card.state !== "OBSERVING").length);

/** 四类倒计时：按锚点校准 */
function slaOf(card: S1Card): S1Sla {
	if (!anchor.value) {
		return card.sla;
	}
	return remainingSla(card.sla, anchor.value, localNowMs.value);
}

/** 任一倒计时归零即标红 */
function hasExpired(sla: S1Sla): boolean {
	return Object.values(sla).some((seconds) => seconds !== null && seconds !== undefined && seconds <= 0);
}

/** 一行文本的倒计时项 */
function countdownItems(sla: S1Sla): Array<{ key: string; label: string; seconds: number; expired: boolean }> {
	const items: Array<{ key: string; label: string; seconds: number; expired: boolean }> = [];
	const push = (key: string, label: string, seconds: number | null) => {
		if (seconds === null || seconds === undefined) {
			return;
		}
		items.push({ key, label, seconds, expired: seconds <= 0 });
	};
	push("escalate", "升级", sla.escalateInSeconds);
	push("fallback", "兜底", sla.fallbackInSeconds);
	push("claim", "认领", sla.claimInSeconds);
	push("verify", "回检", sla.verifyInSeconds);
	return items;
}

/** 卡型中文名，未知卡型回退原码 */
function cardTypeLabel(card: S1Card): string {
	return S1_CARD_TYPE_LABEL[card.cardType] ?? card.cardType;
}

/** 状态中文名，未知状态回退原码 */
function stateLabel(card: S1Card): string {
	return S1_STATE_LABEL[card.state] ?? card.state;
}

/**
 * 影子卡判定（M1b 轴四）：后端在处置方案里显式声明 decisionMode。
 * 影子卡只留痕、不自动执行，界面上必须显式标出，
 * 否则运营会把影子观察误当成生产结论。
 */
function isShadowCard(card: S1Card): boolean {
	return Boolean(card.plans?.some((plan) => Boolean(plan.decisionMode)));
}

/** 影子卡的证据等级徽标文本（DEV_FIXTURE 等） */
function shadowBadge(card: S1Card): string {
	const grade = card.plans?.find((plan) => plan.decisionMode)?.evidenceGrade ?? "DEV_FIXTURE";
	return `影子·${grade}`;
}

/** 影子卡的处置提示：只留痕，不自动执行 */
function shadowHint(card: S1Card): string {
	const mode = card.plans?.find((plan) => plan.decisionMode)?.decisionMode ?? "";
	return `M1b ${mode} 影子：仅留痕待人工确认，不自动执行、非生产验收证据`;
}

/** 班组长可见「认领」入口：只对停摆类卡片、且处于待处理状态 */
function canClaim(card: S1Card): boolean {
	return role.value === "leader" && card.cardType === "STALL_LEADER" && card.state === "PENDING_ACTION";
}

/** 班组长已认领后可见根因多选：仅 CLAIMED 状态 */
function canReportCauses(card: S1Card): boolean {
	return role.value === "leader" && card.cardType === "STALL_LEADER" && card.state === "CLAIMED";
}

/** 主管可见 R2 抽调入口：停摆预警卡 + 待处理 */
function canReassign(card: S1Card): boolean {
	return role.value === "supervisor" && card.cardType === "STALL_SUP" && card.state === "PENDING_ACTION";
}

/** 主管/管理层可见 R3 拍板入口：经济账卡 + 已升级 */
function canDecide(card: S1Card): boolean {
	return (role.value === "supervisor" || role.value === "management") && card.cardType === "ECON_CUTOFF" && card.state === "ESCALATED";
}

/** 客服可见「确认经消息服务发出」：客户延误通知 + 待处理 */
function canNotify(card: S1Card): boolean {
	return role.value === "cs" && card.cardType === "CS_NOTIFY" && card.state === "PENDING_ACTION";
}

function causesOf(card: S1Card): string[] {
	if (!selectedCauses.value[card.cardId]) {
		selectedCauses.value[card.cardId] = [];
	}
	return selectedCauses.value[card.cardId];
}

/** M1a 只读：所有动作按钮不发写请求 */
function readonlyAction(what: string) {
	ElMessage.info(`M1a 只读：${what}动作端点未开放`);
}

/** 是否是服务端明确拒绝（403/401），此时停止轮询 */
function isForbiddenCode(code: number | undefined): boolean {
	return code === 403 || code === 401;
}

/** 拉一次 feed；成功重置失败计数，失败累计并在达到阈值时切红条 */
async function poll() {
	if (disposed || forbidden.value) {
		return;
	}
	loading.value = true;
	try {
		const data = await fetchDrawerFeed();
		if (disposed) {
			return;
		}
		feed.value = {
			serverNow: data.serverNow,
			warehouse: data.warehouse,
			pollAfterSeconds: data.pollAfterSeconds || DEFAULT_POLL_SECONDS,
			hasMore: data.hasMore,
		};
		cards.value = data.cards ?? [];
		anchor.value = makeClockAnchor(data.serverNow, performance.now());
		localNowMs.value = anchor.value.localMonotonicMs;
		failures.value = 0;
		lastError.value = null;
	} catch (error) {
		if (disposed) {
			return;
		}
		const err = error as { code?: number; message?: string };
		failures.value += 1;
		lastError.value = err.message ?? "S1 抽屉读取失败";
		if (isForbiddenCode(err.code)) {
			forbidden.value = true;
		}
	} finally {
		loading.value = false;
		scheduleNext();
	}
}

/** 按后端 pollAfterSeconds 排下一次；403/401 停止；离线时按兜底间隔继续探活 */
function scheduleNext() {
	if (pollTimer) {
		clearTimeout(pollTimer);
		pollTimer = null;
	}
	if (disposed || forbidden.value) {
		return;
	}
	const seconds = feed.value?.pollAfterSeconds ?? DEFAULT_POLL_SECONDS;
	pollTimer = setTimeout(() => {
		void poll();
	}, seconds * 1000);
}

/** 1s 走秒：只用本地单调时钟推进，不重新发请求 */
function startTicker() {
	if (ticker) {
		return;
	}
	localNowMs.value = performance.now();
	ticker = setInterval(() => {
		localNowMs.value = performance.now();
	}, TICK_MS);
}

function stopTicker() {
	if (ticker) {
		clearInterval(ticker);
		ticker = null;
	}
}

function stopPolling() {
	if (pollTimer) {
		clearTimeout(pollTimer);
		pollTimer = null;
	}
}

/** 展开时启动轮询 + 走秒；折叠时停止，避免后台空转 */
function open() {
	visible.value = true;
	startTicker();
	void poll();
}

function close() {
	visible.value = false;
	stopPolling();
	stopTicker();
}

/** 抽屉打开时角色变化（登录/切换账号）→ 重置状态并重新拉取 */
watch(role, () => {
	if (!visible.value) {
		return;
	}
	cards.value = [];
	anchor.value = null;
	failures.value = 0;
	forbidden.value = false;
	lastError.value = null;
	void poll();
});

onMounted(() => {
	// 默认折叠：不在这里发请求，只有用户点开才轮询（原型：抽屉默认关闭）
	localNowMs.value = performance.now();
});

onBeforeUnmount(() => {
	disposed = true;
	close();
});
</script>

<template>
	<div class="s1-drawer">
		<!-- 右上角常驻开关；待办 > 0 时带角标 -->
		<el-badge v-if="!visible" :value="pendingCount" :hidden="pendingCount === 0" class="s1-drawer__badge">
			<el-button class="s1-drawer__trigger" :icon="WarningFilled" title="S1 巡检抽屉" @click="open" />
		</el-badge>

		<transition name="el-fade">
			<div v-if="visible" class="s1-drawer__mask" @click="close" />
		</transition>

		<transition name="s1-slide">
			<aside v-if="visible" class="s1-drawer__panel" role="dialog" aria-label="S1 巡检抽屉">
				<header class="s1-drawer__header">
					<div class="s1-drawer__heading">
						<div class="s1-drawer__title">{{ title }}</div>
						<div class="s1-drawer__scope">{{ scope }}</div>
					</div>
					<div class="s1-drawer__tools">
						<el-tag v-if="role" size="small" type="info" effect="plain">{{ role }}</el-tag>
						<el-button link :icon="Refresh" :loading="loading" title="刷新" @click="poll" />
						<el-button link :icon="Close" title="关闭" @click="close" />
					</div>
				</header>

				<!-- 连续 2 次失败：红条 + 停止倒计时 -->
				<div v-if="offline" class="s1-drawer__offline" role="alert">
					<el-icon><WarningFilled /></el-icon>
					<span>巡检服务连接中断</span>
					<span class="s1-drawer__offline-reason">{{ lastError }}</span>
				</div>

				<!-- 403 / 401：明确告知角色无权，而不是空白 -->
				<div v-else-if="forbidden" class="s1-drawer__forbidden" role="alert">
					<el-icon><WarningFilled /></el-icon>
					<span>{{ lastError || "当前角色无权访问 S1 抽屉" }}</span>
				</div>

				<div v-else class="s1-drawer__body">
					<!-- 管理层默认静默：空态按原型口径 -->
					<div v-if="managementSilent" class="s1-drawer__silent">
						<div class="s1-drawer__silent-title">✅ 当前无 P0 超时熔断事件</div>
						<div class="s1-drawer__silent-sub">管理层默认静默</div>
					</div>

					<el-empty v-else-if="cards.length === 0 && !loading" description="当前没有待处理卡片" :image-size="60" />
					<el-skeleton v-else-if="loading && cards.length === 0" :rows="4" animated />

					<section v-for="card in cards" :key="card.cardId" class="s1-card" :class="{ 's1-card--expired': hasExpired(slaOf(card)) }">
						<div class="s1-card__hd">
							<el-tag :type="card.riskLevel === 'P0' ? 'danger' : 'warning'" size="small" effect="dark">{{ card.riskLevel }}</el-tag>
							<el-tag :type="card.priority === 'R1' ? 'success' : card.priority === 'R2' ? 'warning' : 'primary'" size="small" effect="plain">{{ card.priority }}</el-tag>
							<el-tag v-if="isShadowCard(card)" type="info" size="small" effect="plain" class="s1-card__shadow">{{ shadowBadge(card) }}</el-tag>
							<span class="s1-card__type">{{ cardTypeLabel(card) }}</span>
							<span v-if="role === 'leader' && card.teamCode" class="s1-card__scope">班组 {{ card.teamCode }}</span>
							<span v-else-if="(role === 'customer' || role === 'cs') && card.cusCode" class="s1-card__scope">货主 {{ card.cusCode }}</span>
							<span class="s1-card__state">{{ stateLabel(card) }}</span>
						</div>

						<div class="s1-card__title">{{ card.title }}</div>
						<div v-if="card.summary" class="s1-card__summary">{{ card.summary }}</div>

						<!-- 影子卡提示：M1b 只留痕，不得当生产结论 -->
						<div v-if="isShadowCard(card)" class="s1-card__shadow-hint">{{ shadowHint(card) }}</div>

						<!-- 前置排除法取证清单（后端 evidence checklist 回显） -->
						<ul v-if="card.checklist && card.checklist.length > 0" class="s1-card__checklist">
							<li v-for="item in card.checklist" :key="item">{{ item }}</li>
						</ul>

						<!-- 四类倒计时：serverNow 校准，归零标红 -->
						<div v-if="countdownItems(slaOf(card)).length > 0" class="s1-card__sla">
							<span
								v-for="item in countdownItems(slaOf(card))"
								:key="item.key"
								class="s1-sla"
								:class="{ 's1-sla--expired': item.expired }"
							>
								{{ item.label }} {{ item.expired ? "已超时" : formatCountdown(item.seconds) }}
							</span>
						</div>

						<!-- 脱敏快照摘要：只显示 tickAt / policyVersion（后端已脱敏） -->
						<div v-if="card.snapshotSummary" class="s1-card__meta">
							<span v-if="card.snapshotSummary.tickAt">快照 {{ card.snapshotSummary.tickAt }}</span>
							<span v-if="card.snapshotSummary.policyVersion">策略 {{ card.snapshotSummary.policyVersion }}</span>
						</div>

						<div class="s1-card__ft">
							<!-- 班组长：待处理 → 认领入口；已认领 → 中性根因五选项多选 -->
							<template v-if="canClaim(card)">
								<span class="s1-card__hint">10min 未认领将自动抄送升级调度主管</span>
								<el-button type="primary" size="small" @click="readonlyAction('认领现场排查')">认领现场排查</el-button>
							</template>
							<template v-else-if="canReportCauses(card)">
								<div class="s1-card__causes-hint">已认领 · 请按现场实况勾选真实根因（中性多选，系统不做预设引导）</div>
								<el-checkbox-group v-model="selectedCauses[card.cardId]" class="s1-card__causes">
									<el-checkbox v-for="cause in S1_NEUTRAL_CAUSES" :key="cause" :value="cause" :label="cause" />
								</el-checkbox-group>
								<el-button type="primary" size="small" @click="readonlyAction('提交现场根因并启动 20min 回检')">提交现场根因并启动 20min 回检</el-button>
							</template>
							<span v-else-if="role === 'leader' && card.state === 'VERIFY_PENDING'" class="s1-card__hint">⏱ 20min 自动流水回检排队中</span>

							<!-- 主管：R2 抽调 + 稳定性锁文案 -->
							<template v-else-if="canReassign(card)">
								<span class="s1-card__hint">调度主管不介入现场认领，仅决策是否触发 R2 内部调岗支援 · 稳定性锁：单次 ≤20% · 20min 禁回抽</span>
								<el-button type="primary" size="small" @click="readonlyAction('抽调支援 (R2)')">抽调 1 人支援 (R2)</el-button>
							</template>
							<template v-else-if="canDecide(card)">
								<span class="s1-card__hint">{{ card.timeoutFallbackAction === 'MANUAL_ONLY' ? '已触发 R3 超时终态 · 已强推仓经理接管' : 'R3 对外拍板：需人工确认' }}</span>
								<el-button type="danger" size="small" @click="readonlyAction('R3 拍板')">仓经理拍板</el-button>
							</template>

							<!-- 客服：对外通知 -->
							<template v-else-if="canNotify(card)">
								<el-button type="primary" size="small" @click="readonlyAction('确认经消息服务发出')">确认经消息服务发出</el-button>
							</template>

							<!-- 其余：只展示超时兜底动作，不给按钮 -->
							<span v-else-if="card.timeoutFallbackAction" class="s1-card__hint">超时兜底：{{ card.timeoutFallbackAction }}</span>
						</div>
					</section>
				</div>

				<footer class="s1-drawer__footer">
					<span v-if="feed">仓库 {{ feed.warehouse }} · 服务器时间 {{ feed.serverNow }}</span>
					<span v-if="feed">每 {{ feed.pollAfterSeconds }}s 自动刷新</span>
					<span v-if="feed?.hasMore" class="s1-drawer__more">仅显示前 {{ cards.length }} 张，更多请缩小范围</span>
				</footer>
			</aside>
		</transition>
	</div>
</template>

<style scoped>
.s1-drawer__badge {
	position: fixed;
	right: 84px;
	bottom: 96px;
	z-index: 2000;
}

.s1-drawer__trigger {
	width: 48px;
	height: 48px;
	font-size: 22px;
}

/* 遮罩：不挡开关本身，点击可关闭 */
.s1-drawer__mask {
	position: fixed;
	inset: 0;
	z-index: 2001;
	background: rgb(0 0 0 / 30%);
}

/* 形态 B：右侧全高抽屉 */
.s1-drawer__panel {
	position: fixed;
	top: 0;
	right: 0;
	bottom: 0;
	z-index: 2002;
	display: flex;
	flex-direction: column;
	width: 440px;
	max-width: calc(100vw - 48px);
	background: var(--el-bg-color);
	box-shadow: -8px 0 24px rgb(0 0 0 / 18%);
}

.s1-drawer__header {
	display: flex;
	align-items: flex-start;
	justify-content: space-between;
	gap: 12px;
	padding: 14px 16px 10px;
	border-bottom: 1px solid var(--el-border-color-lighter);
}

.s1-drawer__heading {
	min-width: 0;
}

.s1-drawer__title {
	font-size: 15px;
	font-weight: 600;
}

.s1-drawer__scope {
	margin-top: 2px;
	color: var(--el-text-color-secondary);
	font-size: 12px;
}

.s1-drawer__tools {
	display: flex;
	flex: none;
	align-items: center;
	gap: 4px;
}

.s1-drawer__offline,
.s1-drawer__forbidden {
	display: flex;
	align-items: center;
	gap: 8px;
	padding: 8px 16px;
	color: var(--el-color-white);
	font-size: 13px;
	background: var(--el-color-danger);
}

.s1-drawer__offline-reason {
	opacity: 0.85;
}

.s1-drawer__body {
	flex: 1;
	overflow-y: auto;
	padding: 12px 16px;
}

.s1-drawer__silent {
	padding: 16px;
	border: 1px solid var(--el-color-success-light-7);
	border-radius: 8px;
	background: var(--el-color-success-light-9);
}

.s1-drawer__silent-title {
	font-weight: 600;
}

.s1-drawer__silent-sub {
	margin-top: 4px;
	color: var(--el-text-color-secondary);
	font-size: 12px;
}

.s1-card {
	padding: 10px 12px;
	margin-bottom: 10px;
	border: 1px solid var(--el-border-color-lighter);
	border-left: 3px solid var(--el-color-warning);
	border-radius: 8px;
	background: var(--el-fill-color-blank);
}

.s1-card--expired {
	border-left-color: var(--el-color-danger);
	background: var(--el-color-danger-light-9);
}

.s1-card__hd {
	display: flex;
	flex-wrap: wrap;
	align-items: center;
	gap: 6px;
	font-size: 12px;
}

.s1-card__type {
	font-weight: 600;
}

.s1-card__scope,
.s1-card__meta {
	color: var(--el-text-color-secondary);
}

.s1-card__state {
	margin-left: auto;
	color: var(--el-text-color-regular);
	font-family: ui-monospace, Menlo, Consolas, monospace;
}

.s1-card__title {
	margin-top: 6px;
	font-size: 13px;
	font-weight: 600;
}

.s1-card__summary {
	margin-top: 4px;
	color: var(--el-text-color-regular);
	font-size: 12px;
	line-height: 1.6;
}

/* 影子卡（M1b）：显式标出，避免影子观察被当成生产结论 */
.s1-card__shadow {
	letter-spacing: 0.5px;
}

.s1-card__shadow-hint {
	margin-top: 4px;
	padding: 4px 8px;
	border-radius: 4px;
	background-color: var(--el-fill-color-light);
	color: var(--el-text-color-secondary);
	font-size: 12px;
	line-height: 1.6;
}

.s1-card__checklist {
	padding-left: 18px;
	margin: 6px 0 0;
	color: var(--el-text-color-regular);
	font-size: 12px;
	line-height: 1.6;
}

.s1-card__sla {
	display: flex;
	flex-wrap: wrap;
	gap: 6px;
	margin-top: 6px;
}

.s1-sla {
	padding: 1px 6px;
	border-radius: 4px;
	color: var(--el-text-color-regular);
	font-size: 12px;
	font-family: ui-monospace, Menlo, Consolas, monospace;
	background: var(--el-fill-color-light);
}

.s1-sla--expired {
	color: var(--el-color-white);
	font-weight: 600;
	background: var(--el-color-danger);
}

.s1-card__meta {
	display: flex;
	gap: 10px;
	margin-top: 4px;
	font-size: 11px;
}

.s1-card__ft {
	display: flex;
	flex-wrap: wrap;
	align-items: center;
	gap: 8px;
	margin-top: 8px;
}

.s1-card__hint {
	flex: 1 1 100%;
	color: var(--el-text-color-secondary);
	font-size: 12px;
}

.s1-card__causes {
	display: flex;
	flex: 1 1 100%;
	flex-direction: column;
	gap: 2px;
}

.s1-card__causes-hint {
	flex: 1 1 100%;
	color: var(--el-text-color-regular);
	font-size: 12px;
}

.s1-drawer__footer {
	display: flex;
	flex-wrap: wrap;
	gap: 10px;
	padding: 8px 16px;
	border-top: 1px solid var(--el-border-color-lighter);
	color: var(--el-text-color-secondary);
	font-size: 11px;
}

.s1-drawer__more {
	color: var(--el-color-warning);
}

/* 右侧滑入 / 滑出 */
.s1-slide-enter-active,
.s1-slide-leave-active {
	transition: transform 0.25s ease;
}

.s1-slide-enter-from,
.s1-slide-leave-to {
	transform: translateX(100%);
}
</style>
