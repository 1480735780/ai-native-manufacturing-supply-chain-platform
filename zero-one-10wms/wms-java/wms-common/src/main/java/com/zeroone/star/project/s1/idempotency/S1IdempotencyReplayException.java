package com.zeroone.star.project.s1.idempotency;

/**
 * <p>
 * 描述：S1 M3 幂等回放信号（命中已提交的同请求体，必须原样返回缓存响应）
 * </p>
 *
 * <p>
 * 为什么用异常而不是返回值：切面拦截的是控制器方法的返回值，而回放要求
 * <b>字节级一致</b>（HTTP 200 + 与首次完全相同的响应体）。如果切面自己把缓存 JSON
 * 反序列化成对象再交给 Spring 重新序列化，字段顺序、空值策略、时间格式都可能变，
 * 调用方拿到的就不再是「同一个响应」了。所以这里把缓存响应体原样带出去，
 * 由业务模块的窄 advice 直接写出原始 JSON。
 * </p>
 *
 * <p>
 * 这个异常<b>不是</b>失败：它表示「这次请求已经有人做过并且成功了」。
 * 因此它不会被写进 {@code s1_idempotency_failure_log}。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyReplayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 首次执行时缓存的响应 JSON（可能为 null：首次执行返回了空响应体）。 */
    private final String cachedResponseJson;

    public S1IdempotencyReplayException(String cachedResponseJson) {
        super("S1 幂等回放：命中已提交的同请求体，返回缓存响应");
        this.cachedResponseJson = cachedResponseJson;
    }

    public String getCachedResponseJson() {
        return cachedResponseJson;
    }
}
