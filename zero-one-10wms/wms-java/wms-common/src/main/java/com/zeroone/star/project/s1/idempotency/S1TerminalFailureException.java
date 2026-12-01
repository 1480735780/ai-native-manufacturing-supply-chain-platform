package com.zeroone.star.project.s1.idempotency;

/**
 * <p>
 * 描述：S1 M3 幂等协议的「不可重试业务终态失败」标记异常
 * </p>
 *
 * <p>
 * 语义（见《S1 代码实施设计文档 v2.3-rc1》§6.3 附录 C 契约 3）：
 * 业务方法抛出本异常时，切面会在<b>业务事务回滚之后</b>用外层独立事务把这次失败写进
 * {@code s1_idempotency_failure_log}。于是：
 * </p>
 * <ul>
 *     <li>同一幂等键再来的请求会被门闩拦下（409），不会重复执行副作用；</li>
 *     <li>只读对账端点查不到 record 行、只查到 failure 行，报 {@code FAILED_TERMINAL}。</li>
 * </ul>
 *
 * <p>
 * <b>不要</b>把偶发故障（数据库连接抖动、下游超时）包成这个异常：那些是<b>可重试</b>的，
 * 包进来就等于告诉对账端点「别再试了」，而实际上重试往往能成功。
 * 基础设施异常保持原样抛出即可——此时 latch 行随事务回滚消失，
 * 调用方拿同一幂等键 + 新 jti 重试会重新走一遍。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1TerminalFailureException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String code;

    public S1TerminalFailureException(String code, String message) {
        super(message);
        this.code = code;
    }

    public S1TerminalFailureException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /** 写入失败账本的错误码（{@code error_code} 列，最长 32 字符）。 */
    public String getCode() {
        return code;
    }
}
