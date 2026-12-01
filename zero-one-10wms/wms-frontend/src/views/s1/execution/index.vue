<script lang="ts" setup>
// S1 执行台（只读）：把 /outbound/s1/ops-snapshot 的快照摊平成一张队列表。
//
// 这里刻意只做「看」：
// - 任何动作端点都要过 X-S1-Exec-Grant + 幂等 + 范围三道门，浏览器直连拿不到票据；
// - `s1.m3.write-enabled` 默认 false，动作端点返回 `M3_DRY_RUN_NO_WRITE`；
//   所以在执行台上放按钮只会制造「以为已经改了账本」的误判。
// 等 M3 逐动作放行并由网关注入票据之后，再单独开「执行/恢复台」。
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { describeExecution, fetchOpsSnapshot } from "@/apis/s1";

definePage({
	meta: {
		menuType: "page",
		text: "S1 执行台",
		icon: "IconSetting",
	},
});

type SnapshotCard = Record<string, any>;

const warehouseCode = ref("");
const loading = ref(false);
const snapshot = ref<Record<string, any> | null>(null);
const errorText = ref("");

/** 快照里没有卡片数组时按空处理，避免页面整块报错 */
const cards = computed<SnapshotCard[]>(() => {
	const raw = snapshot.value?.cards ?? snapshot.value?.cardList ?? [];
	return Array.isArray(raw) ? raw : [];
});

/** 各状态的堆头，只统计存在的状态，避免出现一排 0 */
const stateCounts = computed<Array<{ state: string; count: number }>>(() => {
	const map = new Map<string, number>();
	for (const card of cards.value) {
		const state = String(card?.state ?? "UNKNOWN");
		map.set(state, (map.get(state) ?? 0) + 1);
	}
	return [...map.entries()]
		.map(([state, count]) => ({ state, count }))
		.sort((a, b) => b.count - a.count);
});

/** 超过分钟级 SLA 的卡片数：快照若已给出 overdue 标记则以其为准 */
const overdueCount = computed(
	() => cards.value.filter((card) => card?.overdue === true || card?.slaBreached === true).length,
);

/** 演练态提示：快照里的 executionStage 为 M3_DRY_RUN_NO_WRITE 时顶部常驻 */
const stageHint = computed(() => {
	const stage = snapshot.value?.executionStage ?? snapshot.value?.stage;
	if (!stage) return null;
	return describeExecution({ stage });
});

async function load(): Promise<void> {
	loading.value = true;
	errorText.value = "";
	try {
		const data = await fetchOpsSnapshot(
			warehouseCode.value ? { warehouseCode: warehouseCode.value } : {},
		);
		snapshot.value = (data ?? null) as Record<string, any> | null;
	} catch (error: any) {
		snapshot.value = null;
		errorText.value = error?.message ?? String(error);
		ElMessage.error(`读取 S1 快照失败：${errorText.value}`);
	} finally {
		loading.value = false;
	}
}

onMounted(load);
</script>

<template>
	<div class="s1-execution">
		<el-alert
			type="info"
			:closable="false"
			show-icon
			title="只读视图：这里不触发任何动作。动作端点需要执行票据，且 s1.m3.write-enabled 默认关闭（返回 M3_DRY_RUN_NO_WRITE）。"
		/>

		<el-alert
			v-if="stageHint"
			class="stage-hint"
			:type="stageHint.tone === 'warning' ? 'warning' : 'success'"
			:closable="false"
			show-icon
			:title="`当前执行阶段：${stageHint.text}`"
		/>

		<el-form inline class="toolbar">
			<el-form-item label="仓库">
				<el-input
					v-model="warehouseCode"
					placeholder="留空为默认仓（W01）"
					clearable
					style="width: 220px"
					@keyup.enter="load"
				/>
			</el-form-item>
			<el-form-item>
				<el-button type="primary" :loading="loading" @click="load">刷新快照</el-button>
			</el-form-item>
		</el-form>

		<el-empty v-if="!loading && !snapshot && !errorText" description="还没有读到快照" />

		<template v-if="snapshot">
			<div class="summary">
				<el-tag type="info">卡片 {{ cards.length }}</el-tag>
				<el-tag v-for="item in stateCounts" :key="item.state" :type="item.state === 'PENDING_ACTION' ? 'warning' : 'info'">
					{{ item.state }} {{ item.count }}
				</el-tag>
				<el-tag v-if="overdueCount" type="danger">超时 {{ overdueCount }}</el-tag>
			</div>

			<el-table v-loading="loading" :data="cards" border stripe size="small" class="cards">
				<el-table-column prop="cardId" label="卡片" min-width="180" show-overflow-tooltip />
				<el-table-column prop="cardType" label="类型" min-width="150" show-overflow-tooltip />
				<el-table-column prop="state" label="状态" width="160" />
				<el-table-column prop="ownerRole" label="主责岗" width="140" />
				<el-table-column prop="warehouseCode" label="仓库" width="110" />
				<el-table-column label="剩余 SLA" width="120">
					<template #default="{ row }">
						<span>{{ row.remainingSlaMinutes ?? row.slaMinutes ?? "—" }}</span>
					</template>
				</el-table-column>
				<el-table-column prop="updatedAt" label="更新时间" min-width="180" show-overflow-tooltip />
			</el-table>

			<el-collapse class="raw">
				<el-collapse-item title="原始快照（排查用）" name="raw">
					<pre class="raw-json">{{ JSON.stringify(snapshot, null, 2) }}</pre>
				</el-collapse-item>
			</el-collapse>
		</template>
	</div>
</template>

<style scoped>
.s1-execution {
	display: flex;
	flex-direction: column;
	gap: 12px;
	padding: 16px;
}

.stage-hint {
	margin-top: -4px;
}

.toolbar {
	margin: 0;
}

.summary {
	display: flex;
	flex-wrap: wrap;
	gap: 8px;
}

.raw-json {
	max-height: 320px;
	overflow: auto;
	font-size: 12px;
	line-height: 1.4;
}
</style>
