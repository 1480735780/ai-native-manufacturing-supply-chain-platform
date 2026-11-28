package com.zeroone.star.project.s1.authorize;

/** S1 执行授权验签失败。所有失败均按 403 处理，绝不降级放行。 */
public class S1ExecGrantException extends S1AuthorizationException {

    private static final long serialVersionUID = 1L;

    public S1ExecGrantException(String message) {
        super(403, message);
    }

    public S1ExecGrantException(String message, Throwable cause) {
        super(403, message, cause);
    }

    public static S1ExecGrantException forbidden(String message) {
        return new S1ExecGrantException(message);
    }
}
