import { describe, expect, it } from "vitest";

import {
	formatCountdown,
	makeClockAnchor,
	normalizeS1Error,
	remainingSeconds,
	remainingSla,
	resolveS1Role,
	S1DrawerError,
	unwrapS1Envelope,
	type S1Sla,
} from "./s1-drawer";

const ANCHOR = makeClockAnchor("2026-11-28T12:00:00+00:00", 10_000);

describe("S1 抽屉角色解析", () => {
	it("五类角色各自映射到抽屉角色", () => {
		expect(resolveS1Role(["gly"])).toBe("management");
		expect(resolveS1Role(["role_admin"])).toBe("management");
		expect(resolveS1Role(["admin"])).toBe("management");
		expect(resolveS1Role(["ckjl"])).toBe("management");
		expect(resolveS1Role(["s1_sup"])).toBe("supervisor");
		expect(resolveS1Role(["s1_ldr"])).toBe("leader");
		expect(resolveS1Role(["s1_ops"])).toBe("customer");
		expect(resolveS1Role(["s1_cs"])).toBe("cs");
	});

	it("多角色按管理层>主管>班组>货主>客服取最高可见范围", () => {
		expect(resolveS1Role(["s1_ldr", "gly"])).toBe("management");
		expect(resolveS1Role(["s1_ops", "s1_sup"])).toBe("supervisor");
		expect(resolveS1Role(["s1_cs", "s1_ops"])).toBe("customer");
		expect(resolveS1Role(["s1_cs", "s1_ldr"])).toBe("leader");
	});

	it("大小写不敏感；未知角色或空值返回 null", () => {
		expect(resolveS1Role(["S1_LDR"])).toBe("leader");
		expect(resolveS1Role(["cg", "xx"])).toBeNull();
		expect(resolveS1Role([])).toBeNull();
		expect(resolveS1Role(undefined)).toBeNull();
		expect(resolveS1Role(null)).toBeNull();
	});
});

describe("S1 倒计时校准", () => {
	it("剩余秒数 = 后端剩余 - 本地流逝，向下取整", () => {
		expect(remainingSeconds(600, ANCHOR, 10_000)).toBe(600);
		// 0.5s 流逝 → floor(599.5) = 599：向下取整，宁早不晚
		expect(remainingSeconds(600, ANCHOR, 10_500)).toBe(599);
		expect(remainingSeconds(600, ANCHOR, 10_999)).toBe(599);
		expect(remainingSeconds(600, ANCHOR, 13_200)).toBe(596);
		expect(remainingSeconds(600, ANCHOR, 610_000)).toBe(0);
	});

	it("本地时钟倒退（performance.now 异常）按 0 流逝处理，不会多出时间", () => {
		expect(remainingSeconds(600, ANCHOR, 4_000)).toBe(600);
	});

	it("null 透传：该卡没有这一类 SLA", () => {
		expect(remainingSeconds(null, ANCHOR, 10_000)).toBeNull();
		expect(remainingSeconds(undefined, ANCHOR, 10_000)).toBeNull();
	});

	it("remainingSla 四类统一算一遍", () => {
		const sla: S1Sla = { escalateInSeconds: 120, fallbackInSeconds: null, claimInSeconds: 5, verifyInSeconds: 0 };
		const result = remainingSla(sla, ANCHOR, 12_000);
		expect(result).toEqual({ escalateInSeconds: 118, fallbackInSeconds: null, claimInSeconds: 3, verifyInSeconds: 0 });
	});

	it("formatCountdown 按 mm:ss / h:mm:ss 展示", () => {
		expect(formatCountdown(0)).toBe("00:00");
		expect(formatCountdown(59)).toBe("00:59");
		expect(formatCountdown(600)).toBe("10:00");
		expect(formatCountdown(3661)).toBe("1:01:01");
		expect(formatCountdown(-5)).toBe("00:00");
	});
});

describe("S1 feed 外壳解析与错误归一化", () => {
	const feed = { serverNow: "2026-11-28T12:00:00+00:00", warehouse: "W01", pollAfterSeconds: 20, hasMore: false, cards: [] };

	it("code=10000 时返回 data", () => {
		expect(unwrapS1Envelope({ code: 10000, message: "ok", data: feed })).toEqual(feed);
	});

	it("非 10000 抛 S1DrawerError 并带上 code 与后端 message", () => {
		expect(() => unwrapS1Envelope({ code: 9998, message: "S1 抽屉暂不可用", data: null })).toThrowError(S1DrawerError);
		try {
			unwrapS1Envelope({ code: 9997, message: "当前角色无权访问 S1 抽屉", data: null });
		} catch (error) {
			expect((error as S1DrawerError).code).toBe(9997);
			expect((error as S1DrawerError).message).toBe("当前角色无权访问 S1 抽屉");
		}
	});

	it("外壳为空或 data 缺失时报错", () => {
		expect(() => unwrapS1Envelope(null)).toThrowError("S1 巡检服务未返回内容");
		expect(() => unwrapS1Envelope({ code: 10000, message: "ok", data: null })).toThrowError("S1 巡检服务未返回数据");
	});

	it("axios 403 归一化为角色无权，而不是通用的权限不足", () => {
		const error = normalizeS1Error({ isAxiosError: true, response: { status: 403, data: null } });
		expect(error.code).toBe(403);
		expect(error.message).toBe("当前角色无权访问 S1 抽屉");
	});

	it("axios 401 归一化为重新登录", () => {
		const error = normalizeS1Error({ isAxiosError: true, response: { status: 401, data: null } });
		expect(error.code).toBe(401);
		expect(error.message).toContain("重新登录");
	});

	it("axios 无响应归一化为无法连接", () => {
		const error = normalizeS1Error({ isAxiosError: true, code: "ECONNABORTED" });
		expect(error).toBeInstanceOf(S1DrawerError);
		expect(error.message).toContain("超时");
	});

	it("优先展示后端 message", () => {
		const error = normalizeS1Error({ isAxiosError: true, response: { status: 503, data: { code: 9998, message: "S1 抽屉暂不可用", data: null } } });
		expect(error.message).toBe("S1 抽屉暂不可用");
	});

	it("已是 S1DrawerError 时原样返回；非 axios 异常也归一化", () => {
		const origin = new S1DrawerError("boom", 500);
		expect(normalizeS1Error(origin)).toBe(origin);
		expect(normalizeS1Error(new Error("plain")).message).toBe("plain");
	});
});
