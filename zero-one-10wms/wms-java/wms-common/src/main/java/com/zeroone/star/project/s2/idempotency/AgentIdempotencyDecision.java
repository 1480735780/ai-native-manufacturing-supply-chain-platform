package com.zeroone.star.project.s2.idempotency;

/**
 * <p>门闩的判定结果。三选一，不留模糊态。</p>
 *
 * <ul>
 *     <li>{@link Outcome#PROCEED}：本次请求拿到了占位，调用方应执行业务，然后调
 *         {@code complete(...)} 或 {@code markFailed(...)}；</li>
 *     <li>{@link Outcome#REPLAY}：同键同体已完成，直接返回 {@code responseJson} 与
 *         {@code httpStatus}，**不要重放业务**；</li>
 *     <li>{@link Outcome#CONFLICT}：同键但处于在途/终态/异体，返回对应错误码。</li>
 * </ul>
 *
 * <p>刻意做成返回值而不是抛异常：PROCEED 与 REPLAY 都是正常路径，
 * 用异常表达正常路径会让业务代码充满 try/catch。只有真正的编程错误
 * （如未在事务内调 {@code complete}）才抛 {@link AgentIdempotencyException}。</p>
 *
 * @author S2
 * @version 1.0.0
 */
public final class AgentIdempotencyDecision {

    /** 本次请求的处置。 */
    public enum Outcome {
        /** 拿到占位，去执行业务。 */
        PROCEED,
        /** 已完成，直接重放响应。 */
        REPLAY,
        /** 冲突，不得执行业务。 */
        CONFLICT
    }

    private final Outcome outcome;
    private final int httpStatus;
    private final String errorCode;
    private final String responseJson;
    private final String recordStatus;

    private AgentIdempotencyDecision(Outcome outcome, int httpStatus, String errorCode,
                                     String responseJson, String recordStatus) {
        this.outcome = outcome;
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.responseJson = responseJson;
        this.recordStatus = recordStatus;
    }

    static AgentIdempotencyDecision proceed() {
        return new AgentIdempotencyDecision(Outcome.PROCEED, 0, null, null,
                AgentIdempotencyStatus.IN_PROGRESS);
    }

    static AgentIdempotencyDecision replay(int httpStatus, String responseJson) {
        return new AgentIdempotencyDecision(Outcome.REPLAY, httpStatus, null, responseJson,
                AgentIdempotencyStatus.SUCCEEDED);
    }

    static AgentIdempotencyDecision conflict(int httpStatus, String errorCode, String recordStatus) {
        return new AgentIdempotencyDecision(Outcome.CONFLICT, httpStatus, errorCode, null, recordStatus);
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getResponseJson() {
        return responseJson;
    }

    public String getRecordStatus() {
        return recordStatus;
    }

    public boolean isProceed() {
        return outcome == Outcome.PROCEED;
    }

    public boolean isReplay() {
        return outcome == Outcome.REPLAY;
    }

    public boolean isConflict() {
        return outcome == Outcome.CONFLICT;
    }

    @Override
    public String toString() {
        return "AgentIdempotencyDecision{" + outcome
                + ", httpStatus=" + httpStatus
                + ", errorCode=" + errorCode
                + ", recordStatus=" + recordStatus + '}';
    }
}
