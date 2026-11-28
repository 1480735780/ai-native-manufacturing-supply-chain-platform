// 储位管理（wms-c3-chuweiguanli）接口
import Request from "../request";

const cleanParams = data => {
	const result = {};
	Object.keys(data || {}).forEach(key => {
		const value = data[key];
		if (value !== "" && value !== null && value !== undefined) {
			result[key] = value;
		}
	});
	return result;
};

/** 列表查询统一封装：成功回调分页数据 {pageIndex, pageSize, total, pages, rows}，失败回调 */
const requestList = async (url, data, success, fail) => {
	try {
		const res = await Request.requestForm(Request.GET, url, cleanParams(data));
		if (res.data !== undefined && res.data !== null) {
			success(res.data);
			return;
		}
		throw res;
	} catch (err) {
		console.warn(err);
		fail(err);
	}
};

/** 仓储定义-仓库名称下拉列表 */
export const getStoreNameList = (success, fail) =>
	requestList("/chuweiguanli/cangkudingyi/query-cangku-name-list", {}, success, fail);

/** 储位信息分页查询（条件：仓库/库位编码/库位条码/库位类型/xyz 坐标） */
export const queryChuweiList = (data, success, fail) =>
	requestList("/chuweiguanli/chuweidingyi/query-chuwei", data, success, fail);

/**
 * 空储位分页查询。
 * 后端 query DTO 的参数名是 chuweibaima（DAO 映射到 ku_wei_bian_ma=?），行字段却是 chuweibianma；
 * 未知参数会被 C++ 的 API_HANDLER_QUERY_PARAM 静默忽略，所以这里把页面用的行字段名翻译成查询参数名。
 */
export const queryKongChuweiList = (data, success, fail) => {
	const { chuweibianma, ...rest } = data || {};
	return requestList(
		"/chuweiguanli/kongchuwei/get-kongchuwei-list",
		{ ...rest, chuweibaima: chuweibianma },
		success,
		fail,
	);
};

/** 可用储位分页查询 */
export const queryUsefulBinList = (data, success, fail) =>
	requestList("/chuweiguanli/keyongchuwei/query-usefulbin-list", data, success, fail);

/** 仓位图数据查询（列表：仓库/库位编码/xnode 行/ynode 列/znode 层/colour 颜色/tincount 托盘数） */
export const queryCangweiMap = (data, success, fail) =>
	requestList("/chuweiguanli/cangweitu/query-store", data, success, fail);

/** 保存二进制内容为文件下载 */
export const saveBlob = (blob, filename) => {
	const url = window.URL.createObjectURL(blob);
	const link = document.createElement("a");
	link.href = url;
	link.download = filename;
	document.body.appendChild(link);
	link.click();
	document.body.removeChild(link);
	window.URL.revokeObjectURL(url);
};

/** 后端导出的真实文件类型；其它 content-type（JSON 错误体、404 文本）一律视为失败 */
const EXCEL_MIME = /application\/vnd\.openxmlformats-officedocument\.spreadsheetml\.sheet|application\/octet-stream/i;

/**
 * 导出结果判定：HTTP 200 但 body 是 JSON/文本错误体时，http 拦截器因 "code" in Blob 为 false 会原样 resolve，
 * 不校验 content-type 就会把错误体存成 .xlsx。这里把非 Excel 的 blob 读成文本抛给 fail。
 */
const unwrapExportBlob = async res => {
	const blob = res && res.data;
	if (!(blob instanceof Blob) || blob.size === 0) {
		throw new Error("导出内容为空");
	}
	if (!EXCEL_MIME.test(blob.type || "")) {
		const text = ((await readBlobText(blob)) || "").slice(0, 200);
		const error = new Error(`导出返回非 Excel 内容：${text || blob.type || "未知类型"}`);
		error.body = text;
		throw error;
	}
	return blob;
};

/** jsdom 的 Blob 没有 .text()，用 FileReader 兜底；浏览器里直接走原生 */
const readBlobText = blob =>
	typeof blob.text === "function"
		? blob.text()
		: new Promise((resolve, reject) => {
				const reader = new FileReader();
				reader.onload = () => resolve(String(reader.result || ""));
				reader.onerror = () => reject(reader.error);
				reader.readAsText(blob);
			});

/** 储位明细导出（POST，body: {biaoshi: [库位编码]}，空数组导出全部，返回 Excel 文件流） */
export const exportChuweiDetail = (success, fail) =>
	Request.requestJson(Request.POST, "/chuweiguanli/chuweidingyi/dao-chu-chu-wei", { biaoshi: [] }, { responseType: "blob" })
		.then(unwrapExportBlob)
		.then(blob => success(blob))
		.catch(err => {
			console.warn(err);
			fail(err);
		});

/**
 * 储位明细导入（multipart 上传，后端读取字段名 file0、file1...）。
 * 后端控制器只记录最后一行的写入结果：末行成功 → {code:10000, data:"OK"}；末行失败 → 空响应体。
 * http 拦截器对空体会因 "code" in "" 抛 TypeError 变成 reject，页面拿到的是网络错误形态，
 * 所以这里把「空体」归一成明确的 FAIL 形态，避免页面把写入失败说成网络故障。
 */
export const importChuweiDetail = (file, success, fail) =>
	Request.postFile("/chuweiguanli/chuweidingyi/dao-ru-chu-wei", { file0: file })
		.then(res => {
			// 成功体固定是 {code:10000, data:"OK"}；data 不是非空字符串就按「后端返回了非成功体」处理
			if (res && typeof res.data === "string" && res.data !== "") {
				success(res);
				return;
			}
			const error = new Error("部分储位写入失败（后端返回空响应体）");
			error.code = "IMPORT_PARTIAL_FAIL";
			throw error;
		})
		.catch(err => {
			console.warn(err);
			fail(err);
		});
