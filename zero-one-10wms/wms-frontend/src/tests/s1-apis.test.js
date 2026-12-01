import { describe, expect, it } from "vitest";
import { describeExecution, fetchIdempotency } from "../apis/s1";

describe("describeExecution", () => {
	it("把演练回执标成 warning，而不是成功", () => {
		const view = describeExecution({ dryRun: true, stage: "M3_DRY_RUN_NO_WRITE", executed: false });
		expect(view.text).toContain("演练");
		expect(view.tone).toBe("warning");
	});

	it("只看 stage 也能识别演练", () => {
		expect(describeExecution({ stage: "M3_DRY_RUN_NO_WRITE" }).tone).toBe("warning");
	});

	it("幂等复用与幂等回放各自标注，不冒充新执行", () => {
		expect(describeExecution({ deduped: true, executed: true }).text).toContain("复用");
		expect(describeExecution({ replayed: true, executed: true }).text).toContain("回放");
	});

	it("真写才算已执行", () => {
		expect(describeExecution({ executed: true, stage: "M3_EXECUTED" }).tone).toBe("success");
	});

	it("空回执不报成功", () => {
		expect(describeExecution(null).tone).toBe("muted");
		expect(describeExecution(undefined).text).toBe("无回执");
	});

	it("演练优先于幂等标记", () => {
		expect(describeExecution({ dryRun: true, deduped: true, replayed: true }).tone).toBe("warning");
	});
});

describe("fetchIdempotency", () => {
	it("未知账本直接拒绝，不拼出一个必然 404 的路径", async () => {
		await expect(fetchIdempotency("j9", "k")).rejects.toThrow(/未知的幂等账本/);
	});
});
