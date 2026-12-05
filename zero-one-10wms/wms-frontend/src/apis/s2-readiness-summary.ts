/**
 * S2 审批就绪汇总（F-140 `GET /agent/s2/readiness/summary`）。
 *
 * 只读：这个端点回答「今天卡在哪」，不提供任何批准/执行动作——批准仍走
 * `s2-proposals` 的签名接口，执行由后端闸门控制。
 *
 * 类型与后端 `wms-agent/app/s2/router.py` 的 `readiness_summary` 逐字段对齐。
 * 解包后由 `assertReadinessSummary` 校验形状：结构不符直接报错，宁可显示错误提示，
 * 也不把数组下标和原始对象渲染成看板。
 */
import { AgentError, agentHttp, AgentEnvelope, normalizeAgentError, unwrapAgentEnvelope } from "./agent";

/** 预算档位（`app/s2/budget.py` 的 `GuardState`），同一桶内只升不降。 */
export type S2GuardState = "NORMAL" | "WARN" | "DEGRADE_C" | "DEGRADED_RULE_ONLY";

/** 本场景的准入：`DEGRADE` 表示当日不再放行新调用。 */
export type S2Admission = "ALLOW" | "DEGRADE";

const GUARD_STATES: readonly S2GuardState[] = ["NORMAL", "WARN", "DEGRADE_C", "DEGRADED_RULE_ONLY"];
const ADMISSIONS: readonly S2Admission[] = ["ALLOW", "DEGRADE"];

/** 一个缺口桶（冒号后的实例参数已由后端折叠）与命中的提案数。 */
export interface S2ReadinessCount {
	code: string;
	proposals: number;
}

/** 一条缺口示例：只带桶名，逐条原因要到抽屉里看单条预检。 */
export interface S2ReadinessExample {
	proposal_id: string;
	state: string;
	buckets: string[];
}

/** 查询场景的当日预算桶；未开桶时 `state` / `admission` 均为 null。 */
export interface S2ReadinessBudget {
	state: S2GuardState | null;
	admission: S2Admission | null;
}

export interface S2ReadinessSummary {
	warehouse: string;
	scenario: string;
	evaluated: number;
	ready: number;
	blocked: number;
	stale_active: number;
	/** 已按提案数降序、同数按桶名升序 */
	counts: S2ReadinessCount[];
	/** 最多 5 条 */
	blocked_examples: S2ReadinessExample[];
	budget: S2ReadinessBudget;
}

export interface ReadinessQuery {
	warehouse: string;
	scenario?: string;
	limit?: number;
}

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** 校验后端返回结构，不符即抛 `AgentError`（由页面显示为错误提示）。 */
export function assertReadinessSummary(payload: unknown): S2ReadinessSummary {
	const reject = (detail: string): never => {
		throw new AgentError(`就绪汇总返回结构不符合契约：${detail}`);
	};

	if (!isRecord(payload)) reject("data 不是对象");
	for (const key of ["warehouse", "scenario"] as const) {
		if (typeof payload[key] !== "string") reject(`${key} 应为字符串`);
	}
	for (const key of ["evaluated", "ready", "blocked", "stale_active"] as const) {
		if (typeof payload[key] !== "number") reject(`${key} 应为数字`);
	}

	if (!Array.isArray(payload.counts)) reject("counts 应为数组");
	for (const [index, item] of payload.counts.entries()) {
		if (!isRecord(item) || typeof item.code !== "string" || !item.code || typeof item.proposals !== "number") {
			reject(`counts[${index}] 应为 { code, proposals }`);
		}
	}

	if (!Array.isArray(payload.blocked_examples)) reject("blocked_examples 应为数组");
	for (const [index, item] of payload.blocked_examples.entries()) {
		if (
			!isRecord(item) ||
			typeof item.proposal_id !== "string" ||
			typeof item.state !== "string" ||
			!Array.isArray(item.buckets) ||
			!item.buckets.every((bucket) => typeof bucket === "string")
		) {
			reject(`blocked_examples[${index}] 应为 { proposal_id, state, buckets[] }`);
		}
	}

	if (!isRecord(payload.budget)) reject("budget 应为对象");
	const { state, admission } = payload.budget;
	if (state !== null && !GUARD_STATES.includes(state as S2GuardState)) {
		reject(`budget.state 非法：${String(state)}`);
	}
	if (admission !== null && !ADMISSIONS.includes(admission as S2Admission)) {
		reject("budget.admission 应为本场景的 ALLOW / DEGRADE 或 null");
	}

	return payload as unknown as S2ReadinessSummary;
}

/** 把 `counts` 按提案数降序、同数按桶名升序排成新数组（后端已排序，这里只保证稳定渲染）。 */
export function sortedCounts(counts: S2ReadinessCount[]): S2ReadinessCount[] {
	return [...counts].sort((a, b) => b.proposals - a.proposals || a.code.localeCompare(b.code));
}

export async function getReadinessSummary(query: ReadinessQuery): Promise<S2ReadinessSummary> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S2ReadinessSummary>>("/agent/s2/readiness/summary", {
			params: query,
		});
		return assertReadinessSummary(unwrapAgentEnvelope(response.data));
	} catch (error) {
		throw normalizeAgentError(error);
	}
}
