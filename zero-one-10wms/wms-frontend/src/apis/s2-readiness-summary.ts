/**
 * S2 审批就绪汇总（F-140 `GET /agent/s2/readiness/summary`）。
 *
 * 只读：这个端点回答「今天卡在哪」，不提供任何批准/执行动作——批准仍走
 * `s2-proposals` 的签名接口，执行由后端闸门控制。
 */
import { agentHttp, AgentEnvelope, normalizeAgentError, unwrapAgentEnvelope } from "./agent";

export interface S2ReadinessBlocker {
	code: string;
	message: string;
}

export interface S2ReadinessItem {
	proposal_id: string;
	action_code: string;
	state: string;
	ready: boolean;
	blockers: S2ReadinessBlocker[];
}

export interface S2ReadinessBudget {
	scenario: string;
	state: string;
	admission?: Record<string, string>;
}

export interface S2ReadinessSummary {
	evaluated: number;
	ready: number;
	blocked: number;
	stale_active: number;
	counts: Record<string, number>;
	blocked_examples: S2ReadinessItem[];
	budget?: S2ReadinessBudget;
}

export interface ReadinessQuery {
	warehouse: string;
	scenario?: string;
	limit?: number;
}

/** 缺口码 → 展示用短名（`SIGNOFFS_MISSING:s1_ldr` → `SIGNOFFS_MISSING`）。
 *
 * 只在「前缀是纯大写标识符」时才折叠：`BUDGET_{'B':'DEGRADE','C':'DEGRADE'}` 里也有冒号，
 * 但那是字典字面量，按冒号切会切出一个 `BUDGET_{'B'` 这种没有意义的桶。
 */
export function blockerBucket(code: string): string {
	const index = code.indexOf(":");
	if (index > 0 && /^[A-Z][A-Z_]*$/.test(code.slice(0, index))) {
		return code.slice(0, index);
	}
	return code;
}

/** 把 `counts` 按数量降序排成数组，便于稳定渲染。 */
export function sortedCounts(counts: Record<string, number>): Array<[string, number]> {
	return Object.entries(counts).sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]));
}

export async function getReadinessSummary(query: ReadinessQuery): Promise<S2ReadinessSummary> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S2ReadinessSummary>>(
			"/agent/s2/readiness/summary",
			{ params: query },
		);
		return unwrapAgentEnvelope(response.data);
	} catch (error) {
		throw normalizeAgentError(error);
	}
}
