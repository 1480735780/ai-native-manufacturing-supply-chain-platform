import { beforeEach, describe, expect, it, vi } from "vitest";

import Request from "./request";
import { startOps } from "./ops-start";

const requestJson = vi.fn();

vi.mock("./request", () => ({
	default: { POST: "POST", requestJson: (...args: unknown[]) => requestJson(...args) },
}));

describe("ops-start API", () => {
	beforeEach(() => requestJson.mockReset());

	it("按后端契约提交 JSON", async () => {
		requestJson.mockResolvedValue({ code: 10000, message: "ok", data: null });
		await startOps({ entityType: "WM_TO_DOWN", entityId: "TD-1", stage: "DOWN_PICK" });

		expect(requestJson).toHaveBeenCalledWith(Request.POST, "/outbound/s1/ops-start", {
			entityType: "WM_TO_DOWN",
			entityId: "TD-1",
			stage: "DOWN_PICK",
		});
	});
});
