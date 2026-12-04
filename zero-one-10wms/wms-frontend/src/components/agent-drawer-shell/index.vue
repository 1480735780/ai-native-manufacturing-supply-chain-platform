<script lang="ts" setup>
import { computed } from "vue";
import { Close, WarningFilled } from "@element-plus/icons-vue";

/**
 * Agent 右侧抽屉通用外壳
 *
 * 从 S1 抽屉（`components/s1-drawer`）的形态 B 布局里抽出：折叠态触发器 + 角标、
 * 遮罩、右侧滑出面板、标题/范围说明/工具区、正文插槽、底部插槽。
 *
 * 设计约束：
 * - `prefix` 决定 BEM 前缀（`s1-drawer` / `s2-drawer`），保证 S1 现有用例与样式选择器不变；
 * - 本组件只管「壳」，不碰任何请求与业务状态，数据与动作全部由插槽传入；
 * - 不引入新的全局样式，样式全部 scoped 在壳内部。
 */

const props = withDefaults(
	defineProps<{
		prefix: string;
		title: string;
		scope?: string;
		visible: boolean;
		pendingCount?: number;
		triggerTitle?: string;
		ariaLabel?: string;
		loading?: boolean;
	}>(),
	{
		scope: "",
		pendingCount: 0,
		triggerTitle: "Agent 抽屉",
		ariaLabel: "Agent 抽屉",
		loading: false,
	},
);

const emit = defineEmits<{
	(event: "update:visible", value: boolean): void;
	(event: "refresh"): void;
}>();

const cls = (suffix: string) => `${props.prefix}__${suffix}`;

const badgeValue = computed(() => props.pendingCount ?? 0);

function open() {
	emit("update:visible", true);
}

function close() {
	emit("update:visible", false);
}

function refresh() {
	emit("refresh");
}
</script>

<template>
	<div :class="prefix">
		<el-badge v-if="!visible" :value="badgeValue" :hidden="badgeValue === 0" :class="[cls('badge'), 'badge']">
			<el-button :class="[cls('trigger'), 'trigger']" :icon="WarningFilled" :title="triggerTitle" @click="open" />
		</el-badge>

		<template v-else>
			<div :class="[cls('mask'), 'mask']" @click="close" />
			<aside :class="[cls('panel'), 'panel']" role="dialog" :aria-label="ariaLabel">
				<header :class="[cls('header'), 'header']">
					<div :class="[cls('heading'), 'heading']">
						<div :class="[cls('title'), 'title']">{{ title }}</div>
						<div v-if="scope" :class="[cls('scope'), 'scope']">{{ scope }}</div>
					</div>
					<div :class="[cls('tools'), 'tools']">
						<slot name="tools" :refresh="refresh">
							<el-button size="small" :loading="loading" @click="refresh">刷新</el-button>
						</slot>
						<el-button size="small" :icon="Close" text :title="`关闭${ariaLabel}`" @click="close" />
					</div>
				</header>

				<div :class="[cls('body'), 'body']">
					<slot />
				</div>

				<footer v-if="$slots.footer" :class="[cls('footer'), 'footer']">
					<slot name="footer" />
				</footer>
			</aside>
		</template>
	</div>
</template>

<style scoped>
.badge {
	position: fixed;
	right: 24px;
	bottom: 96px;
	z-index: 2000;
}

.trigger {
	width: 48px;
	height: 48px;
	border-radius: 50%;
	box-shadow: 0 4px 16px rgb(0 0 0 / 18%);
}

.mask {
	position: fixed;
	inset: 0;
	background: rgb(0 0 0 / 24%);
	z-index: 2000;
}

.panel {
	position: fixed;
	top: 0;
	right: 0;
	bottom: 0;
	width: 460px;
	max-width: 92vw;
	background: #fff;
	z-index: 2001;
	display: flex;
	flex-direction: column;
	box-shadow: -8px 0 24px rgb(0 0 0 / 12%);
}

.header {
	display: flex;
	align-items: flex-start;
	justify-content: space-between;
	gap: 12px;
	padding: 16px 20px;
	border-bottom: 1px solid #ebeef5;
}

.heading {
	min-width: 0;
}

.title {
	font-size: 15px;
	font-weight: 600;
	color: #303133;
}

.scope {
	margin-top: 4px;
	font-size: 12px;
	color: #909399;
	line-height: 1.5;
}

.tools {
	display: flex;
	align-items: center;
	gap: 4px;
	flex-shrink: 0;
}

.body {
	flex: 1;
	overflow-y: auto;
	padding: 12px 20px 20px;
}

.footer {
	padding: 12px 20px;
	border-top: 1px solid #ebeef5;
	font-size: 12px;
	color: #909399;
}
</style>
