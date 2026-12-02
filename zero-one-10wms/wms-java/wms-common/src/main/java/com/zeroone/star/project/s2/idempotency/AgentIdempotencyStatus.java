package com.zeroone.star.project.s2.idempotency;

/**
 * <p>S2 幂等台账的状态与错误码常量。</p>
 *
 * <p><b>与 S1 的区别（改这里之前先读）</b>：S1 是「同事务先插后写」，首态叫
 * {@code COMMITTED_PENDING_RESP} —— 因为行和业务写在同一事务里，要么一起提交要么一起消失。
 * S2 是三阶段，首态 {@code IN_PROGRESS} 写在独立事务里，**必须活过业务回滚**：
 * 业务失败时这张行还要留着，才能让 Stale 扫描把「进程崩在中间」的命令回收成
 * {@code FAILED_TIMEOUT}。两者语义不同，所以不共用一套状态枚举。</p>
 *
 * <p>{@code FAILED} 与 {@code FAILED_TIMEOUT} 刻意分开：前者是业务明确判定失败
 * （调用方拿到的是「确定没做成」），后者是进程崩溃/超时被回收（调用方拿到的是
 * 「不知道成没成」），两者的重试策略完全不同 —— 前者可用新键重试，后者必须先对账。</p>
 *
 * @author S2
 * @version 1.0.0
 */
public final class AgentIdempotencyStatus {

    /** 已占位，业务尚未完成。独立事务提交，回滚后仍可见。 */
    public static final String IN_PROGRESS = "IN_PROGRESS";
    /** 业务与响应快照已同事务落库，重复请求直接重放。 */
    public static final String SUCCEEDED = "SUCCEEDED";
    /** 业务明确失败，已写失败明细。 */
    public static final String FAILED = "FAILED";
    /** 占位超时被 Stale 扫描回收，结果未知，需对账。 */
    public static final String FAILED_TIMEOUT = "FAILED_TIMEOUT";

    /** 同一个幂等键配了不同的请求体 —— 客户端 bug，恒 422。 */
    public static final String ERR_KEY_REUSED = "IDEMPOTENCY_KEY_REUSED";
    /** 同键请求仍在途 —— 409，调用方应退避或换键。 */
    public static final String ERR_IN_PROGRESS = "IDEMPOTENCY_IN_PROGRESS";
    /** 同键已终态失败 —— 409，换新键才能重试。 */
    public static final String ERR_TERMINAL_FAILURE = "IDEMPOTENCY_TERMINAL_FAILURE";
    /** 同键占位超时被回收 —— 409，需对账后再决定。 */
    public static final String ERR_FAILED_TIMEOUT = "IDEMPOTENCY_FAILED_TIMEOUT";
    /** Stale 扫描写入失败明细时使用的错误码。 */
    public static final String ERR_STALE_TIMEOUT = "IDEMPOTENCY_STALE_TIMEOUT";

    private AgentIdempotencyStatus() {
    }
}
