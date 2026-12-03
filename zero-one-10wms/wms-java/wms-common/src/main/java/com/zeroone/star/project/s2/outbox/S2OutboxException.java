package com.zeroone.star.project.s2.outbox;

/**
 * S2 Outbox 落库异常：带 HTTP 状态与错误码，口径与 {@code S2AcceptException} 一致。
 */
public class S2OutboxException extends IllegalArgumentException {

    private final int httpStatus;
    private final String errorCode;

    public S2OutboxException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String errorCode() {
        return errorCode;
    }

    public static S2OutboxException conflict(String errorCode, String message) {
        return new S2OutboxException(409, errorCode, message);
    }

    public static S2OutboxException unavailable(String errorCode, String message) {
        return new S2OutboxException(503, errorCode, message);
    }
}
