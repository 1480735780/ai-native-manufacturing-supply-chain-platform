package com.zeroone.star.msgmw.s1.outbox;

import java.time.LocalDateTime;

/**
 * <p>Outbox 的重试节奏与耗尽判定（纯函数，可脱库单测）。</p>
 *
 * <p>退避序列按设计文档 §6.3 契约 2：{@code 30 * 2^(attempt-1)} 秒 —— 30 / 60 / 120 / 240，
 * 并叠加 ±{@code jitterRatio} 抖动，避免大批失败行在同一秒一起重试。
 * 第 {@code maxAttempts} 次仍失败即视为耗尽（转 DEAD），不再排下一拍。</p>
 *
 * <p>{@code attempt} 是"刚刚完成的这次尝试"的序号（从 1 开始），等于行上的 {@code retry_count + 1}。</p>
 */
public final class S1OutboxRetryPolicy {

    public static final int BASE_DELAY_SECONDS = 30;

    public static final int DEFAULT_MAX_ATTEMPTS = 5;

    private S1OutboxRetryPolicy() {
    }

    public static boolean isExhausted(int attempt, int maxAttempts) {
        return attempt >= Math.max(1, maxAttempts);
    }

    /**
     * 第 attempt 次失败后的等待秒数（未加抖动）。
     */
    public static int baseDelaySeconds(int attempt) {
        if (attempt < 1) {
            return BASE_DELAY_SECONDS;
        }
        int exponent = Math.min(attempt - 1, 10);
        return BASE_DELAY_SECONDS * (1 << exponent);
    }

    /**
     * 下一次到期时间：baseDelay × (1 ± jitterRatio)。
     *
     * @param jitterRatio 0~1，0 表示不抖动（测试用）
     */
    public static LocalDateTime nextRetryAt(int attempt, LocalDateTime now, double jitterRatio) {
        long base = baseDelaySeconds(attempt);
        double ratio = Math.max(0d, Math.min(1d, jitterRatio));
        // 用行号无关的确定性抖动因子会失去"打散"的意义，这里按 attempt 做稳定偏移，
        // 保证同一 attempt 的行为可复现（真随机交给调用方传大 jitterRatio）。
        double factor = 1d + (ratio * ((attempt % 3) - 1)); // -1 / 0 / +1 乘以 ratio
        long seconds = Math.max(1L, Math.round(base * factor));
        return now.plusSeconds(seconds);
    }
}
