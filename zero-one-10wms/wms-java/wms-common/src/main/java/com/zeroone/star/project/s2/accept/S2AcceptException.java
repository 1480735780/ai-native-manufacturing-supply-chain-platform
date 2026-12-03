package com.zeroone.star.project.s2.accept;

/**
 * S2 场景 B 落库层异常：带上 HTTP 状态与错误码，切面/控制器只按参数类异常处理。
 *
 * <p>继承 {@link IllegalArgumentException} 的理由与 {@link S2PolicyException} 相同：
 * wms-j6/j7 的控制器只捕获参数类异常，表缺失这类运维故障走 503 也应显式给出错误码。</p>
 */
public class S2AcceptException extends IllegalArgumentException {

    private final int httpStatus;
    private final String errorCode;

    public S2AcceptException(int httpStatus, String errorCode, String message) {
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

    public static S2AcceptException conflict(String errorCode, String message) {
        return new S2AcceptException(409, errorCode, message);
    }

    public static S2AcceptException unavailable(String errorCode, String message) {
        return new S2AcceptException(503, errorCode, message);
    }
}
