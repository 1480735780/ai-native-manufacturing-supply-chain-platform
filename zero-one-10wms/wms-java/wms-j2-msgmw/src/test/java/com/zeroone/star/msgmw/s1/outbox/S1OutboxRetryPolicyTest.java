package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

/**
 * 退避节奏的纯函数测试：这里定的是"多久之后可以再试"，改错了会让失败行要么挤成一团、要么永远排不上。
 */
class S1OutboxRetryPolicyTest {

    @Test
    void baseDelayDoublesFrom30Seconds() {
        assertEquals(30, S1OutboxRetryPolicy.baseDelaySeconds(1));
        assertEquals(60, S1OutboxRetryPolicy.baseDelaySeconds(2));
        assertEquals(120, S1OutboxRetryPolicy.baseDelaySeconds(3));
        assertEquals(240, S1OutboxRetryPolicy.baseDelaySeconds(4));
        assertEquals(480, S1OutboxRetryPolicy.baseDelaySeconds(5));
    }

    @Test
    void baseDelayIsGuardedForNonPositiveAttempt() {
        assertEquals(S1OutboxRetryPolicy.BASE_DELAY_SECONDS, S1OutboxRetryPolicy.baseDelaySeconds(0));
        assertEquals(S1OutboxRetryPolicy.BASE_DELAY_SECONDS, S1OutboxRetryPolicy.baseDelaySeconds(-3));
    }

    @Test
    void exponentIsCappedSoDelayNeverExplodes() {
        // 超过 10 次后指数不再增长（32 × 30s ≈ 16 分钟），否则 long 会溢出成负数。
        int capped = S1OutboxRetryPolicy.baseDelaySeconds(40);
        assertTrue(capped > 0, "封顶后的退避必须是正数");
        assertEquals(S1OutboxRetryPolicy.baseDelaySeconds(11), capped);
    }

    @Test
    void exhaustedAtMaxAttempts() {
        assertFalse(S1OutboxRetryPolicy.isExhausted(4, 5));
        assertTrue(S1OutboxRetryPolicy.isExhausted(5, 5));
        assertTrue(S1OutboxRetryPolicy.isExhausted(6, 5));
    }

    @Test
    void maxAttemptsAtLeastOne() {
        assertTrue(S1OutboxRetryPolicy.isExhausted(1, 0));
    }

    @Test
    void withoutJitterNextRetryIsExactlyBaseDelay() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0, 0);
        assertEquals(now.plusSeconds(30), S1OutboxRetryPolicy.nextRetryAt(1, now, 0d));
        assertEquals(now.plusSeconds(120), S1OutboxRetryPolicy.nextRetryAt(3, now, 0d));
    }

    @Test
    void jitterStaysWithinRequestedBand() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0, 0);
        for (int attempt = 1; attempt <= 5; attempt++) {
            long base = S1OutboxRetryPolicy.baseDelaySeconds(attempt);
            LocalDateTime at = S1OutboxRetryPolicy.nextRetryAt(attempt, now, 0.1d);
            long actual = java.time.Duration.between(now, at).getSeconds();
            assertTrue(actual >= base * 0.89 && actual <= base * 1.11,
                    "attempt=" + attempt + " 的退避 " + actual + "s 超出 10% 抖动带（基准 " + base + "s）");
        }
    }

    @Test
    void nextRetryIsAlwaysInTheFuture() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0, 0);
        LocalDateTime at = S1OutboxRetryPolicy.nextRetryAt(3, now, 1d);
        assertTrue(at.isAfter(now), "无论抖动多大，下一次重试时间必须在未来");
    }

    @Test
    void negativeJitterIsClampedToZero() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0, 0);
        assertEquals(now.plusSeconds(30), S1OutboxRetryPolicy.nextRetryAt(1, now, -5d));
    }
}
