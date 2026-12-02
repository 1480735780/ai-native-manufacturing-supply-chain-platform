import { describe, expect, it } from "vitest";

import {
	PENDING_SENSITIVE_PREFIXES,
	SENSITIVE_PATH_PREFIXES,
	isPathPermitted,
	isPendingSensitivePath,
	isSensitivePath,
} from "@/composables/menu-access";

/**
 * 契约：设计文档 §6.5 第 3 条要求把 `/outbound/load-check` 与 S1 路径纳入敏感前缀。
 *
 * 但菜单来自后端 `t_s_function`，这两个前缀尚未登记菜单行；直接启用会把管理员一起
 * 挡在 403 外。这里锁死「已启用」与「待启用」两套判定，避免以后有人只改一个常量
 * 就以为契约已完成，也避免误启用造成登录后空白。
 */
describe("menu-access 敏感前缀：已启用与待启用分开", () => {
	it("已启用的只有 /inspection", () => {
		expect(SENSITIVE_PATH_PREFIXES).toEqual(["/inspection"]);
	});

	it("待启用前缀包含 /outbound/load-check 与 /s1/execution", () => {
		expect(PENDING_SENSITIVE_PREFIXES).toContain("/outbound/load-check");
		expect(PENDING_SENSITIVE_PREFIXES).toContain("/s1/execution");
	});

	it("待启用前缀当前不受路由校验（菜单未登记时不误挡）", () => {
		expect(isSensitivePath("/outbound/load-check")).toBe(false);
		expect(isSensitivePath("/s1/execution")).toBe(false);
		expect(isPathPermitted("/s1/execution", [])).toBe(true);
	});

	it("待启用前缀能被识别出来（供后续切换与提示）", () => {
		expect(isPendingSensitivePath("/outbound/load-check")).toBe(true);
		expect(isPendingSensitivePath("/outbound/load-check/detail/1")).toBe(true);
		expect(isPendingSensitivePath("/s1/execution")).toBe(true);
		expect(isPendingSensitivePath("/s1/execution?x=1#y")).toBe(true);
		expect(isPendingSensitivePath("/inspection/alerts")).toBe(false);
		expect(isPendingSensitivePath("")).toBe(false);
	});

	it("已启用前缀行为不变", () => {
		expect(isSensitivePath("/inspection/alerts")).toBe(true);
		expect(isPathPermitted("/inspection/alerts", [])).toBe(false);
		expect(isPathPermitted("/inspection/alerts", ["/inspection/alerts"])).toBe(true);
	});
});
