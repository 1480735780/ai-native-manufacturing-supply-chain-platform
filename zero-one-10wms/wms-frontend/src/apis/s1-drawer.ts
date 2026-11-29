import { agentHttp, AgentError, normalizeAgentError, unwrapAgentEnvelope, type AgentEnvelope } from "./agent";

/**
 * S1 每日巡检 Agent · 形态 B 右侧抽屉的数据层
 *
 * 只读。对接 F-022 的 `GET /agent/s1/drawer/feed`，该端点：
 * - 必返 `serverNow`（PG `clock_timestamp()`），供前端校准倒计时，不信任浏览器时钟；
 * - 按角色返回 `cards[]`，每张卡附 `sla.{escalate,fallback,claim,verify}InSeconds`；
 * - 服务令牌 / 非五类角色 → 403；S1 存储未启用 → 503。
 *
 * 复用 `agentHttp`（独立 axios 实例、60s 超时、自带 Bearer 注入），
 * 与问数助手共用网关 `agent-route`（`/agent/**`），不新开 axios 实例。
 */

/** 卡片风险等级 */
export type S1RiskLevel = "P0" | "P1";

/** 决策自动化级别：R1 自动告警 / R2 产能联动 / R3 对外拍板 */
export type S1Priority = "R1" | "R2" | "R3";

/** 五类角色（与后端 router.py 角色集一一对应） */
export type S1DrawerRole = "management" | "supervisor" | "leader" | "customer" | "cs";

/** 四类倒计时秒数；null 表示该卡没有这一类 SLA */
export interface S1Sla {
	escalateInSeconds: number | null;
	fallbackInSeconds: number | null;
	claimInSeconds: number | null;
	verifyInSeconds: number | null;
}

/** 单张卡片（字段名与后端 `_camel_case` 输出对齐，只声明抽屉实际用到的） */
export interface S1Card {
	cardId: string;
	cardType: string;
	riskLevel: S1RiskLevel;
	priority: S1Priority;
	ownerRole: string;
	state: string;
	title: string;
	summary: string;
	teamCode?: string | null;
	cusCode?: string | null;
	escalationLevel?: number;
	plans?: Array<{
		planId: string;
		executable?: boolean;
		/** 影子卡（M1b 轴四）显式声明决策模式：MANUAL_CONSERVATIVE */
		decisionMode?: string | null;
		/** 影子卡的证据等级：DEV_FIXTURE 表示不是生产验收证据 */
		evidenceGrade?: string | null;
		productionEvidence?: boolean | null;
	}>;
	dataSourceBadge?: string | null;
	timeoutFallbackAction?: string | null;
	checklist?: string[];
	snapshotSummary?: { tickAt?: string | null; policyVersion?: string | null };
	sla: S1Sla;
}

/** feed 响应 data */
export interface S1DrawerFeed {
	serverNow: string;
	warehouse: string;
	pollAfterSeconds: number;
	hasMore: boolean;
	cards: S1Card[];
}

/** 角色常量 → 抽屉角色 */
export const S1_ROLE_MAP: Record<string, S1DrawerRole> = {
	gly: "management",
	role_admin: "management",
	admin: "management",
	ckjl: "management",
	s1_sup: "supervisor",
	s1_ldr: "leader",
	s1_ops: "customer",
	s1_cs: "cs",
};

/** 角色对应的抽屉标题与可见性说明（口径来自 PRD L282-288 五角色矩阵） */
export const S1_ROLE_META: Record<S1DrawerRole, { title: string; scope: string }> = {
	management: {
		title: "管理层 · 异常熔断抽屉",
		scope: "默认静默，仅在 P0/R3 超时终态与复发升级时收到接管卡",
	},
	supervisor: {
		title: "调度主管 · AI 抽屉",
		scope: "可见全仓作业 WIP、产能调岗与截单经济账；不抢班组长现场排查动作",
	},
	leader: {
		title: "班组 · 现场排查抽屉",
		scope: "仅见本班组停摆排查；屏蔽所有罚金、货值与商务信息",
	},
	customer: {
		title: "货主运营 · AI 抽屉",
		scope: "仅见归属自己品牌的效期池、TTL 与允收灰区；不可见仓内 WIP 与人力",
	},
	cs: {
		title: "客服协同 · 对外通知抽屉",
		scope: "仅见归属客户的异常延误通知；不可见库内调岗与停摆",
	},
};

/** 卡型 → 中文短名（与 card_service.SLA_MINUTES / 设计文档 §6.4 对齐） */
export const S1_CARD_TYPE_LABEL: Record<string, string> = {
	STALL_LEADER: "节点作业异常停摆",
	STALL_SUP: "复核产能减员预警",
	STALL_IT_ESCALATE: "全段齐停 · 已抄送 IT",
	ECON_CUTOFF: "截单切线经济账",
	WIP_TRAFFIC_LIGHT: "WIP 红黄绿灯",
	TTL_NOTICE: "效期临期提醒",
	ECON_GRAY: "履约灰区协同",
	ORDER_SPLIT: "拆单决策",
	CS_NOTIFY: "客户延误通知",
	LOW_TRUST_CHECK: "低可信度复核",
	CLEARANCE_PROPOSAL: "清货折损提案",
};

/** 卡片状态 → 中文（与 state_machine 23 边状态名对齐） */
export const S1_STATE_LABEL: Record<string, string> = {
	OBSERVING: "观察中",
	PENDING_ACTION: "待处理",
	CLAIMED: "已认领",
	ESCALATED: "已升级",
	FALLBACK_TRIGGERED: "已触发兜底",
	EXECUTING: "执行中",
	VERIFY_PENDING: "待回检",
	ESCALATED_RELAPSE: "异常复发",
	CLOSED_EXITED: "已自愈结案",
	CLOSED_MANUAL: "人工结案",
	CLOSED_CLEARED: "已清除",
	CLOSED_HEALED: "已回检达标",
};

/** 班组长中性根因五选项（PRD L284 + 原型 renderStallCardForLeader，系统不做预设引导） */
export const S1_NEUTRAL_CAUSES: readonly string[] = [
	"物理堵线 / 上游交接慢",
	"扫码枪 / 打印机等外设异常",
	"WMS 接口或网络卡顿",
	"人员临时离岗 / 支援换岗",
	"其他 / 误报核销（计入假阳性）",
];

/**
 * 从登录用户的 roles 里解析出抽屉角色
 * 多角色命中时按「管理层 > 主管 > 班组 > 货主 > 客服」取最高可见范围，
 * 与后端 router.py 的 if/elif 分支顺序一致，避免前后端判定不一致。
 */
export function resolveS1Role(roles: readonly string[] | undefined | null): S1DrawerRole | null {
	if (!roles) {
		return null;
	}
	const lowered = roles.map((role) => role.toLowerCase());
	for (const key of ["gly", "role_admin", "admin", "ckjl", "s1_sup", "s1_ldr", "s1_ops", "s1_cs"]) {
		if (lowered.includes(key)) {
			return S1_ROLE_MAP[key];
		}
	}
	return null;
}

export class S1DrawerError extends AgentError {
	constructor(message: string, code?: number) {
		super(message, code);
		this.name = "S1DrawerError";
	}
}

/**
 * 拉取抽屉 feed
 * @param warehouse 可选仓库码；多仓账号必填，单仓账号由后端用 scan_warehouses[0]
 */
export async function fetchDrawerFeed(warehouse?: string): Promise<S1DrawerFeed> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S1DrawerFeed>>("/agent/s1/drawer/feed", {
			params: warehouse ? { warehouse, limit: 50 } : { limit: 50 },
		});
		return unwrapS1Envelope(response.data);
	} catch (error) {
		throw normalizeS1Error(error);
	}
}

/** 与 unwrapAgentEnvelope 同口径，但错误文案换成 S1 的 */
export function unwrapS1Envelope(payload: AgentEnvelope<S1DrawerFeed> | null | undefined): S1DrawerFeed {
	if (!payload) {
		throw new S1DrawerError("S1 巡检服务未返回内容");
	}
	if (payload.code !== 10000) {
		throw new S1DrawerError(payload.message || "S1 抽屉读取失败", payload.code);
	}
	if (!payload.data) {
		throw new S1DrawerError("S1 巡检服务未返回数据", payload.code);
	}
	return payload.data;
}

/** 把 axios / 网络异常翻译成抽屉可展示的中文；403 单独给出「角色无权」而非「权限不足」 */
export function normalizeS1Error(error: unknown): S1DrawerError {
	if (error instanceof S1DrawerError) {
		return error;
	}
	const normalized = normalizeAgentError(error);
	if (normalized.code === 403) {
		return new S1DrawerError("当前角色无权访问 S1 抽屉", 403);
	}
	if (normalized.code === 401) {
		return new S1DrawerError("登录已失效，请重新登录", 401);
	}
	return new S1DrawerError(normalized.message, normalized.code);
}

/**
 * 倒计时校准基准
 *
 * 后端在响应里给出 `serverNow` 与「相对 serverNow 的剩余秒数」。前端拿到的时刻本地时钟
 * 可能与服务器相差数秒甚至数分钟，所以不能直接 `Date.parse(deadline) - Date.now()`。
 * 做法：记下收到响应那一瞬的本地单调时钟，剩余秒数 = 后端剩余 - 本地流逝。
 */
export interface S1ClockAnchor {
	/** 收到响应时的本地 performance.now()（ms） */
	localMonotonicMs: number;
	/** 响应里的 serverNow（原样保留，用于展示「服务器时间」） */
	serverNow: string;
}

export function makeClockAnchor(serverNow: string, localMonotonicMs: number): S1ClockAnchor {
	return { localMonotonicMs, serverNow };
}

/**
 * 计算某一类 SLA 当前的剩余秒数（向下取整，最小 0）
 * 返回 null 表示该卡没有这一类 SLA
 */
export function remainingSeconds(slaSeconds: number | null | undefined, anchor: S1ClockAnchor, localNowMs: number): number | null {
	if (slaSeconds === null || slaSeconds === undefined) {
		return null;
	}
	const elapsed = Math.max(0, (localNowMs - anchor.localMonotonicMs) / 1000);
	return Math.max(0, Math.floor(slaSeconds - elapsed));
}

/** 四类倒计时统一算一遍，给模板用 */
export function remainingSla(sla: S1Sla, anchor: S1ClockAnchor, localNowMs: number): S1Sla {
	return {
		escalateInSeconds: remainingSeconds(sla.escalateInSeconds, anchor, localNowMs),
		fallbackInSeconds: remainingSeconds(sla.fallbackInSeconds, anchor, localNowMs),
		claimInSeconds: remainingSeconds(sla.claimInSeconds, anchor, localNowMs),
		verifyInSeconds: remainingSeconds(sla.verifyInSeconds, anchor, localNowMs),
	};
}

/** mm:ss 或 h:mm:ss 展示 */
export function formatCountdown(seconds: number): string {
	const total = Math.max(0, Math.floor(seconds));
	const h = Math.floor(total / 3600);
	const m = Math.floor((total % 3600) / 60);
	const s = total % 60;
	const mm = String(m).padStart(2, "0");
	const ss = String(s).padStart(2, "0");
	return h > 0 ? `${h}:${mm}:${ss}` : `${mm}:${ss}`;
}

/** 卡片徽标颜色（Element Plus tag type） */
export function riskTagType(risk: S1RiskLevel): "danger" | "warning" {
	return risk === "P0" ? "danger" : "warning";
}

export function priorityTagType(priority: S1Priority): "success" | "warning" | "primary" {
	if (priority === "R1") return "success";
	if (priority === "R2") return "warning";
	return "primary";
}
