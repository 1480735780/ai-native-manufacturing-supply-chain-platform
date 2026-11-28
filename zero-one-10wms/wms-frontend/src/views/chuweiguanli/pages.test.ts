import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { nextTick } from "vue";
import { setActivePinia, createPinia } from "pinia";

/**
 * 储位管理四个页面的组件级契约测试。
 * 后端 wms-c3-chuweiguanli 是 C++ oat++ 服务，本机不可编译运行，这里 mock 掉 apis 层，
 * 只锁定「页面 → apis」的调用口径（参数名、空态、错误处理）与「后端字段 → 表格列」的对齐。
 *
 * definePage 是 unplugin-vue-router 的编译期宏，vitest 不加载该插件，必须在页面模块求值前注入空实现。
 * ElMessage 是 element-plus 的 ESM 具名导出，vi.spyOn 不可配置，只能用 vi.mock 的 partial 工厂替换。
 */
vi.stubGlobal("definePage", vi.fn());

const mocks = vi.hoisted(() => ({
	queryChuweiList: vi.fn(),
	queryKongChuweiList: vi.fn(),
	queryUsefulBinList: vi.fn(),
	queryCangweiMap: vi.fn(),
	getStoreNameList: vi.fn(),
	exportChuweiDetail: vi.fn(),
	importChuweiDetail: vi.fn(),
	elMessage: Object.assign(vi.fn(), {
		success: vi.fn(),
		warning: vi.fn(),
		error: vi.fn(),
		info: vi.fn(),
	}),
}));

vi.mock("@/apis/chuweiguanli", () => mocks);
vi.mock("element-plus", async importOriginal => {
	const actual = await importOriginal<typeof import("element-plus")>();
	return { ...actual, ElMessage: mocks.elMessage };
});

import ChuweiInfo from "./chuwei-info/index.vue";
import KongChuwei from "./kong-chuwei/index.vue";
import KeyongChuwei from "./keyong-chuwei/index.vue";
import Cangweitu from "./cangweitu/index.vue";

const pageRow = (extra: Record<string, unknown> = {}) => ({
	bin_store: "W01",
	ku_wei_bian_ma: "A-01",
	ku_wei_tiao_ma: "T-A-01",
	ku_wei_lei_xing: "标准",
	ku_wei_shu_xing: "常温",
	CHP_SHU_XING: "良品",
	suo_shu_ke_hu: "C001",
	ting_yong: "N",
	ming_xi: "备注甲",
	...extra,
});

const page = (rows: unknown[], total = rows.length) => ({ pageIndex: 1, pageSize: 10, total, pages: 1, rows });

const okOnce = (fn: ReturnType<typeof vi.fn>, data: unknown) =>
	fn.mockImplementation((_d: unknown, success: (d: unknown) => void) => success(data));

const mountPage = async (component: Parameters<typeof mount>[0]) => {
	const w = mount(component, { global: { plugins: [ElementPlus] } });
	await flushPromises();
	await nextTick();
	return w;
};

const headerTexts = async (w: Awaited<ReturnType<typeof mountPage>>) => {
	await nextTick();
	return w.findAll("thead th").map(th => th.text());
};

const msg = mocks.elMessage;

beforeEach(() => {
	setActivePinia(createPinia());
	// mocks 的函数值逐个重置；elMessage 本身是 Object.assign(vi.fn(), {...})，
	// 不能用 Object.values 遍历它（会撞上非函数的 mock 属性对象）
	for (const fn of [mocks.queryChuweiList, mocks.queryKongChuweiList, mocks.queryUsefulBinList, mocks.queryCangweiMap, mocks.getStoreNameList, mocks.exportChuweiDetail, mocks.importChuweiDetail]) {
		fn.mockReset();
	}
	msg.mockReset();
	msg.success.mockReset();
	msg.warning.mockReset();
	msg.error.mockReset();
	msg.info.mockReset();
	vi.spyOn(console, "warn").mockImplementation(() => {});
});
afterEach(() => {
	vi.restoreAllMocks();
});

describe("储位信息（chuwei-info）", () => {
	it("挂载即拉列表 + 仓库下拉，并把分页/条件原样传给 apis", async () => {
		okOnce(mocks.getStoreNameList, page(["W01", "W02"]));
		okOnce(mocks.queryChuweiList, page([pageRow()], 1));
		const w = await mountPage(ChuweiInfo);
		expect(mocks.queryChuweiList.mock.calls[0][0]).toEqual({
			pageIndex: 1,
			pageSize: 10,
			bin_store: "",
			ku_wei_bian_ma: "",
			ku_wei_lei_xing: "",
		});
		expect(mocks.getStoreNameList).toHaveBeenCalledTimes(1);
		// 后端 listAll 真正透传的字段要能显示出来
		const text = w.text();
		expect(text).toContain("A-01");
		expect(text).toContain("T-A-01");
		expect(text).toContain("良品");
		expect(text).toContain("备注甲");
	});

	it("表格不再展示后端 listAll 不透传的 5 列，改为后端实际返回的产品属性/备注", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([pageRow()]));
		const w = await mountPage(ChuweiInfo);
		const header = await headerTexts(w);
		for (const gone of ["上架次序", "取货次序", "最大体积", "最大重量", "最大托盘"]) {
			expect(header, `不应再有「${gone}」列`).not.toContain(gone);
		}
		for (const kept of ["所属仓库", "库位编码", "库位条码", "库位类型", "库位属性", "产品属性", "所属客户", "是否停用", "备注"]) {
			expect(header, `应保留「${kept}」列`).toContain(kept);
		}
	});

	it("列表为空 → 表格空态，不报错", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([]));
		const w = await mountPage(ChuweiInfo);
		expect(mocks.queryChuweiList).toHaveBeenCalledTimes(1);
		expect(w.findAll("tbody tr").length).toBe(0);
		expect(msg.error).not.toHaveBeenCalled();
	});

	it("导入：apis 回传 {code:10000,data:'OK'} → 成功提示并重新查询", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([pageRow()]));
		mocks.importChuweiDetail.mockImplementation((_f: unknown, success: (r: unknown) => void) => success({ code: 10000, data: "OK" }));
		const w = await mountPage(ChuweiInfo);
		// el-upload 的 on-change 在 jsdom 里不便触发，直接调用 setup 暴露的内部方法
		await (w.vm as unknown as { handleImportFile: (f: unknown) => Promise<void> }).handleImportFile({
			raw: new File(["x"], "bins.xlsx"),
			name: "bins.xlsx",
		});
		await flushPromises();
		expect(mocks.importChuweiDetail).toHaveBeenCalledTimes(1);
		expect(mocks.queryChuweiList).toHaveBeenCalledTimes(2);
		expect(msg.success).toHaveBeenCalledWith("导入成功");
		expect(msg.error).not.toHaveBeenCalled();
	});

	it("导入：IMPORT_PARTIAL_FAIL → 警告提示（不是 error），并刷新列表", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([pageRow()]));
		mocks.importChuweiDetail.mockImplementation((_f: unknown, _s: unknown, fail: (e: unknown) => void) => {
			const err = new Error("部分储位写入失败") as Error & { code?: string };
			err.code = "IMPORT_PARTIAL_FAIL";
			fail(err);
		});
		const w = await mountPage(ChuweiInfo);
		await (w.vm as unknown as { handleImportFile: (f: unknown) => Promise<void> }).handleImportFile({
			raw: new File(["x"], "bins.xlsx"),
			name: "bins.xlsx",
		});
		await flushPromises();
		expect(mocks.queryChuweiList).toHaveBeenCalledTimes(2);
		expect(msg.warning).toHaveBeenCalledWith(expect.stringContaining("部分储位写入失败"));
		expect(msg.error).not.toHaveBeenCalled();
	});

	it("导入：网络错误 → error 提示", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([pageRow()]));
		mocks.importChuweiDetail.mockImplementation((_f: unknown, _s: unknown, fail: (e: unknown) => void) => fail(new TypeError("Network Error")));
		const w = await mountPage(ChuweiInfo);
		await (w.vm as unknown as { handleImportFile: (f: unknown) => Promise<void> }).handleImportFile({
			raw: new File(["x"], "bins.xlsx"),
			name: "bins.xlsx",
		});
		await flushPromises();
		expect(msg.error).toHaveBeenCalledWith("导入失败，请稍后重试");
	});

	it("导入：非 xlsx 文件直接拒绝，不打接口", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([]));
		const w = await mountPage(ChuweiInfo);
		await (w.vm as unknown as { handleImportFile: (f: unknown) => Promise<void> }).handleImportFile({
			raw: new File(["x"], "bins.csv"),
			name: "bins.csv",
		});
		await flushPromises();
		expect(mocks.importChuweiDetail).not.toHaveBeenCalled();
		expect(msg.warning).toHaveBeenCalledWith("请选择 xlsx 格式的 Excel 文件");
	});

	it("导出：apis 把非 Excel 响应体抛成 Error → 页面把 message 原样提示", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([]));
		mocks.exportChuweiDetail.mockImplementation((_s: unknown, fail: (e: unknown) => void) =>
			fail(new Error('导出返回非 Excel 内容：{"code":9999}')),
		);
		const w = await mountPage(ChuweiInfo);
		await (w.vm as unknown as { handleExport: () => Promise<void> }).handleExport();
		await flushPromises();
		expect(mocks.exportChuweiDetail).toHaveBeenCalledTimes(1);
		expect(msg.error).toHaveBeenCalledWith('导出返回非 Excel 内容：{"code":9999}');
	});

	it("导出：普通失败 → 统一文案", async () => {
		okOnce(mocks.getStoreNameList, page([]));
		okOnce(mocks.queryChuweiList, page([]));
		mocks.exportChuweiDetail.mockImplementation((_s: unknown, fail: (e: unknown) => void) => fail(new Error("Request failed with status code 404")));
		const w = await mountPage(ChuweiInfo);
		await (w.vm as unknown as { handleExport: () => Promise<void> }).handleExport();
		await flushPromises();
		expect(msg.error).toHaveBeenCalledWith("导出失败，请稍后重试");
	});
});

describe("空储位查询（kong-chuwei）", () => {
	it("挂载即查询；储位编码条件仍以行字段名 chuweibianma 传给 apis（apis 层翻译成 chuweibaima）", async () => {
		okOnce(mocks.queryKongChuweiList, page([{ bin_store: "W01", chuweibianma: "K-01", chuweishuxing: "常温", zhuang_tai: "空" }]));
		const w = await mountPage(KongChuwei);
		expect(mocks.queryKongChuweiList.mock.calls[0][0]).toEqual({ pageIndex: 1, pageSize: 10, bin_store: "", chuweibianma: "" });
		expect(w.text()).toContain("K-01");
		const inputs = w.findAll("input");
		await inputs[1].setValue("K-01");
		await w.find(".toolbar button").trigger("click");
		await flushPromises();
		expect(mocks.queryKongChuweiList.mock.calls[1][0]).toEqual({ pageIndex: 1, pageSize: 10, bin_store: "", chuweibianma: "K-01" });
	});

	it("查询失败 → loading 复位、不抛未捕获异常", async () => {
		mocks.queryKongChuweiList.mockImplementation((_d: unknown, _s: unknown, fail: (e: unknown) => void) => fail(new Error("boom")));
		const w = await mountPage(KongChuwei);
		expect(mocks.queryKongChuweiList).toHaveBeenCalledTimes(1);
		expect(w.find(".el-loading-mask").exists()).toBe(false);
		expect(msg.error).not.toHaveBeenCalled();
	});
});

describe("可用储位（keyong-chuwei）", () => {
	it("挂载即查询，表格列与后端 BinDTO 字段一致", async () => {
		okOnce(
			mocks.queryUsefulBinList,
			page([
				{
					bin_store: "W01",
					ku_wei_bian_ma: "U-01",
					ku_wei_shu_xing: "常温",
					suo_shu_ke_hu: "C001",
					zui_da_ti_ji: "1.2",
					shang_jia_ci_xu: "3",
					chang: "100",
					kuan: "80",
					gao: "60",
					zui_da_tuo_pan: "2",
				},
			]),
		);
		const w = await mountPage(KeyongChuwei);
		const header = await headerTexts(w);
		expect(header).toEqual(["序号", "所属仓库", "库位编码", "库位属性", "所属客户", "最大体积", "上架次序", "长(cm)", "宽(cm)", "高(cm)", "最大托盘"]);
		expect(w.text()).toContain("U-01");
		expect(w.text()).toContain("1.2");
	});
});

describe("仓位图（cangweitu）", () => {
	const bin = (binid: string, x: string, y: string, z = "1", colour = "green", tincount = "1", bin_store = "W01") => ({
		bin_store,
		binid,
		xnode: x,
		ynode: y,
		znode: z,
		colour,
		tincount,
	});

	it("请求永远不带条件（后端 StoreDAO 的 ? 占位符未绑定，带条件会返回空）；格子显示后端别名 binid", async () => {
		okOnce(mocks.queryCangweiMap, [bin("A-01", "1", "1"), bin("A-02", "1", "2", "1", "red", "2")]);
		const w = await mountPage(Cangweitu);
		expect(mocks.queryCangweiMap.mock.calls[0][0]).toEqual({});
		const cells = w.findAll(".cell");
		expect(cells.length).toBe(2);
		expect(cells[0].text()).toBe("A-01");
		expect(cells[1].text()).toBe("A-02");
		// 后端 colour 是 red/green，格子背景要落到对应色值
		expect(cells[1].attributes("style")).toContain("245, 108, 108");
		expect(cells[0].attributes("style")).toContain("103, 194, 58");
	});

	it("无坐标时按每行 8 个虚拟网格排列，仍显示 binid", async () => {
		const rows = Array.from({ length: 10 }, (_, i) => bin(`B-${String(i + 1).padStart(2, "0")}`, "", "", "1"));
		okOnce(mocks.queryCangweiMap, rows);
		const w = await mountPage(Cangweitu);
		const cells = w.findAll(".cell");
		// 2 行 × 8 列 = 16 个格子，前 10 个对应真实储位，其余为空位
		expect(cells.length).toBe(16);
		expect(cells.slice(0, 10).map(c => c.text())).toEqual(rows.map(r => r.binid));
		expect(cells[10].text()).toBe("");
	});

	it("返回空数组 → 「暂无储位数据」提示；页面既有逻辑仍渲染 1×8 虚拟空网格（不显示「暂无数据」文案）", async () => {
		okOnce(mocks.queryCangweiMap, []);
		const w = await mountPage(Cangweitu);
		expect(msg.info).toHaveBeenCalledWith("暂无储位数据");
		// 既有行为：无数据时 xNodes 按 max(len,1)/8 生成 1 行、yNodes 固定 8 列 → 8 个空格子
		const cells = w.findAll(".cell");
		expect(cells.length).toBe(8);
		expect(cells.every(c => c.text() === "")).toBe(true);
	});

	it("接口失败 → 错误提示，不渲染带储位的格子", async () => {
		mocks.queryCangweiMap.mockImplementation((_d: unknown, _s: unknown, fail: (e: unknown) => void) => fail(new Error("boom")));
		const w = await mountPage(Cangweitu);
		expect(msg.error).toHaveBeenCalledWith("仓位数据加载失败");
		// 失败时 allBins 保持空 → 同样是 1×8 虚拟空网格，没有任何储位文字
		const cells = w.findAll(".cell");
		expect(cells.length).toBe(8);
		expect(cells.every(c => c.text() === "")).toBe(true);
	});
});
