import { describe, expect, it } from "vitest";

import {
	MANUAL_ONLY_ACTIONS,
	S1_ACTION_ROLES,
	canDoS1Action,
	isKnownAction,
	isManualOnlyAction,
	s1ActionsFor,
} from "@/composables/use-s1-permission";

/**
 * 契约来源：《S1 每日巡检与异常自愈 Agent 代码实施设计文档 v2.3-rc1》§6.5 第 1、3 条。
 *
 * 锁死四件事：
 *  1. 动作权限是逐动作的，不能用全站 `WRITABLE_ROLES` 的粗粒度替代；
 *  2. 无角色 / 未登记动作 → 不可用（失败关闭）；
 *  3. 人工专用动作（`GRAY_SPECIAL_RELEASE`）任何角色都不可触发；
 *  4. 角色名大小写与空白不影响判定。
 */
describe("S1 动作权限：登记表本身", () => {
	it("人工专用动作不在任何角色白名单里", () => {
		for (const action of MANUAL_ONLY_ACTIONS) {
			expect(isKnownAction(action)).toBe(false);
			expect(S1_ACTION_ROLES[action]).toBeUndefined();
		}
		expect(MANUAL_ONLY_ACTIONS).toContain("GRAY_SPECIAL_RELEASE");
	});

	it("每个已登记动作至少有一个角色", () => {
		for (const [action, roles] of Object.entries(S1_ACTION_ROLES)) {
			expect(action.length).toBeGreaterThan(0);
			expect(roles.length).toBeGreaterThan(0);
		}
	});

	it("文档点名的动作全部已登记", () => {
		for (const action of [
			"OUTSOURCE_CALL",
			"TASK_REASSIGN",
			"WAVE_DEFER",
			"ORDER_SPLIT",
			"GRAY_HOLD",
			"TTL_RELEASE",
			"TTL_PROMO_LOCK",
			"GRAY_CLEARANCE_TRANSFER",
			"LOW_TRUST_CREATE_CHECK",
			"LOW_TRUST_TEMP_LOCK",
			"CUSTOMER_NOTICE",
			"OWNER_CLEARANCE_NOTICE",
			"STALL_IT_ESCALATE",
		]) {
			expect(isKnownAction(action)).toBe(true);
		}
	});
});

describe("S1 动作权限：canDoS1Action", () => {
	it("无角色时全部拒绝（失败关闭）", () => {
		expect(canDoS1Action("TTL_RELEASE", [])).toBe(false);
		expect(canDoS1Action("TTL_RELEASE", undefined)).toBe(false);
		expect(canDoS1Action("TTL_RELEASE", null)).toBe(false);
	});

	it("未登记动作一律拒绝，避免默认放行", () => {
		expect(canDoS1Action("UNKNOWN_ACTION", ["ckjl"])).toBe(false);
		expect(canDoS1Action("", ["ckjl"])).toBe(false);
		expect(canDoS1Action("ttl_release", ["ckjl"])).toBe(false);
	});

	it("人工专用动作任何角色都拒绝", () => {
		expect(canDoS1Action("GRAY_SPECIAL_RELEASE", ["gly"])).toBe(false);
		expect(canDoS1Action("GRAY_SPECIAL_RELEASE", ["ckjl", "s1_sup"])).toBe(false);
	});

	it("逐动作授权：运维岗不能调客户通知，客服岗不能动库存", () => {
		expect(canDoS1Action("TTL_RELEASE", ["s1_ops"])).toBe(true);
		expect(canDoS1Action("TTL_RELEASE", ["s1_cs"])).toBe(false);
		expect(canDoS1Action("CUSTOMER_NOTICE", ["s1_cs"])).toBe(true);
		expect(canDoS1Action("CUSTOMER_NOTICE", ["s1_ops"])).toBe(false);
		expect(canDoS1Action("OUTSOURCE_CALL", ["s1_sup"])).toBe(true);
		expect(canDoS1Action("OUTSOURCE_CALL", ["s1_ldr"])).toBe(false);
	});

	it("兜底身份 s1_fallback 只允许 GRAY_HOLD", () => {
		expect(canDoS1Action("GRAY_HOLD", ["s1_fallback"])).toBe(true);
		expect(canDoS1Action("TTL_RELEASE", ["s1_fallback"])).toBe(false);
		expect(canDoS1Action("GRAY_CLEARANCE_TRANSFER", ["s1_fallback"])).toBe(false);
	});

	it("大小写与空白不影响判定", () => {
		expect(canDoS1Action("TTL_RELEASE", [" S1_OPS "])).toBe(true);
		expect(canDoS1Action("CUSTOMER_NOTICE", ["S1_CS"])).toBe(true);
		expect(canDoS1Action(" TTL_RELEASE ", ["s1_ops"])).toBe(true);
	});

	it("多角色时任一命中即可", () => {
		expect(canDoS1Action("TTL_RELEASE", ["cs", "s1_ops"])).toBe(true);
		expect(canDoS1Action("TTL_RELEASE", ["cs", "cw"])).toBe(false);
	});
});

describe("S1 动作权限：s1ActionsFor", () => {
	it("按角色返回可触发动作集合", () => {
		expect(s1ActionsFor(["s1_ops"]).sort()).toEqual(
			["OWNER_CLEARANCE_NOTICE", "TTL_PROMO_LOCK", "TTL_RELEASE", "TTL_RESTORE"].sort(),
		);
		// 灰区转移归 s1_sup，运维岗不能动
		expect(s1ActionsFor(["s1_ops"])).not.toContain("GRAY_CLEARANCE_TRANSFER");
		expect(s1ActionsFor(["s1_ldr"]).sort()).toEqual(["LOW_TRUST_CREATE_CHECK", "LOW_TRUST_TEMP_LOCK"].sort());
	});

	it("仓经理 ckjl 拿到跨 j6/j7 的库存与经济动作，但拿不到客服与人工专用动作", () => {
		const actions = s1ActionsFor(["ckjl"]);
		expect(actions).toContain("OUTSOURCE_CALL");
		expect(actions).toContain("TTL_RELEASE");
		expect(actions).toContain("ORDER_SPLIT");
		expect(actions).not.toContain("CUSTOMER_NOTICE");
		expect(actions).not.toContain("GRAY_SPECIAL_RELEASE");
	});

	it("未知角色与空角色得到空集合", () => {
		expect(s1ActionsFor(["xyz"])).toEqual([]);
		expect(s1ActionsFor([])).toEqual([]);
	});

	it("人工专用动作永远不出现在可触发集合里", () => {
		for (const roles of [["gly"], ["ckjl"], ["s1_sup"], ["admin"]]) {
			expect(s1ActionsFor(roles)).not.toContain("GRAY_SPECIAL_RELEASE");
		}
	});

	it("isManualOnlyAction 只对登记的人工专用动作返回 true", () => {
		expect(isManualOnlyAction("GRAY_SPECIAL_RELEASE")).toBe(true);
		expect(isManualOnlyAction("TTL_RELEASE")).toBe(false);
		expect(isManualOnlyAction("")).toBe(false);
	});
});
