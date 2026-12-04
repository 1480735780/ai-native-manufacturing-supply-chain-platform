<script lang="ts" setup>
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { storeToRefs } from "pinia";
import { ElMessage, ElMessageBox } from "element-plus";

import { useUserStore } from "stores/user";
import {
	allowedActions,
	getProposal,
	getReadiness,
	listManifests,
	listProposals,
	normalizeS2Error,
	primaryS2Role,
	signProposal,
	S2_ACTION_LABEL,
	S2_ROLE_LABEL,
	S2_SIGNATURE_LABEL,
	S2_STATE_LABEL,
	type S2ApprovalRole,
	type S2Manifest,
	type S2Proposal,
	type S2Readiness,
	type S2Signature,
	type S2SignatureKind,
} from "apis/s2-proposals";
import AgentDrawerShell from "components/agent-drawer-shell/index.vue";

/**
 * S2 入库预约与智能上架 Agent · 提案审批右侧抽屉
 *
 * 形态与 S1 抽屉一致（默认折叠，右上角开关展开），但数据面是 `/agent/s2/*`：
 * - 列表：按仓库/场景拉提案，点击查看详情（含证据 Manifest 与签章历史）；
 * - 动作：只渲染 `allowedActions()` 允许的按钮，真正的权限边界在后端（403 兜底）；
 * - 边界：`s2_qa` 只有「会签 / 质量否决」，没有「批准」；任何角色在 `EXECUTING` 及终态都不能再签；
 * - 本抽屉**不放行执行、不切 live**，批准只把提案推进到 `APPROVED`。
 */

const WAREHOUSE = "W01";
const SCENARIO = "B" as const;

const userStore = useUserStore();
const { getUser } = storeToRefs(userStore);

const visible = ref(false);
const loading = ref(false);
const detailLoading = ref(false);
const signing = ref(false);
const error = ref<string | null>(null);
const proposals = ref<S2Proposal[]>([]);
const selectedId = ref<string | null>(null);
const detail = ref<S2Proposal | null>(null);
const signatures = ref<S2Signature[]>([]);
const readiness = ref<S2Readiness | null>(null);
const manifests = ref<S2Manifest[]>([]);

const role = computed<S2ApprovalRole | null>(() => primaryS2Role(getUser.value?.roles as string[] | undefined));
const roleLabel = computed(() => (role.value ? S2_ROLE_LABEL[role.value] : "无 S2 审批角色"));
const selected = computed(() => detail.value);
const pendingCount = computed(() => proposals.value.filter((item) => item.state === "PENDING_APPROVAL").length);

const actions = computed<S2SignatureKind[]>(() => {
	if (!selected.value) {
		return [];
	}
	return allowedActions(selected.value, signatures.value, role.value);
});

function stateLabel(state: string): string {
	return S2_STATE_LABEL[state] ?? state;
}

function actionText(kind: string): string {
	return S2_SIGNATURE_LABEL[kind] ?? kind;
}

function actionLabelOf(proposal: S2Proposal): string {
	return S2_ACTION_LABEL[proposal.action_code] ?? proposal.action_code;
}

function manifestTime(manifest: S2Manifest): string {
	return manifest.tick_at ? manifest.tick_at.replace("T", " ").slice(0, 19) : "-";
}

function signatureLine(signature: S2Signature): string {
	const who = S2_ROLE_LABEL[signature.role as S2ApprovalRole] ?? signature.role;
	const when = signature.created_at ? signature.created_at.replace("T", " ").slice(0, 19) : "";
	const suffix = signature.superseded_at ? "（已被修订作废）" : "";
	return `${who} · ${actionText(signature.kind)} · #${signature.approval_seq}${when ? " · " + when : ""}${suffix}`;
}

async function loadList() {
	loading.value = true;
	error.value = null;
	try {
		const [list, manifestPage] = await Promise.all([
			listProposals({ warehouse: WAREHOUSE, scenario: SCENARIO }),
			listManifests({ warehouse: WAREHOUSE, scenario: "B" }).catch(() => ({ items: [], count: 0 })),
		]);
		proposals.value = list.items;
		manifests.value = manifestPage.items;
		if (!selectedId.value && proposals.value.length > 0) {
			await selectProposal(proposals.value[0].proposal_id);
		}
	} catch (cause) {
		error.value = normalizeS2Error(cause).message;
		proposals.value = [];
	} finally {
		loading.value = false;
	}
}

async function selectProposal(proposalId: string) {
	selectedId.value = proposalId;
	detailLoading.value = true;
	try {
		const payload = await getProposal(proposalId);
		detail.value = payload.proposal;
		signatures.value = payload.signatures;
		// 预检是只读旁路：拿不到就退化成「未取到」，不能挡住详情与签章。
		readiness.value = await getReadiness(proposalId).catch(() => null);
	} catch (cause) {
		error.value = normalizeS2Error(cause).message;
		detail.value = null;
		signatures.value = [];
		readiness.value = null;
	} finally {
		detailLoading.value = false;
	}
}

async function submit(kind: S2SignatureKind) {
	const proposal = selected.value;
	if (!proposal || !role.value) {
		return;
	}
	let reasonCode: string | null = null;
	let reasonDetail: string | null = null;
	if (kind === "REJECT" || kind === "VETO") {
		const prompt = await ElMessageBox.prompt(
			kind === "VETO" ? "质量否决必须填写原因码，例如 TEMP_DEVIATION" : "驳回必须填写原因码，例如 EVIDENCE_MISSING",
			kind === "VETO" ? "质量否决" : "驳回提案",
			{ confirmButtonText: "提交", cancelButtonText: "取消", inputPattern: /^[A-Z][A-Z0-9_]{2,31}$/, inputErrorMessage: "原因码为大写字母/数字/下划线，3~32 位" },
		).catch(() => null);
		if (!prompt) {
			return;
		}
		reasonCode = prompt.value.trim();
		reasonDetail = null;
	}
	signing.value = true;
	try {
		await signProposal(proposal.proposal_id, {
			kind,
			role: role.value,
			revision: proposal.current_revision,
			option_id: kind === "APPROVE_AS_IS" ? selectedOptionId(proposal) : null,
			reason_code: reasonCode,
			reason_detail: reasonDetail,
		});
		ElMessage.success(`${actionText(kind)}已提交`);
		await loadList();
		if (selectedId.value) {
			await selectProposal(selectedId.value);
		}
	} catch (cause) {
		ElMessage.error(normalizeS2Error(cause).message);
	} finally {
		signing.value = false;
	}
}

function selectedOptionId(proposal: S2Proposal): string | null {
	return proposal.selected_option_id ?? null;
}

function open() {
	visible.value = true;
}

function close() {
	visible.value = false;
}

watch(visible, (next) => {
	if (next) {
		void loadList();
	}
});

onBeforeUnmount(() => {
	proposals.value = [];
	detail.value = null;
	readiness.value = null;
});

defineExpose({ loadList, selectProposal, submit });
</script>

<template>
	<AgentDrawerShell
		prefix="s2-drawer"
		title="S2 上架提案审批"
		:scope="`当前角色：${roleLabel} · 仓库 ${WAREHOUSE} · 场景 B（仍不放行执行/live）`"
		:visible="visible"
		:pending-count="pendingCount"
		:loading="loading"
		trigger-title="S2 上架提案审批"
		aria-label="S2 上架提案审批"
		@update:visible="visible = $event"
		@refresh="loadList"
	>
		<div v-if="error" class="s2-drawer__error" role="alert">
			<el-alert :title="error" type="error" :closable="false" show-icon />
		</div>

		<el-skeleton v-else-if="loading" :rows="4" animated />

		<el-empty v-else-if="proposals.length === 0" description="暂无待审批提案" />

		<template v-else>
			<ul class="s2-drawer__list">
				<li
					v-for="proposal in proposals"
					:key="proposal.proposal_id"
					class="s2-drawer__item"
					:class="{ 's2-drawer__item--active': proposal.proposal_id === selectedId }"
					@click="selectProposal(proposal.proposal_id)"
				>
					<div class="s2-drawer__item-title">
						<span class="s2-drawer__code">{{ actionLabelOf(proposal) }}</span>
						<el-tag size="small" :type="proposal.state === 'PENDING_APPROVAL' ? 'warning' : 'info'">
							{{ stateLabel(proposal.state) }}
						</el-tag>
					</div>
					<div class="s2-drawer__item-meta">
						<span>{{ proposal.proposal_id }}</span>
						<span>修订 {{ proposal.current_revision }}</span>
					</div>
				</li>
			</ul>

			<section v-if="detail" class="s2-drawer__detail" :aria-label="`提案 ${detail.proposal_id} 详情`">
				<el-skeleton v-if="detailLoading" :rows="3" animated />
				<template v-else>
					<h4 class="s2-drawer__section">提案</h4>
					<dl class="s2-drawer__kv">
						<dt>动作码</dt>
						<dd>{{ detail.action_code }}（{{ actionLabelOf(detail) }}）</dd>
						<dt>状态</dt>
						<dd>{{ stateLabel(detail.state) }}</dd>
						<dt>owner 角色</dt>
						<dd>{{ S2_ROLE_LABEL[detail.owner_role as S2ApprovalRole] ?? detail.owner_role }}</dd>
						<dt>证据 Manifest</dt>
						<dd>{{ detail.manifest_id ?? "未绑定（live 前必须绑定）" }}</dd>
					</dl>

					<h4 class="s2-drawer__section">放行预检（live）</h4>
					<template v-if="readiness">
						<p class="s2-drawer__readiness">
							<el-tag v-if="readiness.ready" type="success" size="small" effect="plain">
								静态条件已齐（执行仍由后端闸门放行）
							</el-tag>
							<el-tag v-else type="warning" size="small" effect="plain">
								还差 {{ readiness.blockers.length }} 项
							</el-tag>
							<span v-if="readiness.budget?.state" class="s2-drawer__hint">
								预算 {{ readiness.budget.state }} · 准入 {{ readiness.budget.admission ?? "-" }}
							</span>
						</p>
						<ul v-if="readiness.blockers.length" class="s2-drawer__blockers">
							<li v-for="blocker in readiness.blockers" :key="blocker.code">
								<code>{{ blocker.code }}</code> {{ blocker.message }}
							</li>
						</ul>
					</template>
					<el-empty v-else :image-size="40" description="未取到预检结果（不影响审批）" />

					<h4 class="s2-drawer__section">签章历史（{{ signatures.length }}）</h4>
					<el-empty v-if="signatures.length === 0" :image-size="48" description="尚无签章" />
					<ul v-else class="s2-drawer__signatures">
						<li v-for="signature in signatures" :key="`${signature.revision}-${signature.kind}-${signature.actor_id}`">
							{{ signatureLine(signature) }}
						</li>
					</ul>

					<h4 class="s2-drawer__section">证据 Manifest（{{ manifests.length }}）</h4>
					<el-empty v-if="manifests.length === 0" :image-size="48" description="暂无证据包" />
					<ul v-else class="s2-drawer__manifests">
						<li v-for="manifest in manifests" :key="manifest.manifest_id">
							{{ manifest.manifest_id }} · {{ manifest.scenario }} · {{ manifestTime(manifest) }}
						</li>
					</ul>

					<div class="s2-drawer__actions">
						<el-button
							v-for="action in actions"
							:key="action"
							size="small"
							:type="action === 'VETO' || action === 'REJECT' ? 'danger' : action.startsWith('APPROVE') ? 'primary' : 'default'"
							:loading="signing"
							@click="submit(action)"
						>
							{{ actionText(action) }}
						</el-button>
						<span v-if="actions.length === 0" class="s2-drawer__hint">
							{{ role ? "当前角色对该提案无可用动作" : "当前账号没有 S2 审批角色" }}
						</span>
					</div>
				</template>
			</section>
		</template>

		<template #footer>
			批准只推进到 <strong>APPROVED</strong>；执行与 live 仍由后端门闩控制。
		</template>
	</AgentDrawerShell>
</template>

<style scoped>
.s2-drawer__error {
	margin-bottom: 12px;
}

.s2-drawer__list {
	margin: 0 0 12px;
	padding: 0;
	list-style: none;
}

.s2-drawer__item {
	padding: 10px 12px;
	border: 1px solid #ebeef5;
	border-radius: 6px;
	cursor: pointer;
	margin-bottom: 8px;
}

.s2-drawer__item--active {
	border-color: #409eff;
	background: #f2f8ff;
}

.s2-drawer__item-title {
	display: flex;
	align-items: center;
	justify-content: space-between;
	gap: 8px;
	font-size: 14px;
	color: #303133;
}

.s2-drawer__item-meta {
	margin-top: 4px;
	display: flex;
	gap: 12px;
	font-size: 12px;
	color: #909399;
}

.s2-drawer__detail {
	border-top: 1px solid #ebeef5;
	padding-top: 12px;
}

.s2-drawer__section {
	margin: 12px 0 6px;
	font-size: 13px;
	color: #606266;
}

.s2-drawer__kv {
	display: grid;
	grid-template-columns: 92px 1fr;
	gap: 4px 8px;
	margin: 0;
	font-size: 13px;
}

.s2-drawer__kv dt {
	color: #909399;
}

.s2-drawer__kv dd {
	margin: 0;
	color: #303133;
	word-break: break-all;
}

.s2-drawer__readiness {
	display: flex;
	align-items: center;
	gap: 8px;
	margin: 0 0 6px;
}

.s2-drawer__blockers {
	margin: 0;
	padding-left: 16px;
	font-size: 12px;
	color: #b88230;
	line-height: 1.9;
}

.s2-drawer__blockers code {
	color: #303133;
}

.s2-drawer__signatures,
.s2-drawer__manifests {
	margin: 0;
	padding-left: 16px;
	font-size: 12px;
	color: #606266;
	line-height: 1.9;
}

.s2-drawer__actions {
	display: flex;
	flex-wrap: wrap;
	gap: 8px;
	margin-top: 16px;
}

.s2-drawer__hint {
	font-size: 12px;
	color: #909399;
}
</style>
