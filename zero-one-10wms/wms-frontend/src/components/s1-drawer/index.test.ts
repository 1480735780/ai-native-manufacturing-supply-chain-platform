import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const { fetchDrawerFeed } = vi.hoisted(() => ({ fetchDrawerFeed: vi.fn() }));

vi.mock("apis/s1-drawer", async (importOriginal) => {
	const actual = await importOriginal<typeof import("apis/s1-drawer")>();
	return { ...actual, fetchDrawerFeed: (...args: unknown[]) => fetchDrawerFeed(...args) };
});

import S1Drawer from "./index.vue";
import { useUserStore } from "stores/user";

const NOW = "2026-11-28T12:00:00+00:00";

/**
 * 组件用 performance.now() 做倒计时锚点，而 vitest 假定时器默认会连 performance 一起冻结，
 * 导致 setInterval 推进后倒计时纹丝不动。这里只假 setTimeout/setInterval/Date，
 * performance.now() 由测试手动控制（spy 必须在 useFakeTimers 之后创建，否则会被 fake-timers 替换掉的 performance 对象绕过）。
 */
let perfNow = 0;
let perfSpy: ReturnType<typeof vi.spyOn> | null = null;

function makeFeed(cards: unknown[], overrides: Record<string, unknown> = {}) {
	return { serverNow: NOW, warehouse: "W01", pollAfterSeconds: 20, hasMore: false, cards, ...overrides };
}

function makeCard(overrides: Record<string, unknown> = {}) {
	return {
		cardId: "c-1",
		cardType: "STALL_LEADER",
		riskLevel: "P0",
		priority: "R1",
		ownerRole: "s1_ldr",
		state: "PENDING_ACTION",
		title: "节点作业异常停摆，请现场排查",
		summary: "复核人：张三",
		teamCode: "TEAM-1",
		cusCode: null,
		snapshotSummary: { tickAt: "2026-11-28T11:55:00+00:00", policyVersion: "v1" },
		sla: { escalateInSeconds: 600, fallbackInSeconds: null, claimInSeconds: 300, verifyInSeconds: null },
		...overrides,
	};
}

function mountDrawer() {
	return mount(S1Drawer, { global: { plugins: [ElementPlus] } });
}

function setRoles(roles: string[]) {
	const store = useUserStore();
	store.user = { id: 1, username: "u", roles } as never;
}

describe("S1 形态 B 右侧抽屉", () => {
	beforeEach(() => {
		setActivePinia(createPinia());
		localStorage.clear();
		fetchDrawerFeed.mockReset();
		perfNow = 0;
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "setInterval", "clearInterval", "Date"] });
		perfSpy = vi.spyOn(performance, "now").mockImplementation(() => perfNow);
	});

	afterEach(() => {
		perfSpy?.mockRestore();
		perfSpy = null;
		vi.useRealTimers();
	});

	it("默认折叠：只有开关，不发请求；点开后拉 feed 并按 pollAfterSeconds 续轮", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		const wrapper = mountDrawer();
		expect(wrapper.find(".s1-drawer__panel").exists()).toBe(false);
		expect(fetchDrawerFeed).not.toHaveBeenCalled();

		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();

		expect(wrapper.find(".s1-drawer__panel").exists()).toBe(true);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
		expect(wrapper.findAll(".s1-card")).toHaveLength(1);

		await vi.advanceTimersByTimeAsync(20_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(2);
	});

	it("关闭抽屉后停止轮询与走秒", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		await wrapper.find(".s1-drawer__tools button:last-child").trigger("click");
		expect(wrapper.find(".s1-drawer__panel").exists()).toBe(false);

		await vi.advanceTimersByTimeAsync(60_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
	});

	it("角色决定标题：班组长 / 管理层 / 无角色", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		setRoles(["s1_ldr"]);
		const leader = mountDrawer();
		await leader.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(leader.find(".s1-drawer__title").text()).toBe("班组 · 现场排查抽屉");
		expect(leader.text()).toContain("班组 TEAM-1");
		leader.unmount();

		setRoles(["gly"]);
		const manager = mountDrawer();
		await manager.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(manager.find(".s1-drawer__title").text()).toBe("管理层 · 异常熔断抽屉");
		manager.unmount();

		setRoles(["cg"]);
		const none = mountDrawer();
		await none.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(none.find(".s1-drawer__title").text()).toBe("S1 巡检");
		none.unmount();
	});

	it("卡片头部显示 P0/P1、R1/R2/R3 与中文卡型", async () => {
		fetchDrawerFeed.mockResolvedValue(
			makeFeed([
				makeCard(),
				makeCard({ cardId: "c-2", cardType: "ECON_CUTOFF", riskLevel: "P1", priority: "R3", state: "ESCALATED", ownerRole: "s1_sup", title: "截单切线经济账" }),
			]),
		);
		setRoles(["s1_sup"]);
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		const types = wrapper.findAll(".s1-card__type").map((node) => node.text());
		expect(types).toEqual(["节点作业异常停摆", "截单切线经济账"]);
		const badges = wrapper.findAll(".s1-card__hd .el-tag").map((node) => node.text());
		expect(badges).toContain("P0");
		expect(badges).toContain("P1");
		expect(badges).toContain("R1");
		expect(badges).toContain("R3");
	});

	it("影子卡（M1b 轴四）显式标注 DEV_FIXTURE 与只留痕提示，普通卡不标", async () => {
		fetchDrawerFeed.mockResolvedValue(
			makeFeed([
				makeCard({
					cardId: "c-shadow",
					cardType: "CLEARANCE_PROPOSAL",
					ownerRole: "s1_ops",
					state: "PENDING_ACTION",
					title: "小蓝管 已过期批次清货提案",
					cusCode: "1250",
					teamCode: null,
					plans: [
						{
							planId: "candidate",
							executable: false,
							decisionMode: "MANUAL_CONSERVATIVE",
							evidenceGrade: "DEV_FIXTURE",
							productionEvidence: false,
						},
					],
				}),
				makeCard({ cardId: "c-normal" }),
			]),
		);
		setRoles(["s1_ops"]);
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();

		const shadowTags = wrapper.findAll(".s1-card__shadow").map((node) => node.text());
		expect(shadowTags).toEqual(["影子·DEV_FIXTURE"]);
		expect(wrapper.find(".s1-card__shadow-hint").text()).toContain("MANUAL_CONSERVATIVE");
		expect(wrapper.find(".s1-card__shadow-hint").text()).toContain("非生产验收证据");
	});

	it("倒计时用 serverNow 校准：两次轮询之间本地走秒；超时后标红「已超时」", async () => {
		// 模拟真实后端：每拍按真实时间重新计算剩余秒数（而不是永远返回 600）
		fetchDrawerFeed.mockImplementation(async () =>
			makeFeed([
				makeCard({
					sla: {
						escalateInSeconds: Math.max(0, 600 - Math.floor(perfNow / 1000)),
						fallbackInSeconds: null,
						claimInSeconds: Math.max(0, 300 - Math.floor(perfNow / 1000)),
						verifyInSeconds: null,
					},
				}),
			]),
		);
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		const sla = () => wrapper.find(".s1-card__sla").text();
		expect(sla()).toContain("升级 10:00");
		expect(sla()).toContain("认领 05:00");
		// null 的 fallback / verify 不显示
		expect(sla()).not.toContain("兜底");
		expect(sla()).not.toContain("回检");

		// 走秒：interval 触发 + performance.now() 前进 1s（还没到下一次轮询）
		perfNow = 1_000;
		await vi.advanceTimersByTimeAsync(1_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
		expect(sla()).toContain("升级 09:59");

		// 第 20s 轮询刷新锚点：后端给 580，本地 0 流逝 → 仍是 580
		perfNow = 20_000;
		await vi.advanceTimersByTimeAsync(19_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(2);
		expect(sla()).toContain("升级 09:40");

		// 超时：认领 300s 先归零 → 标红；升级也归零
		perfNow = 601_000;
		await vi.advanceTimersByTimeAsync(581_000);
		expect(sla()).toContain("升级 已超时");
		expect(sla()).toContain("认领 已超时");
		expect(wrapper.find(".s1-card").classes()).toContain("s1-card--expired");
	});

	it("班组长待处理卡显示「认领现场排查」，点击只提示只读，不发写请求", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		setRoles(["s1_ldr"]);
		const info = vi.spyOn(console, "info").mockImplementation(() => {});
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		const button = wrapper.findAll(".s1-card__ft button").find((node) => node.text().includes("认领现场排查"));
		expect(button).toBeDefined();
		await button!.trigger("click");
		await flushPromises();
		// ElMessage 不走 console；只断言没有多发 feed 之外的请求
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
		info.mockRestore();
	});

	it("班组长已认领卡显示中性根因五选项与回检按钮", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard({ state: "CLAIMED", sla: { escalateInSeconds: null, fallbackInSeconds: null, claimInSeconds: null, verifyInSeconds: 1200 } })]));
		setRoles(["s1_ldr"]);
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		const causes = wrapper.findAll(".s1-card__causes .el-checkbox");
		expect(causes).toHaveLength(5);
		expect(wrapper.text()).toContain("中性多选，系统不做预设引导");
		expect(wrapper.text()).toContain("回检 20:00");
		expect(wrapper.text()).toContain("提交现场根因并启动 20min 回检");
	});

	it("管理层无卡时显示默认静默空态", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([]));
		setRoles(["ckjl"]);
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(wrapper.find(".s1-drawer__silent").text()).toContain("当前无 P0 超时熔断事件");
		expect(wrapper.text()).toContain("管理层默认静默");
	});

	it("连续 2 次失败切红条「巡检服务连接中断」；首次失败不切", async () => {
		fetchDrawerFeed.mockRejectedValue({ code: 503, message: "S1 抽屉暂不可用" });
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(wrapper.find(".s1-drawer__offline").exists()).toBe(false);

		await vi.advanceTimersByTimeAsync(20_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(2);
		expect(wrapper.find(".s1-drawer__offline").text()).toContain("巡检服务连接中断");
		expect(wrapper.find(".s1-drawer__offline").text()).toContain("S1 抽屉暂不可用");

		// 恢复后红条消失
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		await vi.advanceTimersByTimeAsync(20_000);
		expect(wrapper.find(".s1-drawer__offline").exists()).toBe(false);
		expect(wrapper.findAll(".s1-card")).toHaveLength(1);
	});

	it("403 角色无权：明确提示并停止轮询", async () => {
		fetchDrawerFeed.mockRejectedValue({ code: 403, message: "当前角色无权访问 S1 抽屉" });
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		expect(wrapper.find(".s1-drawer__forbidden").text()).toContain("当前角色无权访问 S1 抽屉");
		await vi.advanceTimersByTimeAsync(60_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
	});

	it("卸载时清理定时器，不再发请求", async () => {
		fetchDrawerFeed.mockResolvedValue(makeFeed([makeCard()]));
		const wrapper = mountDrawer();
		await wrapper.find(".s1-drawer__trigger").trigger("click");
		await flushPromises();
		wrapper.unmount();
		await vi.advanceTimersByTimeAsync(60_000);
		expect(fetchDrawerFeed).toHaveBeenCalledTimes(1);
	});
});
