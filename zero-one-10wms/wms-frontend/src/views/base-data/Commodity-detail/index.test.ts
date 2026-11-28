import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { nextTick } from "vue";

/**
 * 商品明细只读页面（F-003）的组件级契约测试。
 * 后端 wms-j5-basezl 本机未运行，这里 mock 掉 apis 层，只锁定：
 *   页面 → apis 的调用口径（分页/条件参数、query-one 的 shpBianMa 实参）
 *   后端字段 → 表格列 / 抽屉字段的对齐（与 Java GoodsContractTest 互为两端锁定）
 *   只读：结构上不存在新增/删除/导出/导入入口
 *
 * definePage 是 unplugin-vue-router 的编译期宏，vitest 不加载该插件，必须在页面模块求值前注入空实现。
 * ElMessage 是 element-plus 的 ESM 具名导出，vi.spyOn 不可配置，只能用 vi.mock 的 partial 工厂替换。
 * 页面不再依赖 Pinia（已移除无行为的 usePermission），因此本文件刻意不装 Pinia，以证明耦合已解除。
 */
vi.stubGlobal("definePage", vi.fn());

const mocks = vi.hoisted(() => ({
	listGoods: vi.fn(),
	getGoodsDetail: vi.fn(),
	saveBlob: vi.fn(),
	elMessage: Object.assign(vi.fn(), {
		success: vi.fn(),
		warning: vi.fn(),
		error: vi.fn(),
		info: vi.fn(),
	}),
}));

vi.mock("@/apis/base-data/index.js", () => mocks);
vi.mock("element-plus", async importOriginal => {
	const actual = await importOriginal<typeof import("element-plus")>();
	return { ...actual, ElMessage: mocks.elMessage };
});

import GoodsDetailPage from "./index.vue";

/** 与 GoodsListDTO 对齐的一行（表格展示的 9 个业务列） */
const goodsRow = (extra: Record<string, unknown> = {}) => ({
	shpBianMa: "20222",
	shpMingCheng: "蔗糖",
	ywMingCheng: "sucrose",
	categoryCode: "2",
	shlDanWei: "斤",
	shpGuiGe: "支",
	shpTiaoMa: "AD001",
	bzhiQi: "360",
	chpShuXing: "日用",
	sysCompanyCode: "X00001",
	...extra,
});

/** 与 GoodsDetailDTO 对齐的详情（抽屉 21 个字段，取值刻意可辨识） */
const goodsDetail = () => ({
	shpBianMa: "20222",
	shpMingCheng: "蔗糖",
	ywMingCheng: "sucrose",
	rwMingCheng: "スクロース",
	shpPinPai: "可口可乐",
	categoryCode: "2",
	chpShuXing: "日用",
	shpTiaoMa: "AD001",
	shlDanWei: "斤",
	shpGuiGe: "支",
	bzhiQi: "360",
	tiJiCm: "125000",
	zhlKg: "50",
	jshDanWei: "箱",
	chlShl: "50",
	sysCompanyCode: "X00001",
	sku: "件-箱",
	minStock: "77",
	acceptanceDays: "240",
	mpDanCeng: "5",
	mpCengGao: "6",
});

const page = (rows: unknown[], total = rows.length) => ({ pageIndex: 1, pageSize: 10, total, pages: 1, rows });

const okOnce = (fn: ReturnType<typeof vi.fn>, data: unknown) =>
	fn.mockImplementation((_d: unknown, success: (d: unknown) => void) => success(data));
const failOnce = (fn: ReturnType<typeof vi.fn>, err: unknown = { code: 9999, message: "操作失败" }) =>
	fn.mockImplementation((_d: unknown, _s: unknown, fail: (e: unknown) => void) => fail(err));

let wrapper: ReturnType<typeof mount> | null = null;

const mountPage = async () => {
	wrapper = mount(GoodsDetailPage, { attachTo: document.body, global: { plugins: [ElementPlus] } });
	await flushPromises();
	await nextTick();
	return wrapper;
};

const headerTexts = async (w: Awaited<ReturnType<typeof mountPage>>) => {
	await nextTick();
	return w.findAll("thead th").map(th => th.text());
};

const buttonByText = (w: Awaited<ReturnType<typeof mountPage>>, text: string) =>
	w.findAll("button").find(b => b.text() === text);

const msg = mocks.elMessage;

beforeEach(() => {
	for (const fn of [mocks.listGoods, mocks.getGoodsDetail, mocks.saveBlob]) fn.mockReset();
	msg.mockReset();
	msg.success.mockReset();
	msg.warning.mockReset();
	msg.error.mockReset();
	msg.info.mockReset();
	vi.spyOn(console, "warn").mockImplementation(() => {});
});
afterEach(() => {
	wrapper?.unmount();
	wrapper = null;
	document.body.innerHTML = "";
	vi.restoreAllMocks();
});

describe("商品明细只读页面（Commodity-detail）", () => {
	it("挂载即以 pageIndex=1/pageSize=10 拉列表，表格显示后端列表字段", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		const w = await mountPage();
		expect(mocks.listGoods).toHaveBeenCalledTimes(1);
		expect(mocks.listGoods.mock.calls[0][0]).toEqual({
			pageIndex: 1,
			pageSize: 10,
			shpMingCheng: "",
			shpBianMa: "",
		});
		const text = w.text();
		for (const v of ["20222", "蔗糖", "sucrose", "斤", "支", "AD001", "360", "日用"]) expect(text).toContain(v);
	});

	it("表头不含「品牌」——GoodsListDTO 不返回 shpPinPai，该列已移除", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		const w = await mountPage();
		expect(await headerTexts(w)).toEqual([
			"序号",
			"商品编码",
			"商品名称",
			"英文名",
			"商品类目",
			"计量单位",
			"规格",
			"条码",
			"保质期",
			"产品属性",
			"操作",
		]);
		expect(w.text()).not.toContain("品牌");
	});

	it("输入名称/编码点查询：条件原样传给 listGoods 且 pageIndex 回到 1", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		const w = await mountPage();
		const inputs = w.findAll("input");
		await inputs[0].setValue("蔗糖");
		await inputs[1].setValue("202");
		await buttonByText(w, "查询")!.trigger("click");
		await flushPromises();
		expect(mocks.listGoods).toHaveBeenCalledTimes(2);
		expect(mocks.listGoods.mock.calls[1][0]).toEqual({
			pageIndex: 1,
			pageSize: 10,
			shpMingCheng: "蔗糖",
			shpBianMa: "202",
		});
	});

	it("点「查看」以 shpBianMa 调 getGoodsDetail，抽屉渲染详情字段（含列表没有的品牌/SKU/最小库存）", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		okOnce(mocks.getGoodsDetail, goodsDetail());
		const w = await mountPage();
		await buttonByText(w, "查看")!.trigger("click");
		await flushPromises();
		await nextTick();
		expect(mocks.getGoodsDetail).toHaveBeenCalledTimes(1);
		expect(mocks.getGoodsDetail.mock.calls[0][0]).toBe("20222");
		const body = document.body.textContent ?? "";
		for (const label of ["商品编码", "商品名称", "英文名", "日文名", "商品品牌", "商品类目", "产品属性", "条码", "计量单位", "规格", "保质期", "体积(cm³)", "重量(kg)", "拆零单位", "拆零数量", "货主客户", "SKU", "最小库存", "验收天数", "码盘单层", "码盘层高"]) {
			expect(body).toContain(label);
		}
		for (const v of ["可口可乐", "スクロース", "件-箱", "77", "125000", "240", "5", "6"]) expect(body).toContain(v);
	});

	it("详情接口失败（后端 JsonVO.fail）时抽屉回退显示行数据，品牌等详情专属字段显示 -", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		failOnce(mocks.getGoodsDetail);
		const w = await mountPage();
		await buttonByText(w, "查看")!.trigger("click");
		await flushPromises();
		await nextTick();
		expect(mocks.getGoodsDetail).toHaveBeenCalledTimes(1);
		expect(msg.error).not.toHaveBeenCalled();
		const body = document.body.textContent ?? "";
		expect(body).toContain("蔗糖");
		expect(body).toContain("sucrose");
		expect(body).not.toContain("可口可乐");
		expect(body).toContain("-");
	});

	it("列表加载失败提示「商品明细数据加载失败」", async () => {
		failOnce(mocks.listGoods);
		const w = await mountPage();
		expect(msg.error).toHaveBeenCalledTimes(1);
		expect(msg.error.mock.calls[0][0]).toBe("商品明细数据加载失败");
		expect(w.findAll("tbody tr.el-table__row")).toHaveLength(0);
	});

	it("只读：页面只有查询/查看按钮，无新增/删除/导出/导入/修改入口", async () => {
		okOnce(mocks.listGoods, page([goodsRow()]));
		const w = await mountPage();
		// 「关闭」是详情抽屉的底部按钮：el-drawer 用 v-show 隐藏，未打开时也渲染在 DOM 里；它不是写操作
		const buttons = w.findAll("button").map(b => b.text()).filter(Boolean);
		expect(buttons).toEqual(["查询", "查看", "关闭"]);
		const text = w.text();
		for (const forbidden of ["新增", "录入", "删除", "导出", "导入", "修改", "编辑"]) expect(text).not.toContain(forbidden);
		expect(mocks.saveBlob).not.toHaveBeenCalled();
	});

	it("空列表：无数据行，不报错", async () => {
		okOnce(mocks.listGoods, page([]));
		const w = await mountPage();
		expect(w.findAll("tbody tr.el-table__row")).toHaveLength(0);
		expect(msg.error).not.toHaveBeenCalled();
	});
});
