package com.zeroone.star.message.s1;

/**
 * <p>发信通道当前不可用：未配置签名、provider 返回失败、组件抛异常。</p>
 *
 * <p>与 {@link IllegalArgumentException} 的区别是「这次失败能不能重试」：
 * 请求写错重试一万次也一样，通道抖动则值得退避重试。端点把前者映射成 400、
 * 后者映射成 503，outbox 只需判断状态码。</p>
 */
public class S1MessageUnavailableException extends RuntimeException {

    public S1MessageUnavailableException(String message) {
        super(message);
    }

    public S1MessageUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
