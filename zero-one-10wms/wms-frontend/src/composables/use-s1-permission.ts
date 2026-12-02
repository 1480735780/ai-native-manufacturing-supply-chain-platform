/**
 * S1 动作级权限判定（前端体验层）。
 *
 * 背景（设计文档 v2.3-rc1 §6.5 第 3 条）：全站 `use-permission.ts` 的 `WRITABLE_ROLES`
 * 是「页面能不能写」的粗粒度白名单，**不得扩大**去表达 S1 的动作权限——S1 的动作权限是
 * 逐动作的：`TTL_RELEASE` 归 s1_ops，`OUTSOURCE_CALL` 归 s1_sup，`CUSTOMER_NOTICE` 归 s1_cs，
 * `GRAY_SPECIAL_RELEASE` 甚至禁止任何自动或兜底调用，只能人工。
 *
 * 这里只做「按钮该不该显示／点击该不该提示无权限」，**不是鉴权**：
 * 真实边界在后端 `@S1HardAuthorize` 与网关，绕过前端也拿不到执行票据。
 *
 * 口径：
 *  1. 无角色 → 全部动作不可用（失败关闭，与 `use-permission.ts` 一致）；
 *  2. 角色名规范化（去空白、小写）后再比对，兼容 `s1_ops` / `S1_OPS` / ` s1_ops `；
 *  3. 未登记的动作 → 不可用（新增动作必须显式登记，避免默认放行）；
 *  4. 人工专用动作（`MANUAL_ONLY_ACTIONS`）永远返回不可用，前端也不提供按钮——
 *     它们由人工在既有业务页面操作，不能出现在 Agent 发起路径上。
 */

import { computed } from "vue";
import { usePermission } from "@/composables/use-permission";

/** 动作码 → 允许触发的角色（与后端 `@S1HardAuthorize(roles = {...})` 对齐） */
export const S1_ACTION_ROLES: Record<string, readonly string[]> = {
	// j7
	OUTSOURCE_CALL: ["s1_sup", "ckjl"],
	TASK_REASSIGN: ["s1_sup"],
	WAVE_DEFER: ["s1_sup"],
	ORDER_SPLIT: ["s1_sup", "ckjl"],
	GRAY_HOLD: ["s1_sup", "s1_fallback"],
	// j6
	TTL_RELEASE: ["s1_ops", "ckjl"],
	TTL_PROMO_LOCK: ["s1_ops", "ckjl"],
	TTL_RESTORE: ["s1_ops", "ckjl"],
	GRAY_CLEARANCE_TRANSFER: ["s1_sup"],
	LOW_TRUST_CREATE_CHECK: ["s1_ldr"],
	LOW_TRUST_TEMP_LOCK: ["s1_ldr"],
	// j2-msgmw
	CUSTOMER_NOTICE: ["s1_cs"],
	OWNER_CLEARANCE_NOTICE: ["s1_ops"],
	// wms-agent
	STALL_IT_ESCALATE: ["s1_sup"],
};

/**
 * 人工专用动作：设计文档 §6.5 明文「禁自动/兜底」，只允许人工在业务页面执行。
 * 它们不出现在 S1_ACTION_ROLES 里，任何角色都无法通过本模块触发。
 */
export const MANUAL_ONLY_ACTIONS: readonly string[] = ["GRAY_SPECIAL_RELEASE"];

function normalizeRole(role: any): string {
	return String(role ?? "")
		.trim()
		.toLowerCase();
}

function normalizeRoles(roles: string[] | null | undefined): string[] {
	return (Array.isArray(roles) ? roles : []).map(normalizeRole).filter(Boolean);
}

/** 该动作是否属于「只能人工」 */
export function isManualOnlyAction(action: any): boolean {
	return MANUAL_ONLY_ACTIONS.includes(String(action ?? "").trim());
}

/** 该动作是否已登记（未登记 = 不可用） */
export function isKnownAction(action: any): boolean {
	return Object.prototype.hasOwnProperty.call(S1_ACTION_ROLES, String(action ?? "").trim());
}

/**
 * 纯函数判定：当前角色能否触发该动作。
 * - 无角色 / 未登记动作 / 人工专用动作 → false
 * - 命中该动作的角色白名单 → true
 */
export function canDoS1Action(action: any, roles: string[] | null | undefined): boolean {
	const code = String(action ?? "").trim();
	if (!code || isManualOnlyAction(code) || !isKnownAction(code)) return false;
	const granted = S1_ACTION_ROLES[code] ?? [];
	const mine = new Set(normalizeRoles(roles));
	if (mine.size === 0) return false;
	return granted.some((role) => mine.has(normalizeRole(role)));
}

/** 当前角色可触发的全部动作码（按登记顺序） */
export function s1ActionsFor(roles: string[] | null | undefined): string[] {
	return Object.keys(S1_ACTION_ROLES).filter((code) => canDoS1Action(code, roles));
}

/** 组件内使用的组合式：角色来自 `usePermission()`，只读派生，不写全局状态 */
export function useS1Permission() {
	const { roles } = usePermission();

	const actions = computed<string[]>(() => s1ActionsFor(roles.value));

	function can(action: any): boolean {
		return canDoS1Action(action, roles.value);
	}

	return { roles, actions, can, isManualOnly: isManualOnlyAction };
}
