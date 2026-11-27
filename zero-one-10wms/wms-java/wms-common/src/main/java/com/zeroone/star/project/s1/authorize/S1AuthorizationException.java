package com.zeroone.star.project.s1.authorize;

/**
 * <p>
 * 描述：S1 硬鉴权失败异常
 * </p>
 * <p>
 * 携带 HTTP 语义状态码，由各业务模块的窄范围 {@code @RestControllerAdvice}
 * 转成对应响应体；未接 advice 时按 500 抛出（宁可显式失败也不静默放行）。
 * </p>
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1AuthorizationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** HTTP 语义状态码：401 未认证 / 403 无权限 */
    private final int status;

    public S1AuthorizationException(int status, String message) {
        super(message);
        this.status = status;
    }

    public S1AuthorizationException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    /**
     * 401：当前请求没有可用的登录态（未带 token，或 token 解析失败）。
     */
    public static S1AuthorizationException unauthenticated(String message) {
        return new S1AuthorizationException(401, message);
    }

    /**
     * 403：已识别身份但角色不满足，或令牌类型不被该端点接受。
     */
    public static S1AuthorizationException forbidden(String message) {
        return new S1AuthorizationException(403, message);
    }
}
