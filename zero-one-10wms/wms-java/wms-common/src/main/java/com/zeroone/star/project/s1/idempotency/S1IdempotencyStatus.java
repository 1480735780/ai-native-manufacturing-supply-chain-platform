package com.zeroone.star.project.s1.idempotency;

/**
 * <p>
 * 描述：{@code s1_idempotency_record.status} 的取值集合
 * </p>
 *
 * <p>
 * 与迁移脚本 {@code migrate_s1_m3_exec_safety.sql} 里列注释逐字对应：
 * {@code COMMITTED_PENDING_RESP(仅事务内暂态) | SUCCEEDED | COMPENSATED}。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1IdempotencyStatus {

    /**
     * 事务内暂态：门闩行已插入、业务尚未提交。
     * <p>只有业务事务提交后它才会变成 {@link #SUCCEEDED}；事务回滚则整行消失。</p>
     */
    public static final String COMMITTED_PENDING_RESP = "COMMITTED_PENDING_RESP";

    /** 终态：业务已提交，{@code response_json} 是可直接回放的响应体。 */
    public static final String SUCCEEDED = "SUCCEEDED";

    /** 终态：正向行已被补偿事务置为已补偿（补偿幂等键单独成行）。 */
    public static final String COMPENSATED = "COMPENSATED";

    private S1IdempotencyStatus() {
    }

    /** 是否为终态（终态不允许再改写 {@code response_json}）。 */
    public static boolean isTerminal(String status) {
        return SUCCEEDED.equals(status) || COMPENSATED.equals(status);
    }
}
