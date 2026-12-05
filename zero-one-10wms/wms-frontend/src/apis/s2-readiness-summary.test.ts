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
	blockerBucket,
	getReadinessSummary,
	sortedCounts,
} from "./s2-readiness-summary";

beforeEach(() => {
	get.mockReset();
});

describe("s2-readiness-summary 纯函数", () => {
	it("缺口码按冒号折叠成桶", () => {
		expect(blockerBucket("SIGNOFFS_MISSING:s1_ldr")).toBe("SIGNOFFS_MISSING");
		expect(blockerBucket("MANIFEST_MISSING")).toBe("MANIFEST_MISSING");
		expect(blockerBucket("BUDGET_{'B':'DEGRADE'}")).toBe("BUDGET_{'B':'DEGRADE'}");
	});

	it("计数按数量降序、同数按名字升序", () => {
		expect(
			sortedCounts({ MANIFEST_MISSING: 2, SIGNOFFS_MISSING: 5, STATE_NOT_APPROVED: 2 }),
		).toEqual([
			["SIGNOFFS_MISSING", 5],
			["MANIFEST_MISSING", 2],
			["STATE_NOT_APPROVED", 2],
		]);
	});
});

describe("getReadinessSummary", () => {
	it("带上仓库/场景/上限，并解包 envelope", async () => {
		get.mockResolvedValue({
			data: {
				code: 10000,
				data: {
					evaluated: 3,
					ready: 1,
					blocked: 2,
					stale_active: 0,
					counts: { MANIFEST_MISSING: 2 },
					blocked_examples: [],
				},
			},
		});

		const summary = await getReadinessSummary({ warehouse: "W01", scenario: "B", limit: 20 });

		expect(summary.evaluated).toBe(3);
		expect(get).toHaveBeenCalledWith("/agent/s2/readiness/summary", {
			params: { warehouse: "W01", scenario: "B", limit: 20 },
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
