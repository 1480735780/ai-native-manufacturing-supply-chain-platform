import { describe, expect, it } from "vitest";

import { AgentError } from "./agent";

import {
	allowedActions,
	isTerminalState,
	normalizeS2Error,
	primaryS2Role,
	resolveS2Roles,
	S2_ACTION_LABEL,
	S2_ROLE_LABEL,
	S2_STATE_LABEL,
	type S2Proposal,
	type S2Signature,
} from "./s2-proposals";

function proposal(overrides: Partial<S2Proposal> = {}): S2Proposal {
	return {
		proposal_id: "p2-1",
		warehouse: "W01",
		scenario: "B",
		action_code: "SPECIAL_ACCEPT",
		state: "PENDING_APPROVAL",
		current_revision: 1,
		selected_option_id: null,
		selected_revision: null,
		owner_role: "s1_ops",
		required_signoffs: ["ckjl"],
		veto_roles: ["s2_qa"],
		config_hash: "a".repeat(64),
		version: 1,
		...overrides,
	};
}

function signature(overrides: Partial<S2Signature> = {}): S2Signature {
	return {
		proposal_id: "p2-1",
		revision: 1,
		kind: "SIGN_OFF",
		role: "ckjl",
		actor_id: "u1",
		approval_seq: 1,
		...overrides,
	};
}

describe("S2 提案数据层：角色与动作", () => {
	it("按治理优先级解析多角色，且只保留审批角色", () => {
		expect(resolveS2Roles(["s1_ops", "s2_qa", "gly", "insp_read"])).toEqual(["gly", "s1_ops", "s2_qa"]);
		expect(resolveS2Roles(undefined)).toEqual([]);
	});

	it("展示角色优先取非质量角色", () => {
		expect(primaryS2Role(["s2_qa", "s1_ops"])).toBe("s1_ops");
		expect(primaryS2Role(["s2_qa"])).toBe("s2_qa");
		expect(primaryS2Role([])).toBeNull();
	});

	it("终态与 EXECUTING 一律无可用动作", () => {
		const sigs = [signature()];
		expect(isTerminalState("EXECUTED")).toBe(true);
		expect(isTerminalState("PENDING_APPROVAL")).toBe(false);
		for (const state of ["EXECUTING", "EXECUTED", "REJECTED", "VETOED", "EXPIRED"] as const) {
			expect(allowedActions(proposal({ state }), sigs, "s1_ops")).toEqual([]);
		}
	});

	it("会签未齐时 owner 不能批准，但可驳回；会签角色可会签", () => {
		const withoutSignoff = allowedActions(proposal(), [], "s1_ops");
		expect(withoutSignoff).toEqual(["REJECT"]);

		const signoff = allowedActions(proposal(), [], "ckjl");
		expect(signoff).toEqual(["SIGN_OFF"]);

		const ready = allowedActions(proposal(), [signature()], "s1_ops");
		expect(ready).toContain("APPROVE_AS_IS");
		expect(ready).toContain("APPROVE_MODIFIED");
	});

	it("s2_qa 只能会签与质量否决，永远没有批准", () => {
		const qa = allowedActions(proposal({ required_signoffs: ["s2_qa", "ckjl"] }), [], "s2_qa");
		expect(qa).toEqual(["SIGN_OFF", "VETO"]);
		expect(qa).not.toContain("APPROVE_AS_IS");

		const signed = allowedActions(proposal({ required_signoffs: ["s2_qa"] }), [signature({ role: "s2_qa" })], "s2_qa");
		expect(signed).toEqual(["VETO"]);
	});

	it("修订后的旧会签不算数", () => {
		const stale = signature({ revision: 1, superseded_at: "2026-12-04T00:00:00Z" });
		const current = proposal({ current_revision: 2 });
		expect(allowedActions(current, [stale], "s1_ops")).toEqual(["REJECT"]);
	});

	it("错误映射给出可读文案", () => {
		expect(normalizeS2Error(new AgentError("x", 403)).message).toBe("当前角色无权访问 S2 提案抽屉");
		expect(normalizeS2Error(new AgentError("x", 401)).message).toBe("登录已失效，请重新登录");
		expect(normalizeS2Error(new AgentError("x", 503)).message).toContain("PG 存储未就绪");
	});

	it("标签表覆盖状态、角色与动作码", () => {
		expect(S2_STATE_LABEL.PENDING_APPROVAL).toBe("待审批");
		expect(S2_ROLE_LABEL.s2_qa).toBe("质量会签");
		expect(S2_ACTION_LABEL.RELOCATE_THEN_PUTAWAY).toBe("移库后上架");
	});
});
