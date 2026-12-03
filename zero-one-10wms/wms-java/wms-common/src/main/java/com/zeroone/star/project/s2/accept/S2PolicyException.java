package com.zeroone.star.project.s2.accept;

/**
 * S2 策略配置（s2_policy.yaml）或其口径错误。
 *
 * <p>继承 {@link IllegalArgumentException}：调用方（控制器/切面）只按参数类异常处理，
 * 配置错误不应变成 500。错误码用于 evidence 与运维定位，不面向终端用户。</p>
 */
public class S2PolicyException extends IllegalArgumentException {

    private final String errorCode;

    public S2PolicyException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
