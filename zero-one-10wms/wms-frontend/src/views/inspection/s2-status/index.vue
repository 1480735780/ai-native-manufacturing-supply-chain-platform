<template>
	<section class="s2-status">
		<header class="s2-status__head">
			<div>
				<h2 class="s2-status__title">S2 审批就绪</h2>
				<p class="s2-status__sub">只读视图：显示待审批提案的放行缺口与预算档位。缺口不是故障，是待签署或待执行项。</p>
			</div>
			<div class="s2-status__actions">
				<el-input
					v-model="warehouse"
					class="s2-status__warehouse"
					size="small"
					placeholder="仓库（如 W01）"
					@keyup.enter="reload"
				/>
				<el-button size="small" :loading="loading" @click="reload">刷新</el-button>
			</div>
		</header>

		<el-alert v-if="error" type="error" :closable="false" show-icon class="s2-status__error">
			{{ error }}
		</el-alert>

		<div v-else-if="loading && !summary" class="s2-status__loading">
			<el-skeleton :rows="4" animated />
		</div>

		<template v-else-if="summary">
			<div class="s2-status__stats">
				<div class="s2-status__stat">
					<span class="s2-status__stat-value">{{ summary.evaluated }}</span>
					<span class="s2-status__stat-label">参与评估</span>
				</div>
				<div class="s2-status__stat s2-status__stat--ok">
					<span class="s2-status__stat-value">{{ summary.ready }}</span>
					<span class="s2-status__stat-label">已就绪</span>
				</div>
				<div class="s2-status__stat s2-status__stat--warn">
					<span class="s2-status__stat-value">{{ summary.blocked }}</span>
					<span class="s2-status__stat-label">有缺口</span>
				</div>
				<div class="s2-status__stat s2-status__stat--muted">
					<span class="s2-status__stat-value">{{ summary.stale_active }}</span>
					<span class="s2-status__stat-label">过期仍活跃</span>
				</div>
			</div>

			<div class="s2-status__grid">
				<article class="s2-status__card">
					<h3>缺口分布</h3>
					<p v-if="!countRows.length" class="s2-status__empty">当前没有缺口。</p>
					<ul v-else class="s2-status__counts">
						<li v-for="row in countRows" :key="row.code">
							<code>{{ row.code }}</code>
							<span class="s2-status__count">{{ row.proposals }}</span>
						</li>
					</ul>
				</article>

				<article class="s2-status__card">
					<h3>预算</h3>
					<p v-if="!summary.budget?.state" class="s2-status__empty">
						场景 {{ summary.scenario }} 今日尚未开桶（还没有模型调用记账），暂无档位。
					</p>
					<template v-else>
						<p class="s2-status__budget-state">
							<el-tag size="small" :type="budgetTagType">{{ summary.budget.state }}</el-tag>
							<span class="s2-status__muted">场景 {{ summary.scenario }}</span>
							<span
								v-if="summary.budget.admission"
								class="s2-status__admission-item"
								:class="{ 's2-status__admission-item--degrade': summary.budget.admission !== 'ALLOW' }"
							>
								准入 {{ summary.budget.admission }}
							</span>
						</p>
					</template>
				</article>
			</div>

			<article class="s2-status__card">
				<h3>缺口示例</h3>
				<p v-if="!summary.blocked_examples.length" class="s2-status__empty">没有可展示的示例。</p>
				<ul v-else class="s2-status__examples">
					<li v-for="item in summary.blocked_examples" :key="item.proposal_id">
						<p class="s2-status__example-head">
							<span class="s2-status__state">{{ item.state }}</span>
							<span class="s2-status__muted">{{ shortId(item.proposal_id) }}</span>
						</p>
						<ul class="s2-status__buckets">
							<li v-for="bucket in item.buckets" :key="bucket">
								<code>{{ bucket }}</code>
							</li>
						</ul>
					</li>
				</ul>
				<p class="s2-status__hint">
					只展示前 {{ summary.blocked_examples.length }} 条；逐条详情与签章请到右侧「S2 审批」抽屉。
				</p>
			</article>
		</template>
	</section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { getReadinessSummary, sortedCounts, type S2ReadinessSummary } from "apis/s2-readiness-summary";

definePage({
	meta: {
		menuType: "page",
		text: "S2 审批就绪",
		icon: "IconDataAnalysis",
	},
});

const warehouse = ref("W01");
const loading = ref(false);
const error = ref("");
const summary = ref<S2ReadinessSummary | null>(null);

const countRows = computed(() => (summary.value ? sortedCounts(summary.value.counts) : []));
const budgetTagType = computed(() => {
	const state = summary.value?.budget?.state;
	if (state === "DEGRADED_RULE_ONLY" || state === "DEGRADE_C") return "danger";
	if (state === "WARN") return "warning";
	return "success";
});
/** 提案号很长，示例里只留前 20 位便于和抽屉列表对照。 */
const shortId = (id: string) => (id.length > 20 ? `${id.slice(0, 20)}…` : id);

let inflight = 0;

async function reload() {
	const current = ++inflight;
	loading.value = true;
	error.value = "";
	try {
		const payload = await getReadinessSummary({
			warehouse: warehouse.value.trim() || "W01",
			scenario: "B",
			limit: 20,
		});
		if (current === inflight) summary.value = payload;
	} catch (err) {
		if (current === inflight) {
			error.value = err instanceof Error ? err.message : "加载就绪汇总失败";
		}
	} finally {
		if (current === inflight) loading.value = false;
	}
}

onMounted(reload);
onBeforeUnmount(() => {
	inflight += 1; // 卸载后到达的响应一律丢弃
});
</script>

<style scoped>
.s2-status {
	padding: 16px 20px 28px;
	color: var(--el-text-color-primary);
}

.s2-status__head {
	display: flex;
	align-items: flex-start;
	justify-content: space-between;
	gap: 16px;
	margin-bottom: 16px;
}

.s2-status__title {
	margin: 0 0 4px;
	font-size: 18px;
	font-weight: 600;
}

.s2-status__sub {
	margin: 0;
	font-size: 12px;
	color: var(--el-text-color-secondary);
}

.s2-status__actions {
	display: flex;
	align-items: center;
	gap: 8px;
}

.s2-status__warehouse {
	width: 140px;
}

.s2-status__error {
	margin-bottom: 16px;
}

.s2-status__stats {
	display: grid;
	grid-template-columns: repeat(4, minmax(0, 1fr));
	gap: 12px;
	margin-bottom: 16px;
}

.s2-status__stat {
	display: flex;
	flex-direction: column;
	gap: 2px;
	padding: 12px 14px;
	border: 1px solid var(--el-border-color-lighter);
	border-radius: 8px;
	background: var(--el-bg-color);
}

.s2-status__stat--ok {
	border-color: var(--el-color-success-light-5);
}

.s2-status__stat--warn {
	border-color: var(--el-color-warning-light-5);
}

.s2-status__stat-value {
	font-size: 22px;
	font-weight: 600;
	line-height: 1.2;
}

.s2-status__stat-label {
	font-size: 12px;
	color: var(--el-text-color-secondary);
}

.s2-status__grid {
	display: grid;
	grid-template-columns: repeat(2, minmax(0, 1fr));
	gap: 12px;
	margin-bottom: 12px;
}

.s2-status__card {
	padding: 14px 16px;
	border: 1px solid var(--el-border-color-lighter);
	border-radius: 8px;
	background: var(--el-bg-color);
}

.s2-status__card h3 {
	margin: 0 0 10px;
	font-size: 14px;
	font-weight: 600;
}

.s2-status__counts,
.s2-status__examples,
.s2-status__buckets {
	margin: 0;
	padding: 0;
	list-style: none;
}

.s2-status__counts li {
	display: flex;
	align-items: center;
	justify-content: space-between;
	padding: 4px 0;
	font-size: 13px;
	border-bottom: 1px dashed var(--el-border-color-lighter);
}

.s2-status__count {
	font-weight: 600;
}

.s2-status__examples > li {
	padding: 8px 0;
	border-bottom: 1px dashed var(--el-border-color-lighter);
}

.s2-status__example-head {
	margin: 0;
	font-size: 13px;
}

.s2-status__state {
	font-weight: 600;
	margin-right: 8px;
}

.s2-status__buckets {
	display: flex;
	flex-wrap: wrap;
	gap: 4px 8px;
	margin-top: 6px;
}

.s2-status__buckets code,
.s2-status__counts code {
	font-size: 12px;
	color: var(--el-color-warning-dark-2);
}

.s2-status__empty {
	margin: 0;
	font-size: 13px;
	color: var(--el-text-color-secondary);
}

.s2-status__muted {
	font-size: 12px;
	color: var(--el-text-color-secondary);
}

.s2-status__hint {
	margin: 10px 0 0;
	font-size: 12px;
	color: var(--el-text-color-secondary);
}

.s2-status__budget-state {
	display: flex;
	align-items: center;
	gap: 8px;
	margin: 0 0 8px;
}

.s2-status__admission-item {
	margin-right: 12px;
	font-size: 12px;
}

.s2-status__admission-item--degrade {
	color: var(--el-color-danger);
	font-weight: 600;
}
</style>
