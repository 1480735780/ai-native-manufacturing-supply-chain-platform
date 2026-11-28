import { beforeEach, describe, expect, it, vi } from "vitest";

import { useOpsStart } from "../use-ops-start";

const startOps = vi.fn();
const permission = { canWrite: { value: true } };

vi.mock("@/apis/ops-start", () => ({
	startOps: (...args: unknown[]) => startOps(...args),
}));

vi.mock("../use-permission", () => ({
	usePermission: () => permission,
}));

const payload = { entityType: "WM_TO_DOWN" as const, entityId: "TD-1", stage: "DOWN_PICK" as const };

describe("useOpsStart", () => {
	beforeEach(() => {
		startOps.mockReset();
		permission.canWrite.value = true;
	});

	it("成功后同页同实体同阶段只上报一次", async () => {
		startOps.mockResolvedValue({ code: 10000, data: { recorded: true, degraded: false } });
		const { reportStart } = useOpsStart();

		expect(await reportStart(payload)).toBe(true);
		expect(await reportStart(payload)).toBe(true);
		expect(startOps).toHaveBeenCalledTimes(1);
	});

	it("降级未落库时允许再次上报", async () => {
		startOps.mockResolvedValueOnce({ code: 10000, data: { recorded: false, degraded: true } });
		startOps.mockResolvedValueOnce({ code: 10000, data: { recorded: true, degraded: false } });
		const { reportStart } = useOpsStart();

		expect(await reportStart(payload)).toBe(false);
		expect(await reportStart(payload)).toBe(true);
		expect(startOps).toHaveBeenCalledTimes(2);
	});

	it("并发重复点击只发一个请求", async () => {
		let resolve: (value: unknown) => void = () => undefined;
		startOps.mockReturnValue(
			new Promise((done) => {
				resolve = done;
			}),
		);
		const { reportStart } = useOpsStart();

		const first = reportStart(payload);
		const second = reportStart(payload);
		expect(startOps).toHaveBeenCalledTimes(1);
		resolve({ code: 10000, data: { recorded: true, degraded: false } });
		expect(await first).toBe(true);
		expect(await second).toBe(false);
	});

	it("无写权限时本地失败关闭", async () => {
		permission.canWrite.value = false;
		const { reportStart } = useOpsStart();

		expect(await reportStart(payload)).toBe(false);
		expect(startOps).not.toHaveBeenCalled();
	});
});
