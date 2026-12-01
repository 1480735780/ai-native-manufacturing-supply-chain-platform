import { beforeEach, describe, expect, it, vi } from "vitest";

/**
 * 储位管理接口层契约测试。
 * 后端是 C++ oat++ 服务（wms-c3-chuweiguanli），本机不可编译运行，这里只锁定前端与后端 DTO 的对齐口径：
 *  - 空储位查询参数名 chuweibaima（行字段仍是 chuweibianma）
 *  - 导出必须按 content-type 判定，JSON/文本错误体不能被当成 .xlsx
 *  - 导入的空响应体归一成 IMPORT_PARTIAL_FAIL，而不是留成网络错误形态
 */
// vi.mock 会被提升到文件顶部，工厂里不能引用顶层变量，必须用 vi.hoisted 先造出 spy
const { requestForm, requestJson, postFile } = vi.hoisted(() => ({
	requestForm: vi.fn(),
	requestJson: vi.fn(),
	postFile: vi.fn(),
}));

vi.mock("../request", () => ({
	default: {
		GET: 1,
		POST: 2,
		requestForm,
		requestJson,
		postFile,
	},
}));

import {
	exportChuweiDetail,
	getStoreNameList,
	importChuweiDetail,
	queryChuweiList,
	queryCangweiMap,
	queryKongChuweiList,
	queryUsefulBinList,
} from "./index";

const flush = () => new Promise(resolve => setTimeout(resolve, 0));

const excelBlob = (text = "PK\u0003\u0004") =>
	new Blob([text], { type: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" });

describe("apis/chuweiguanli", () => {
	beforeEach(() => {
		requestForm.mockReset();
		requestJson.mockReset();
		postFile.mockReset();
		vi.spyOn(console, "warn").mockImplementation(() => {});
	});

	it("五个列表接口走 GET + 对应后端路径，并把空参数剔除", async () => {
		requestForm.mockResolvedValue({ data: { rows: [], total: 0 } });
		const ok = vi.fn();
		const fail = vi.fn();

		await getStoreNameList(ok, fail);
		await queryChuweiList({ pageIndex: 1, pageSize: 10, bin_store: "", ku_wei_bian_ma: "A-01" }, ok, fail);
		await queryKongChuweiList({ pageIndex: 1, chuweibianma: "" }, ok, fail);
		await queryUsefulBinList({ bin_store: "W01" }, ok, fail);
		await queryCangweiMap({}, ok, fail);

		const urls = requestForm.mock.calls.map(call => call[1]);
		expect(urls).toEqual([
			"/chuweiguanli/cangkudingyi/query-cangku-name-list",
			"/chuweiguanli/chuweidingyi/query-chuwei",
			"/chuweiguanli/kongchuwei/get-kongchuwei-list",
			"/chuweiguanli/keyongchuwei/query-usefulbin-list",
			"/chuweiguanli/cangweitu/query-store",
		]);
		// 空字符串/null/undefined 不得出现在 query 里（C++ 对非法数字会 stoi 抛异常）
		expect(requestForm.mock.calls[1][2]).toEqual({ pageIndex: 1, pageSize: 10, ku_wei_bian_ma: "A-01" });
		expect(requestForm.mock.calls[2][2]).toEqual({ pageIndex: 1 });
		expect(ok).toHaveBeenCalledTimes(5);
		expect(fail).not.toHaveBeenCalled();
	});

	it("requestList：后端 data 为 null 时走 fail 而不是 success", async () => {
		requestForm.mockResolvedValue({ data: null, code: 10000 });
		const ok = vi.fn();
		const fail = vi.fn();
		await queryUsefulBinList({}, ok, fail);
		await flush();
		expect(ok).not.toHaveBeenCalled();
		expect(fail).toHaveBeenCalledTimes(1);
	});

	it("空储位查询：页面传 chuweibianma，发给后端的是 chuweibaima", async () => {
		requestForm.mockResolvedValue({ data: { rows: [], total: 0 } });
		const ok = vi.fn();
		await queryKongChuweiList({ pageIndex: 1, pageSize: 10, bin_store: "W01", chuweibianma: "A-01" }, ok, vi.fn());
		expect(requestForm.mock.calls[0][2]).toEqual({ pageIndex: 1, pageSize: 10, bin_store: "W01", chuweibaima: "A-01" });
	});

	it("导出：Excel 流 → success(Blob)", async () => {
		const blob = excelBlob();
		requestJson.mockResolvedValue({ data: blob });
		const ok = vi.fn();
		const fail = vi.fn();
		await exportChuweiDetail(ok, fail);
		await flush();
		expect(requestJson.mock.calls[0][0]).toBe(2);
		expect(requestJson.mock.calls[0][1]).toBe("/chuweiguanli/chuweidingyi/dao-chu-chu-wei");
		expect(requestJson.mock.calls[0][2]).toEqual({ biaoshi: [] });
		expect(requestJson.mock.calls[0][3]).toMatchObject({ responseType: "blob" });
		expect(ok).toHaveBeenCalledWith(blob);
		expect(fail).not.toHaveBeenCalled();
	});

	it("导出：HTTP 200 的 JSON 错误体不能被当成 Excel 下载", async () => {
		requestJson.mockResolvedValue({
			data: new Blob([JSON.stringify({ code: 9999, message: "操作失败" })], { type: "application/json" }),
		});
		const ok = vi.fn();
		const fail = vi.fn();
		await exportChuweiDetail(ok, fail);
		await flush();
		expect(ok).not.toHaveBeenCalled();
		expect(fail).toHaveBeenCalledTimes(1);
		const err = fail.mock.calls[0][0];
		expect(err.message).toContain("导出返回非 Excel 内容");
		expect(err.message).toContain("操作失败");
	});

	it("导出：空 body → fail(导出内容为空)", async () => {
		requestJson.mockResolvedValue({ data: new Blob([], { type: "" }) });
		const ok = vi.fn();
		const fail = vi.fn();
		await exportChuweiDetail(ok, fail);
		await flush();
		expect(ok).not.toHaveBeenCalled();
		expect(fail.mock.calls[0][0].message).toBe("导出内容为空");
	});

	it("导入：后端 {code:10000, data:'OK'} → success 原样透传", async () => {
		const payload = { code: 10000, message: "操作成功", data: "OK" };
		postFile.mockResolvedValue(payload);
		const ok = vi.fn();
		const fail = vi.fn();
		await importChuweiDetail(new File(["x"], "bins.xlsx"), ok, fail);
		expect(postFile.mock.calls[0][0]).toBe("/chuweiguanli/chuweidingyi/dao-ru-chu-wei");
		expect(postFile.mock.calls[0][1].file0).toBeInstanceOf(File);
		expect(ok).toHaveBeenCalledWith(payload);
		expect(fail).not.toHaveBeenCalled();
	});

	it("导入：空响应体（末行写入失败）→ fail 且 err.code === IMPORT_PARTIAL_FAIL", async () => {
		postFile.mockResolvedValue({ data: "" });
		const ok = vi.fn();
		const fail = vi.fn();
		await importChuweiDetail(new File(["x"], "bins.xlsx"), ok, fail);
		await flush();
		expect(ok).not.toHaveBeenCalled();
		expect(fail).toHaveBeenCalledTimes(1);
		expect(fail.mock.calls[0][0].code).toBe("IMPORT_PARTIAL_FAIL");
	});

	it("导入：拦截器抛 TypeError（空体）→ 原样透传给 fail", async () => {
		postFile.mockRejectedValue(new TypeError("Cannot use 'in' operator"));
		const ok = vi.fn();
		const fail = vi.fn();
		await importChuweiDetail(new File(["x"], "bins.xlsx"), ok, fail);
		await flush();
		expect(fail.mock.calls[0][0]).toBeInstanceOf(TypeError);
	});
});
