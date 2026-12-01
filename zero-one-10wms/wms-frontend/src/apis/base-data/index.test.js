import { beforeEach, describe, expect, it, vi } from "vitest";

/**
 * 基础资料 apis 层（wms-j5-basezl）商品相关的调用口径锁定。
 * 重点：query-one 的参数名是后端 Controller 形参 `shp_bian_ma`（snake_case），
 * 若被"顺手改成" shpBianMa 会被 Spring 静默绑定为 null、详情永远查不到。
 */
const mocks = vi.hoisted(() => ({
	requestForm: vi.fn(),
	requestJson: vi.fn(),
	request: vi.fn(),
	postFile: vi.fn(),
}));

vi.mock("../request", () => ({
	default: {
		GET: 1,
		POST: 2,
		PUT: 3,
		DELETE: 4,
		requestForm: mocks.requestForm,
		requestJson: mocks.requestJson,
		request: mocks.request,
		postFile: mocks.postFile,
	},
}));

import { listGoods, getGoodsDetail } from "./index.js";

beforeEach(() => {
	mocks.requestForm.mockReset();
	mocks.requestJson.mockReset();
	vi.spyOn(console, "warn").mockImplementation(() => {});
});

describe("base-data apis / 商品", () => {
	it("listGoods → GET /md/goods/query-all，空条件被剔除，code===10000 才回调 success(data)", async () => {
		mocks.requestForm.mockResolvedValue({ code: 10000, message: "ok", data: { pageIndex: 1, pageSize: 10, total: 1, pages: 1, rows: [{ shpBianMa: "20222" }] } });
		const ok = vi.fn();
		const fail = vi.fn();
		await listGoods({ pageIndex: 1, pageSize: 10, shpMingCheng: "蔗糖", shpBianMa: "" }, ok, fail);
		expect(mocks.requestForm).toHaveBeenCalledTimes(1);
		expect(mocks.requestForm.mock.calls[0][0]).toBe(1);
		expect(mocks.requestForm.mock.calls[0][1]).toBe("/md/goods/query-all");
		expect(mocks.requestForm.mock.calls[0][2]).toEqual({ pageIndex: 1, pageSize: 10, shpMingCheng: "蔗糖" });
		expect(ok).toHaveBeenCalledWith({ pageIndex: 1, pageSize: 10, total: 1, pages: 1, rows: [{ shpBianMa: "20222" }] });
		expect(fail).not.toHaveBeenCalled();
	});

	it("listGoods：后端 code≠10000（如 9999）走 fail，不回调 success", async () => {
		mocks.requestForm.mockResolvedValue({ code: 9999, message: "操作失败", data: null });
		const ok = vi.fn();
		const fail = vi.fn();
		await listGoods({ pageIndex: 1, pageSize: 10 }, ok, fail);
		expect(ok).not.toHaveBeenCalled();
		expect(fail).toHaveBeenCalledTimes(1);
		expect(fail.mock.calls[0][0]).toMatchObject({ code: 9999 });
	});

	it("getGoodsDetail → GET /md/goods/query-one，参数名必须是 shp_bian_ma（snake_case）", async () => {
		mocks.requestForm.mockResolvedValue({ code: 10000, message: "ok", data: { shpBianMa: "20222", shpPinPai: "可口可乐" } });
		const ok = vi.fn();
		const fail = vi.fn();
		await getGoodsDetail("20222", ok, fail);
		expect(mocks.requestForm.mock.calls[0][1]).toBe("/md/goods/query-one");
		expect(mocks.requestForm.mock.calls[0][2]).toEqual({ shp_bian_ma: "20222" });
		expect(ok).toHaveBeenCalledWith({ shpBianMa: "20222", shpPinPai: "可口可乐" });
	});

	it("getGoodsDetail：后端未命中返回 JsonVO.fail(null)（code 9999）时走 fail，页面据此回退显示行数据", async () => {
		mocks.requestForm.mockResolvedValue({ code: 9999, message: "操作失败", data: null });
		const ok = vi.fn();
		const fail = vi.fn();
		await getGoodsDetail("NOPE", ok, fail);
		expect(ok).not.toHaveBeenCalled();
		expect(fail).toHaveBeenCalledTimes(1);
	});
});
