package com.zeroone.star.project.s1.idempotency;

/**
 * <p>
 * 描述：S1 M3 幂等门闩抢占结果
 * </p>
 *
 * <p>
 * 两种结果：
 * </p>
 * <ul>
 *     <li>{@link #isProceed()}：本次调用抢到了门闩，可以执行业务写；</li>
 *     <li>{@link #isReplay()}：门闩已被同请求体的另一次调用抢走且已提交，
 *     本次调用必须<b>原样返回缓存响应</b>（HTTP 200），不得重复产生业务副作用。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1IdempotencyDecision {

    private final boolean proceed;

    private final String cachedResponseJson;

    private S1IdempotencyDecision(boolean proceed, String cachedResponseJson) {
        this.proceed = proceed;
        this.cachedResponseJson = cachedResponseJson;
    }

    /** 抢到门闩：本次调用负责执行业务写并把结果落进 {@code response_json}。 */
    public static S1IdempotencyDecision proceed() {
        return new S1IdempotencyDecision(true, null);
    }

    /** 命中已提交的同请求体：返回缓存响应，零重复业务副作用。 */
    public static S1IdempotencyDecision replay(String cachedResponseJson) {
        return new S1IdempotencyDecision(false, cachedResponseJson);
    }

    public boolean isProceed() {
        return proceed;
    }

    public boolean isReplay() {
        return !proceed;
    }

    /**
     * 缓存的响应 JSON（仅 {@link #isReplay()} 时有值）。
     * <p>可能是 {@code null}：业务已提交但响应体为空时仍然算成功回放。</p>
     */
    public String getCachedResponseJson() {
        return cachedResponseJson;
    }
}
