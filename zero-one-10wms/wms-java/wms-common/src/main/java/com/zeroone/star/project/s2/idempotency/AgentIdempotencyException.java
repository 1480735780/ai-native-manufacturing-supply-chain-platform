package com.zeroone.star.project.s2.idempotency;

/**
 * <p>幂等协议被违反时抛出，带一个可映射到 HTTP 的状态码与稳定错误码。</p>
 *
 * <p>只用于**编程错误**：在事务外调 {@code complete}、占位行被人为改坏导致
 * {@code complete} 影响行数不为 1、ExecGrant 表被删等。业务侧的「同键在途/终态失败」
 * 走 {@link AgentIdempotencyDecision#isConflict()}，不抛本异常 —— 那是预期内的业务分支。</p>
 *
 * @author S2
 * @version 1.0.0
 */
public class AgentIdempotencyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int httpStatus;
    private final String errorCode;

    public AgentIdempotencyException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public AgentIdempotencyException(int httpStatus, String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
