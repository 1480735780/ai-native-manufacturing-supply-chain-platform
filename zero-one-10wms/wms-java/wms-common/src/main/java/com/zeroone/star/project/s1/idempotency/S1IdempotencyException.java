package com.zeroone.star.project.s1.idempotency;

/**
 * <p>
 * 描述：S1 M3 幂等协议异常（协议级信号，不是业务失败）
 * </p>
 *
 * <p>
 * 语义（见《S1 代码实施设计文档 v2.3-rc1》§6.3 附录 C 契约 3）：
 * </p>
 * <ul>
 *     <li><b>409</b>：锁等待超时或对账冲突 → 调用方应<b>原键 + 新 jti</b> 退避重试；</li>
 *     <li><b>422</b>：同一幂等键携带了不同请求体（{@code request_hash} 不一致）→ 不可重试；</li>
 *     <li><b>503</b>：幂等表不存在或不可读 → 基础设施问题，不是「没查到」。</li>
 * </ul>
 *
 * <p>
 * 这类异常<b>不会</b>被写进 {@code s1_idempotency_failure_log}：它们是协议信号，
 * 写进去会把「可重试的冲突」误导成「不可重试的业务终态」。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** HTTP 语义状态码 */
    private final int status;

    /** 机器可读错误码，便于 Agent 侧分支处理 */
    private final String code;

    public S1IdempotencyException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public S1IdempotencyException(int status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    /** 409：可重试冲突（锁等待超时 / 对账在途 / 已补偿）。 */
    public static S1IdempotencyException conflict(String code, String message) {
        return new S1IdempotencyException(409, code, message);
    }

    /** 422：同一幂等键携带了不同请求体，不可重试。 */
    public static S1IdempotencyException unprocessable(String code, String message) {
        return new S1IdempotencyException(422, code, message);
    }

    /** 503：幂等表不可用（缺表 / 不可读），绝不能伪装成「没查到」。 */
    public static S1IdempotencyException unavailable(String code, String message) {
        return new S1IdempotencyException(503, code, message);
    }
}
