import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { beforeEach, describe, expect, it, vi } from "vitest";

const { getProposal, getReadiness, listManifests, listProposals, signProposal } = vi.hoisted(() => ({
	getProposal: vi.fn(),
	getReadiness: vi.fn(),
	listManifests: vi.fn(),
	listProposals: vi.fn(),
	signProposal: vi.fn(),
}));

vi.mock("apis/s2-proposals", async (importOriginal) => {
	const actual = await importOriginal<typeof import("apis/s2-proposals")>();
	return {
		...actual,
		getProposal: (...args: unknown[]) => getProposal(...args),
		getReadiness: (...args: unknown[]) => getReadiness(...args),
		listManifests: (...args: unknown[]) => listManifests(...args),
		listProposals: (...args: unknown[]) => listProposals(...args),
		signProposal: (...args: unknown[]) => signProposal(...args),
	};
});

import S2Drawer from "./index.vue";
import { AgentError } from "apis/agent";
import { useUserStore } from "stores/user";

function makeProposal(overrides: Record<string, unknown> = {}) {
	return {
		proposal_id: "p2-drawer-1",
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
		manifest_id: null,
		config_hash: "a".repeat(64),
		version: 1,
		...overrides,
	};
}

function mountDrawer() {
	return mount(S2Drawer, { global: { plugins: [ElementPlus] } });
}

function setRoles(roles: string[]) {
	const store = useUserStore();
	store.user = { id: 1, username: "u", roles } as never;
}

async function openDrawer(wrapper: ReturnType<typeof mountDrawer>) {
	await wrapper.find(".s2-drawer__trigger").trigger("click");
	await flushPromises();
}

describe("S2 上架提案审批抽屉", () => {
	beforeEach(() => {
		setActivePinia(createPinia());
		localStorage.clear();
		getProposal.mockReset();
	getReadiness.mockReset();
		listManifests.mockReset();
		listProposals.mockReset();
		signProposal.mockReset();
		listProposals.mockResolvedValue({ items: [makeProposal()], count: 1 });
		listManifests.mockResolvedValue({ items: [], count: 0 });
		getProposal.mockResolvedValue({ proposal: makeProposal(), signatures: [] });
	getReadiness.mockResolvedValue({
		ready: false,
		blockers: [{ code: "MANIFEST_MISSING", message: "提案未绑定证据 Manifest" }],
		proposal: {
			proposal_id: "p2-drawer-1",
			state: "PENDING_APPROVAL",
			current_revision: 1,
			manifest_id: null,
			scenario: "B",
			warehouse: "W01",
		},
		budget: { state: "NORMAL", admission: "ALLOW" },
	});
	});

	it("默认折叠，只露出触发器", () => {
		setRoles(["s1_ops"]);
		const wrapper = mountDrawer();
		expect(wrapper.find(".s2-drawer__trigger").exists()).toBe(true);
		expect(wrapper.find(".s2-drawer__panel").exists()).toBe(false);
	});

	it("展开后拉列表与详情，标题带角色与仓库", async () => {
		setRoles(["s1_ops"]);
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(listProposals).toHaveBeenCalledWith({ warehouse: "W01", scenario: "B" });
		expect(getProposal).toHaveBeenCalledWith("p2-drawer-1");
		expect(wrapper.find(".s2-drawer__panel").exists()).toBe(true);
		expect(wrapper.text()).toContain("店铺运营（owner）");
		expect(wrapper.text()).toContain("仓库 W01");
	});

	it("会签未齐时 owner 只看到驳回按钮，没有批准", async () => {
		setRoles(["s1_ops"]);
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		const labels = wrapper.findAll(".s2-drawer__actions button").map((button) => button.text());
		expect(labels).toEqual(["驳回"]);
	});

	it("s2_qa 只看到会签与质量否决，没有批准", async () => {
		setRoles(["s2_qa"]);
		getProposal.mockResolvedValue({
			proposal: makeProposal({ required_signoffs: ["s2_qa", "ckjl"] }),
			signatures: [],
		});
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		const labels = wrapper.findAll(".s2-drawer__actions button").map((button) => button.text());
		expect(labels).toEqual(["会签", "质量否决"]);
		expect(labels).not.toContain("原案批准");
	});

	it("会签齐后 owner 出现两个批准动作", async () => {
		setRoles(["s1_ops"]);
		getProposal.mockResolvedValue({
			proposal: makeProposal(),
			signatures: [
				{
					proposal_id: "p2-drawer-1",
					revision: 1,
					kind: "SIGN_OFF",
					role: "ckjl",
					actor_id: "ckjl001",
					approval_seq: 1,
				},
			],
		});
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		const labels = wrapper.findAll(".s2-drawer__actions button").map((button) => button.text());
		expect(labels).toContain("原案批准");
		expect(labels).toContain("修订批准");
	});

	it("无 S2 角色时给出提示且没有动作按钮", async () => {
		setRoles(["insp_read"]);
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(wrapper.findAll(".s2-drawer__actions button")).toHaveLength(0);
		expect(wrapper.text()).toContain("当前账号没有 S2 审批角色");
	});

	it("403 时展示无权访问文案而不是空白", async () => {
		setRoles(["s1_ops"]);
		listProposals.mockRejectedValue(new AgentError("forbidden", 403));
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(wrapper.text()).toContain("当前角色无权访问 S2 提案抽屉");
	});

	it("503 时展示 PG 未就绪文案", async () => {
		setRoles(["s1_ops"]);
		listProposals.mockRejectedValue(new AgentError("unavailable", 503));
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(wrapper.text()).toContain("PG 存储未就绪");
	});

	it("点击会签会调用签章接口并刷新", async () => {
		setRoles(["ckjl"]);
		const proposal = makeProposal();
		listProposals.mockResolvedValue({ items: [proposal], count: 1 });
		getProposal.mockResolvedValue({ proposal, signatures: [] });
		signProposal.mockResolvedValue({ proposal, signature: {}, replayed: false });
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		await wrapper.find(".s2-drawer__actions button").trigger("click");
		await flushPromises();

		expect(signProposal).toHaveBeenCalledWith(
			"p2-drawer-1",
			expect.objectContaining({ kind: "SIGN_OFF", role: "ckjl", revision: 1 }),
		);
		expect(listProposals).toHaveBeenCalledTimes(2);
	});
	it("详情里展示放行预检与缺口清单", async () => {
		setRoles(["s1_ops"]);
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(getReadiness).toHaveBeenCalledWith("p2-drawer-1");
		const rendered = wrapper.text();
		expect(rendered).toContain("放行预检（live）");
		expect(rendered).toContain("还差 1 项");
		expect(rendered).toContain("MANIFEST_MISSING");
		expect(rendered).toContain("预算 NORMAL");
	});

	it("预检未取到时退回占位且仍可审批", async () => {
		setRoles(["s1_ops"]);
		getReadiness.mockRejectedValue(new AgentError("boom", 503));
		const wrapper = mountDrawer();
		await openDrawer(wrapper);

		expect(wrapper.text()).toContain("未取到预检结果");
		expect(wrapper.text()).toContain("驳回");
	});

});
