import Request from "./request";

export type OpsStartStage = "DOWN_PICK" | "LOAD_RECHECK";

export interface OpsStartPayload {
	entityType: "WM_TO_DOWN";
	entityId: string;
	stage: OpsStartStage;
	action?: "STARTED";
	startSource?: "EXPLICIT_SCAN";
	operatorId?: string;
	teamCode?: string;
	binArea?: string;
	waveId?: string;
}

export interface OpsStartResult {
	entityType: string;
	entityId: string;
	stage: string;
	action: string;
	attemptSeq: number;
	startSource: string;
	proxyBy: string | null;
	occurredAt: string;
	recorded: boolean;
	degraded: boolean;
}

export interface OpsStartEnvelope {
	code: number;
	message: string;
	data: OpsStartResult | null;
}

export function startOps(payload: OpsStartPayload): Promise<OpsStartEnvelope> {
	return Request.requestJson(Request.POST, "/outbound/s1/ops-start", payload);
}
