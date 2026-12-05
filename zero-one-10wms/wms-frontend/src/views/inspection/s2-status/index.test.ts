import { afterEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { nextTick } from "vue";
import type { S2ReadinessSummary } from "apis/s2-readiness-summary";

/**
 * S2 审批就绪页（F-142）的组件级契约测试：mock 掉 apis 层，只锁定
 *   页面 → apis 的调用口径（仓库 / 场景 / 上限）；
 *   F-140 真实返回 → 四个区块的对齐（夹具取自 2026-12-05 dev 实测返回）；
 *   预算「未开桶 / 已开桶」两态；
 *   只读：区块里没有批准 / 驳回 / 重试入口，接口失败时显示错误而不是空看板。
 *
 * definePage 是 unplugin-vue-router 的编译期宏，vitest 不加载该插件，必须在页面模块求值前注入空实现。
 */
vi.stubGlobal("definePage", vi.fn());

const mocks = vi.hoisted(() => ({ getReadinessSummary: vi.fn() }));

vi.mock("../../../apis/s2-readiness-summary", async (importOriginal) => ({
	...(await importOriginal<typeof import("../../../apis/s2-readiness-summary")>()),
	getReadinessSummary: mocks.getReadinessSummary,
}));

import S2StatusPage from "./index.vue";

/** 2026-12-05 dev 实测返回（当日未开桶），原样未改。 */
const notOpened: S2ReadinessSummary = {
	warehouse: "W01",
	scenario: "B",
	evaluated: 2,
	ready: 0,
	blocked: 2,
	stale_active: 0,
	counts: [
		{ code: "MANIFEST_MISSING", proposals: 2 },
		{ code: "SIGNOFFS_MISSING", proposals: 2 },
		{ code: "STATE_NOT_APPROVED", proposals: 2 },
		{ code: "EVIDENCE_EMPTY", proposals: 1 },
		{ code: "EVIDENCE_UNVERIFIED", proposals: 1 },
	],
	blocked_examples: [
		{
			proposal_id: "p2-d38705cef1e8bb1f8d4d11be956a79f2f80cca7a1e30ce30",
			state: "PENDING_APPROVAL",
			buckets: ["EVIDENCE_EMPTY", "MANIFEST_MISSING", "SIGNOFFS_MISSING", "STATE_NOT_APPROVED"],
		},
		{
			proposal_id: "p2-2c60407aa29a979f67b9ced236d592dbb0f619955c145fd5",
			state: "PENDING_APPROVAL",
			buckets: ["EVIDENCE_UNVERIFIED", "MANIFEST_MISSING", "SIGNOFFS_MISSING", "STATE_NOT_APPROVED"],
		},
	],
	budget: { state: null, admission: null },
};

/** 当日场景桶打满之后：本场景不再放行，缺口里多出 BUDGET_DEGRADE 桶。 */
const exhausted: S2ReadinessSummary = {
	...notOpened,
	counts: [{ code: "BUDGET_DEGRADE", proposals: 2 }, ...notOpened.counts],
	blocked_examples: notOpened.blocked_examples.map((item) => ({
		...item,
		buckets: ["BUDGET_DEGRADE", ...item.buckets],
	})),
	budget: { state: "DEGRADED_RULE_ONLY", admission: "DEGRADE" },
};

let wrapper: ReturnType<typeof mount> | null = null;

const mountPage = async () => {
	wrapper = mount(S2StatusPage, { attachTo: document.body, global: { plugins: [ElementPlus] } });
	await flushPromises();
	await nextTick();
	return wrapper;
};

const mountWith = async (data: S2ReadinessSummary) => {
	mocks.getReadinessSummary.mockResolvedValue(data);
	return mountPage();
};

const text = (selector: string) => {
	const node = wrapper?.find(selector);
	return (node?.exists() ? node.text() : "").replace(/\s+/g, " ").trim();
};

const texts = (selector: string) =>
	(wrapper?.findAll(selector) ?? []).map((node) => node.text().replace(/\s+/g, " ").trim());

afterEach(() => {
	wrapper?.unmount();
	wrapper = null;
	mocks.getReadinessSummary.mockReset();
});

describe("S2 审批就绪页", () => {
	it("按 W01 / B / 上限 20 取数，四项计数与接口一致", async () => {
		await mountWith(notOpened);

		expect(mocks.getReadinessSummary).toHaveBeenCalledWith({ warehouse: "W01", scenario: "B", limit: 20 });
		expect(
			(wrapper?.findAll(".s2-status__stat") ?? []).map(
				(stat) => `${stat.find(".s2-status__stat-value").text()} ${stat.find(".s2-status__stat-label").text()}`,
			),
		).toEqual(["2 参与评估", "0 已就绪", "2 有缺口", "0 过期仍活跃"]);
	});

	it("缺口分布渲染「桶名 + 提案数」，而不是数组下标和原始对象", async () => {
		await mountWith(notOpened);

		const rows = wrapper?.findAll(".s2-status__counts li") ?? [];
		expect(rows.map((row) => [row.find("code").text(), row.find(".s2-status__count").text()])).toEqual([
			["MANIFEST_MISSING", "2"],
			["SIGNOFFS_MISSING", "2"],
			["STATE_NOT_APPROVED", "2"],
			["EVIDENCE_EMPTY", "1"],
			["EVIDENCE_UNVERIFIED", "1"],
		]);
		expect(rows.every((row) => !/[{}[\]]/.test(row.text()))).toBe(true);
	});

	it("未开桶：预算显示空态说明，没有档位标签", async () => {
		await mountWith(notOpened);

		expect(wrapper?.find(".s2-status__budget-state").exists()).toBe(false);
		expect(text(".s2-status__grid .s2-status__card:nth-child(2)")).toContain("场景 B 今日尚未开桶");
	});

	it("缺口示例显示状态、提案号和桶名", async () => {
		await mountWith(notOpened);

		const items = wrapper?.findAll(".s2-status__examples > li") ?? [];
		expect(items).toHaveLength(2);
		expect(items[0]?.find(".s2-status__state").text()).toBe("PENDING_APPROVAL");
		// 提案号 51 位：只留前 20 位加省略号，与 dev 实测页面一致。
		expect(texts(".s2-status__example-head .s2-status__muted")).toEqual([
			"p2-d38705cef1e8bb1f8…",
			"p2-2c60407aa29a979f6…",
		]);
		expect((items[0]?.findAll(".s2-status__buckets code") ?? []).map((node) => node.text())).toEqual([
			"EVIDENCE_EMPTY",
			"MANIFEST_MISSING",
			"SIGNOFFS_MISSING",
			"STATE_NOT_APPROVED",
		]);
		expect(text(".s2-status__hint")).toContain("只展示前 2 条");
	});

	it("已开桶（打满）：档位标签用危险色，带场景与标红的准入", async () => {
		await mountWith(exhausted);

		const tag = wrapper?.find(".s2-status__budget-state .el-tag");
		expect(tag?.text()).toBe("DEGRADED_RULE_ONLY");
		expect(tag?.classes()).toContain("el-tag--danger");
		expect(text(".s2-status__budget-state .s2-status__muted")).toBe("场景 B");

		const admission = texts(".s2-status__admission-item");
		expect(admission).toEqual(["准入 DEGRADE"]);
		expect(wrapper?.find(".s2-status__admission-item").classes()).toContain("s2-status__admission-item--degrade");

		expect(text(".s2-status__counts li:first-child code")).toBe("BUDGET_DEGRADE");
		expect(text(".s2-status__examples > li:first-child .s2-status__buckets code:first-of-type")).toBe("BUDGET_DEGRADE");
	});

	it("已开桶（正常档）：标签用成功色，准入 ALLOW 不标红，没有 BUDGET 桶", async () => {
		await mountWith({ ...notOpened, budget: { state: "NORMAL", admission: "ALLOW" } });

		expect(text(".s2-status__budget-state .el-tag")).toBe("NORMAL");
		expect(wrapper?.find(".s2-status__budget-state .el-tag").classes()).toContain("el-tag--success");
		expect(texts(".s2-status__admission-item")).toEqual(["准入 ALLOW"]);
		expect(wrapper?.find(".s2-status__admission-item").classes()).not.toContain("s2-status__admission-item--degrade");
		expect(texts(".s2-status__counts code")).toEqual([
			"MANIFEST_MISSING",
			"SIGNOFFS_MISSING",
			"STATE_NOT_APPROVED",
			"EVIDENCE_EMPTY",
			"EVIDENCE_UNVERIFIED",
		]);
	});

	it("全部就绪：两个列表显示空态", async () => {
		await mountWith({ ...notOpened, evaluated: 3, ready: 3, blocked: 0, counts: [], blocked_examples: [] });

		expect(text(".s2-status__grid .s2-status__card:nth-child(1)")).toContain("当前没有缺口。");
		expect(text(".s2-status__counts")).toBe("");
		expect(text(".s2-status > .s2-status__card")).toContain("没有可展示的示例。");
	});

	it("只读：区块里只有「刷新」一个按钮", async () => {
		await mountWith(notOpened);

		expect(texts(".s2-status button")).toEqual(["刷新"]);
	});

	it("接口失败：显示错误提示，不渲染计数", async () => {
		mocks.getReadinessSummary.mockRejectedValue(new Error("就绪汇总返回结构不符合契约：counts 应为数组"));
		await mountPage();

		expect(text(".s2-status__error")).toContain("counts 应为数组");
		expect(wrapper?.find(".s2-status__stats").exists()).toBe(false);
	});
});
