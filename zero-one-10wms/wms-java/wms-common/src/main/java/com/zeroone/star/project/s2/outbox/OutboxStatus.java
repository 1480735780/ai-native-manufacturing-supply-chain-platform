package com.zeroone.star.project.s2.outbox;

/**
 * {@code s2_conflict_outbox.status} 的四态（v2.2 §2.6）。
 *
 * <pre>
 * PENDING --claim--> CLAIMED --ack--> ACKED
 *                        |
 *                        +--nack--> PENDING（retry_count 未耗尽） / DEAD（耗尽）
 * </pre>
 */
public enum OutboxStatus {

    /** 待领取，{@code next_retry_at} 未到则不会被领取。 */
    PENDING,
    /** 已被某个 owner 租用，租约见 {@code claim_until} 与 {@code fencing_token}。 */
    CLAIMED,
    /** 下游已确认，终态。 */
    ACKED,
    /** 重试耗尽，终态，需人工介入。 */
    DEAD;

    public boolean terminal() {
        return this == ACKED || this == DEAD;
    }

    public static OutboxStatus parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("outbox status 不能为空");
        }
        for (OutboxStatus status : values()) {
            if (status.name().equals(raw.trim())) {
                return status;
            }
        }
        throw new IllegalArgumentException("未知的 outbox status: " + raw);
    }
}
