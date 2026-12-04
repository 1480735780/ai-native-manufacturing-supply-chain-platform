import { agentHttp, AgentError, normalizeAgentError, unwrapAgentEnvelope, type AgentEnvelope } from "./agent";

/**
 * S2 入库预约与上架 Agent · 提案审批抽屉的数据层
 *
 * 对接 F-131 的 `/agent/s2/*`：
 * - `GET  /agent/s2/manifests?warehouse&scenario&limit`  证据 Manifest 只读列表（A1/B/C）
 * - `GET  /agent/s2/manifests/{id}`                      Manifest 详情
 * - `GET  /agent/s2/proposals?warehouse&scenario&state`  提案列表
 * - `GET  /agent/s2/proposals/{id}`                      提案详情 + 签章历史
 * - `POST /agent/s2/proposals/{id}/signatures`           会签 / 批准 / 否决
 * - `POST /agent/s2/proposals/{id}/revisions`            追加修订（本抽屉不暴露）
 *
 * 权限边界在后端：服务令牌与无 S2 角色一律 403；本层只把 403 翻译成可展示文案。
 * 抽屉不放行执行（`EXECUTING` 及之后），也不切 live。
 */

/** 六个可审批角色（与 `app/s2/proposals.py` 的 APPROVAL_ROLES 一致） */
export type S2ApprovalRole = "s1_ops" | "s1_ldr" | "s1_sup" | "ckjl" | "gly" | "s2_qa";

/** 提案状态（十态） */
export type S2ProposalState =
	| "PENDING_APPROVAL"
	| "APPROVED"
	| "REJECTED"
	| "VETOED"
	| "EXECUTING"
	| "EXECUTED"
	| "PARTIALLY_EXECUTED"
	| "FAILED"
	| "EXPIRED"
	| "STALE";

/** 签章种类 */
export type S2SignatureKind = "SIGN_OFF" | "APPROVE_AS_IS" | "APPROVE_MODIFIED" | "REJECT" | "VETO";

export interface S2Proposal {
	proposal_id: string;
	warehouse: string;
	scenario: "B" | "C";
	action_code: string;
	state: S2ProposalState;
	current_revision: number;
	selected_option_id: string | null;
	selected_revision: number | null;
	owner_role: string;
	owner_actor_id?: string | null;
	required_signoffs?: string[];
	veto_roles?: string[];
	manifest_id?: string | null;
	snapshot_token?: string;
	config_hash: string;
	subject?: Record<string, unknown>;
	version: number;
	created_at?: string | null;
	expires_at?: string | null;
}

export interface S2Signature {
	signature_id?: string;
	proposal_id: string;
	revision: number;
	kind: S2SignatureKind;
	role: string;
	actor_id: string;
	option_id?: string | null;
	reason_code?: string | null;
	reason_detail?: string | null;
	approval_seq: number;
	precondition_hash?: string | null;
	created_at?: string | null;
	superseded_at?: string | null;
}

export interface S2Manifest {
	manifest_id: string;
	warehouse: string;
	scenario: "A1" | "B" | "C";
	tick_at: string;
	policy_version?: string | null;
	policy_hash?: string | null;
	index_hash?: string | null;
	source_count?: number;
	source_refs?: unknown;
	captured_by?: string | null;
}

/** 角色 → 中文名（与 Nacos `s2.roles` 声明同一口径） */
export const S2_ROLE_LABEL: Record<S2ApprovalRole, string> = {
	s1_ops: "店铺运营（owner）",
	s1_ldr: "仓管班组长",
	s1_sup: "调度主管",
	ckjl: "仓经理",
	gly: "管理员兜底",
	s2_qa: "质量会签",
};

/** 提案状态 → 中文 */
export const S2_STATE_LABEL: Record<string, string> = {
	PENDING_APPROVAL: "待审批",
	APPROVED: "已批准",
	REJECTED: "已驳回",
	VETOED: "质量否决",
	EXECUTING: "执行中",
	EXECUTED: "已执行",
	PARTIALLY_EXECUTED: "部分执行",
	FAILED: "执行失败",
	EXPIRED: "已超时",
	STALE: "已失效",
};

/** 签章种类 → 中文 */
export const S2_SIGNATURE_LABEL: Record<string, string> = {
	SIGN_OFF: "会签",
	APPROVE_AS_IS: "原案批准",
	APPROVE_MODIFIED: "修订批准",
	REJECT: "驳回",
	VETO: "质量否决",
};

/** 动作码 → 中文 */
export const S2_ACTION_LABEL: Record<string, string> = {
	SPECIAL_ACCEPT: "特采放行",
	REJECT_RETURN: "拒收退回",
	SUBOPTIMAL_ZONE_PUTAWAY: "次优库位上架",
	SPLIT_PUTAWAY: "拆批上架",
	MIXED_ZONE_PUTAWAY: "混区上架",
	RELOCATE_THEN_PUTAWAY: "移库后上架",
};

/** 终态（不再接受任何签章） */
const TERMINAL_STATES: readonly S2ProposalState[] = [
	"EXECUTED",
	"PARTIALLY_EXECUTED",
	"FAILED",
	"REJECTED",
	"VETOED",
	"EXPIRED",
	"STALE",
];

/** 从登录用户的 roles 里解出 S2 审批角色；多角色按「管理员 > 仓经理 > 主管 > 班组 > 运营 > 质量」取最高 */
export const S2_ROLE_ORDER: readonly S2ApprovalRole[] = ["gly", "ckjl", "s1_sup", "s1_ldr", "s1_ops", "s2_qa"];

export function resolveS2Roles(roles: readonly string[] | undefined | null): S2ApprovalRole[] {
	if (!roles) {
		return [];
	}
	const lowered = new Set(roles.map((role) => role.toLowerCase()));
	return S2_ROLE_ORDER.filter((role) => lowered.has(role));
}

/** 展示用：优先展示可审批角色 */
export function primaryS2Role(roles: readonly string[] | undefined | null): S2ApprovalRole | null {
	const resolved = resolveS2Roles(roles);
	if (resolved.length === 0) {
		return null;
	}
	// 质量角色优先级最低：同一账号既是运营又是质量时按运营展示，签章种类另由按钮决定
	return resolved.find((role) => role !== "s2_qa") ?? "s2_qa";
}

export function isTerminalState(state: string): boolean {
	return TERMINAL_STATES.includes(state as S2ProposalState);
}

/**
 * 当前账号对某提案可执行的动作
 *
 * 规则（与后端 `assert_new_signature` / `assert_can_approve` 对齐，前端只做按钮可见性）：
 * - 终态：无动作；
 * - `s2_qa`：`SIGN_OFF`（若在 required_signoffs 内）与 `VETO`；
 * - 其它角色：`SIGN_OFF`（若在 required_signoffs 内）；owner 角色可在“会签齐”后 `APPROVE_*`；
 * - 任何角色对 `EXECUTING` 都不能再签。
 */
export function allowedActions(
	proposal: Pick<S2Proposal, "state" | "owner_role" | "required_signoffs" | "current_revision">,
	signatures: readonly S2Signature[],
	role: S2ApprovalRole | null,
): S2SignatureKind[] {
	if (!role || isTerminalState(proposal.state) || proposal.state === "EXECUTING") {
		return [];
	}
	const actions: S2SignatureKind[] = [];
	const effective = signatures.filter(
		(signature) => !signature.superseded_at && signature.revision === proposal.current_revision,
	);
	const signedOff = new Set(
		effective.filter((signature) => signature.kind === "SIGN_OFF").map((signature) => signature.role),
	);
	const needs = (proposal.required_signoffs ?? []).filter((code) => !signedOff.has(code));

	if (needs.includes(role)) {
		actions.push("SIGN_OFF");
	}
	if (role === "s2_qa") {
		actions.push("VETO");
		return actions;
	}
	if (role === proposal.owner_role && proposal.state === "PENDING_APPROVAL" && needs.length === 0) {
		actions.push("APPROVE_AS_IS", "APPROVE_MODIFIED");
	}
	// owner 可驳回以撤回提案；纯会签角色只做会签（避免把「会签」和「驳回」两种语义混在一个按钮里）
	const signerOnly = needs.includes(role) && role !== proposal.owner_role;
	if (!signerOnly) {
		actions.push("REJECT");
	}
	return actions;
}

export class S2DrawerError extends AgentError {
	constructor(message: string, code?: number) {
		super(message, code);
		this.name = "S2DrawerError";
	}
}

function unwrap<T>(payload: AgentEnvelope<T> | null | undefined, fallback: string): T {
	if (!payload) {
		throw new S2DrawerError(`${fallback}：服务未返回内容`);
	}
	if (payload.code !== 10000) {
		throw new S2DrawerError(payload.message || `${fallback}失败`, payload.code);
	}
	if (payload.data === null || payload.data === undefined) {
		throw new S2DrawerError(`${fallback}：服务未返回数据`, payload.code);
	}
	return payload.data;
}

export function normalizeS2Error(error: unknown): S2DrawerError {
	if (error instanceof S2DrawerError) {
		return error;
	}
	const normalized = normalizeAgentError(error);
	if (normalized.code === 403) {
		return new S2DrawerError("当前角色无权访问 S2 提案抽屉", 403);
	}
	if (normalized.code === 401) {
		return new S2DrawerError("登录已失效，请重新登录", 401);
	}
	if (normalized.code === 503) {
		return new S2DrawerError("S2 提案服务暂不可用（PG 存储未就绪）", 503);
	}
	return new S2DrawerError(normalized.message, normalized.code);
}

export interface S2ListResult<T> {
	items: T[];
	count: number;
}

export async function listProposals(params: {
	warehouse: string;
	scenario: "B" | "C";
	state?: string;
	limit?: number;
}): Promise<S2ListResult<S2Proposal>> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S2ListResult<S2Proposal>>>("/agent/s2/proposals", {
			params: { ...params, limit: params.limit ?? 50 },
		});
		return unwrap(response.data, "S2 提案列表");
	} catch (error) {
		throw normalizeS2Error(error);
	}
}

export async function getProposal(
	proposalId: string,
): Promise<{ proposal: S2Proposal; signatures: S2Signature[] }> {
	try {
		const response = await agentHttp.get<AgentEnvelope<{ proposal: S2Proposal; signatures: S2Signature[] }>>(
			`/agent/s2/proposals/${encodeURIComponent(proposalId)}`,
		);
		return unwrap(response.data, "S2 提案详情");
	} catch (error) {
		throw normalizeS2Error(error);
	}
}

export async function listManifests(params: {
	warehouse: string;
	scenario: "A1" | "B" | "C";
	limit?: number;
}): Promise<S2ListResult<S2Manifest>> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S2ListResult<S2Manifest>>>("/agent/s2/manifests", {
			params: { ...params, limit: params.limit ?? 20 },
		});
		return unwrap(response.data, "S2 Manifest 列表");
	} catch (error) {
		throw normalizeS2Error(error);
	}
}

export interface S2ReadinessBlocker {
	code: string;
	message: string;
}

export interface S2Readiness {
	ready: boolean;
	blockers: S2ReadinessBlocker[];
	proposal: {
		proposal_id: string;
		state: string | null;
		current_revision: number | null;
		manifest_id: string | null;
		scenario: string | null;
		warehouse: string | null;
	};
	budget: { state: string | null; admission: string | null };
}

/**
 * live 放行预检（只读）：回答「还差什么」，不改任何状态。
 *
 * 注意：`ready === true` 只是说静态条件齐了，**不代表可以执行**——真正的
 * 放行闸门在服务端 `assert_live_ready` 与 Java 侧的 `decision_status`。
 */
export async function getReadiness(proposalId: string): Promise<S2Readiness> {
	try {
		const response = await agentHttp.get<AgentEnvelope<S2Readiness>>(
			`/agent/s2/proposals/${encodeURIComponent(proposalId)}/readiness`,
		);
		return unwrap(response.data, "S2 放行预检");
	} catch (error) {
		throw normalizeS2Error(error);
	}
}

export async function signProposal(
	proposalId: string,
	body: {
		kind: S2SignatureKind;
		role?: S2ApprovalRole;
		revision?: number;
		option_id?: string | null;
		reason_code?: string | null;
		reason_detail?: string | null;
	},
): Promise<{ proposal: S2Proposal; signature: S2Signature; replayed?: boolean }> {
	try {
		const response = await agentHttp.post<
			AgentEnvelope<{ proposal: S2Proposal; signature: S2Signature; replayed?: boolean }>
		>(`/agent/s2/proposals/${encodeURIComponent(proposalId)}/signatures`, {
			kind: body.kind,
			role: body.role,
			revision: body.revision,
			option_id: body.option_id ?? null,
			reason_code: body.reason_code ?? null,
			reason_detail: body.reason_detail ?? null,
		});
		return unwrap(response.data, "S2 签章");
	} catch (error) {
		throw normalizeS2Error(error);
	}
}
