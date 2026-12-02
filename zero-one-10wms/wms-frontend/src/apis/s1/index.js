// S1 异常自愈 Agent 的动作端点封装（j6 / j7 / j2-msgmw）
//
// 这些端点都在「票据 + 幂等 + 范围」三道门之后，前端只能负责把请求体凑齐：
// - POST 需要 X-S1-Exec-Grant 头时由后端网关注入；浏览器直连拿不到票据，
//   所以本文件默认只在同源网关下可用。
// - `s1.m3.write-enabled` 默认 false，此时端点返回 `stage=M3_DRY_RUN_NO_WRITE`、
//   `executed=false`，前端必须按「演练」展示，不能当成已经改了账本。
import Request from "../request";

// —— 读取类 ——

// 巡检快照（j7）：卡片、队列、执行态都在这份快照里
export function fetchOpsSnapshot(data) {
	return Request.requestForm(Request.GET, "/outbound/s1/ops-snapshot", data);
}

// 幂等查询（j6 / j7 / j2-msgmw 各一份，路径不同）
export function fetchIdempotency(service, key) {
	const path = {
		j6: "/stock/s1/idempotency/",
		j7: "/outbound/s1/idempotency/",
		j2: "/msgmw/s1/idempotency/",
	}[service];
	if (!path) {
		return Promise.reject(new Error(`未知的幂等账本：${service}`));
	}
	return Request.requestForm(Request.GET, path + encodeURIComponent(key), {});
}

// 恢复台守卫（Python）：只有 PARTIAL_FAILED 放行 resume，其余给阻断原因
export function fetchExecutionGuard(executionId, data) {
	return Request.requestForm(
		Request.GET,
		`/agent/s1/executions/${encodeURIComponent(executionId)}/guard`,
		data ?? {},
	);
}

// 恢复台步骤（Python，F-077）：逐步骤的状态与失败码，只读
export function fetchExecutionSteps(executionId, data) {
	return Request.requestForm(
		Request.GET,
		`/agent/s1/executions/${encodeURIComponent(executionId)}/steps`,
		data ?? {},
	);
}

// —— 动作类（全部默认 dry_run） ——

// M3 首个真实写端点（j7）：外包派工
export function dispatchOutsource(data) {
	return Request.requestJson(Request.POST, "/outbound/s1/outsource-dispatch", data);
}

// 补偿（j7）：撤销已派工的外包单，必须带 dispatchId 与 stepSeq
export function compensateOutsource(data) {
	return Request.requestJson(Request.POST, "/outbound/s1/outsource-dispatch/compensate", data);
}

// TTL 到期释放（j6）：把 reserved_high_qty 还回可用量
export function releaseExpiredReservation(data) {
	return Request.requestJson(Request.POST, "/stock/s1/ttl-release", data);
}

// 促销锁（j6）：把可用量转成 locked_temp_qty
export function lockForPromotion(data) {
	return Request.requestJson(Request.POST, "/stock/s1/ttl-promo-lock", data);
}

// 促销锁释放（j6）：把 locked_temp_qty 还回可用量
export function restorePromotionLock(data) {
	return Request.requestJson(Request.POST, "/stock/s1/ttl-restore", data);
}

// 客户通知（j2-msgmw）：入 Outbox，不代表已发出
export function notifyCustomer(data) {
	return Request.requestJson(Request.POST, "/msgmw/s1/customer-notice", data);
}

// 货主清货通知（j2-msgmw）：入 Outbox
export function notifyOwnerClearance(data) {
	return Request.requestJson(Request.POST, "/msgmw/s1/owner-clearance-notice", data);
}

// 灰区清货转移（j6）：当前被账本桶口径阻塞（TRANSFER_IN 只接受 IN_TRANSIT），
// 端点会返回 409/422；保留封装是为了口径确定后前端不用改。
export function transferGrayClearance(data) {
	return Request.requestJson(Request.POST, "/stock/s1/gray-clearance-transfer", data);
}

// 执行结果判定：前端展示「演练 / 已执行」的唯一依据
export function describeExecution(vo) {
	if (!vo) {
		return { text: "无回执", tone: "muted" };
	}
	if (vo.dryRun || vo.stage === "M3_DRY_RUN_NO_WRITE") {
		return { text: "演练（未写账本）", tone: "warning" };
	}
	if (vo.deduped) {
		return { text: "重复请求，复用既有回执", tone: "info" };
	}
	if (vo.replayed) {
		return { text: "幂等回放", tone: "info" };
	}
	return { text: "已执行", tone: "success" };
}
