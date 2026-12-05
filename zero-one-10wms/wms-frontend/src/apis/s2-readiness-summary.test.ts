import { beforeEach, describe, expect, it, vi } from "vitest";

const get = vi.fn();

vi.mock("./agent", async (importOriginal) => {
	const actual = await importOriginal<typeof import("./agent")>();
	return {
		...actual,
		agentHttp: { ...actual.agentHttp, get: (...args: unknown[]) => get(...args) },
	};
});

import {
	assertReadinessSummary,
	getReadinessSummary,
	sortedCounts,
	type S2ReadinessSummary,
} from "./s2-readiness-summary";

/**
 * 夹具取自 2026-12-05 dev 实测的 `GET /agent/s2/readiness/summary`（经网关、真 PG），
 * 原样未改。字段形状与 `wms-agent/app/s2/router.py::readiness_summary` 一致，
 * 后端一侧由 `tests/test_s2_router.py` 的契约用例锁定。
 */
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

const ok = (data: unknown) => ({ data: { code: 10000, message: "操作成功", data } });

beforeEach(() => {
	get.mockReset();
});

describe("sortedCounts", () => {
	it("按提案数降序、同数按桶名升序，且不改写入参", () => {
		const rows = [
			{ code: "STATE_NOT_APPROVED", proposals: 2 },
			{ code: "MANIFEST_MISSING", proposals: 2 },
			{ code: "SIGNOFFS_MISSING", proposals: 5 },
		];

		expect(sortedCounts(rows)).toEqual([
			{ code: "SIGNOFFS_MISSING", proposals: 5 },
			{ code: "MANIFEST_MISSING", proposals: 2 },
			{ code: "STATE_NOT_APPROVED", proposals: 2 },
		]);
		expect(rows[0]?.code).toBe("STATE_NOT_APPROVED");
	});
});

describe("assertReadinessSummary（F-140 真实返回形状）", () => {
	it("未开桶与已开桶两种真实返回都原样放行", () => {
		expect(assertReadinessSummary(notOpened)).toEqual(notOpened);
		expect(assertReadinessSummary(exhausted)).toEqual(exhausted);
	});

	it("counts 是字典时拒绝——那正是渲染成下标加原始对象的成因", () => {
		expect(() => assertReadinessSummary({ ...notOpened, counts: { MANIFEST_MISSING: 2 } })).toThrow(/counts 应为数组/);
	});

	it("示例缺 buckets[]（按设想结构给 blockers）时拒绝", () => {
		const broken = {
			...notOpened,
			blocked_examples: [{ proposal_id: "p1", state: "PENDING_APPROVAL", action_code: "X", blockers: [] }],
		};

		expect(() => assertReadinessSummary(broken)).toThrow(/blocked_examples\[0\]/);
	});

	it("budget 缺失、档位非法或准入不是字符串时拒绝", () => {
		expect(() => assertReadinessSummary({ ...notOpened, budget: undefined })).toThrow(/budget 应为对象/);
		expect(() => assertReadinessSummary({ ...notOpened, budget: { state: "DEGRADE", admission: null } })).toThrow(
			/budget\.state 非法/,
		);
		// 后端曾把 {B, C} 两场景的准入字典整本返回；那只会在页面上渲染成 [object Object]。
		expect(() =>
			assertReadinessSummary({ ...notOpened, budget: { state: "NORMAL", admission: { B: "ALLOW", C: "ALLOW" } } }),
		).toThrow(/ALLOW \/ DEGRADE/);
	});
});

describe("getReadinessSummary", () => {
	it("带上仓库/场景/上限，并解包 envelope", async () => {
		get.mockResolvedValue(ok(notOpened));

		const summary = await getReadinessSummary({ warehouse: "W01", scenario: "B", limit: 20 });

		expect(summary.evaluated).toBe(2);
		expect(summary.counts[0]).toEqual({ code: "MANIFEST_MISSING", proposals: 2 });
		expect(get).toHaveBeenCalledWith("/agent/s2/readiness/summary", {
			params: { warehouse: "W01", scenario: "B", limit: 20 },
		});
	});

	it("返回结构不符时抛 AgentError，页面显示错误而不是错看板", async () => {
		get.mockResolvedValue(ok({ ...notOpened, counts: { MANIFEST_MISSING: 2 } }));

		await expect(getReadinessSummary({ warehouse: "W01" })).rejects.toMatchObject({
			name: "AgentError",
			message: expect.stringContaining("不符合契约"),
		});
	});

	it("业务码非 10000 时抛 AgentError", async () => {
		get.mockResolvedValue({ data: { code: 500, message: "boom" } });

		await expect(getReadinessSummary({ warehouse: "W01" })).rejects.toMatchObject({
			name: "AgentError",
		});
	});

	it("网络错误归一成 AgentError", async () => {
		get.mockRejectedValue(new Error("network down"));

		await expect(getReadinessSummary({ warehouse: "W01" })).rejects.toMatchObject({
			name: "AgentError",
		});
	});
});
