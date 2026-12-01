import { ref } from "vue";

import { startOps, type OpsStartPayload } from "@/apis/ops-start";
import { usePermission } from "./use-permission";

export function useOpsStart() {
	const { canWrite } = usePermission();
	const busy = ref(false);
	const reported = new Set<string>();
	const inFlight = new Set<string>();

	async function reportStart(payload: OpsStartPayload): Promise<boolean> {
		if (!canWrite.value) return false;
		const key = `${payload.stage}:${payload.entityId}`;
		if (reported.has(key)) return true;
		if (inFlight.has(key)) return false;

		inFlight.add(key);
		busy.value = true;
		try {
			const response = await startOps(payload);
			if (response.code !== 10000 || !response.data) return false;
			if (response.data.degraded) return false;
			reported.add(key);
			return true;
		} catch (error) {
			console.warn("S1 ops-start 上报失败", error);
			return false;
		} finally {
			inFlight.delete(key);
			busy.value = false;
		}
	}

	return { canWrite, busy, reportStart };
}
