package com.zeroone.star.project.s1.authorize;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * §4.4 协议必测 6：ExecGrant 双密钥轮换（current / previous 两把 kid）。
 *
 * <p>轮换窗口内，旧 kid 签发的令牌必须仍能验签；轮换结束后（previousKid 清空）同一令牌
 * 必须立刻失效——否则「密钥轮换」只是发行人侧的假动作，旧令牌还能接着调执行端点。
 */
class S1ExecGrantRotationTest {

    private static final String SECRET = "test-only-s1-exec-grant-secret-32-bytes";
    private static final String CURRENT_TOKEN =
            "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtY3VycmVudCIsInR5cCI6IkpXVCJ9."
                    + "eyJhY3Rpb25fY29kZSI6IkNIRUNLX0JBVENIIiwiYXVkIjoid21zLXMxLWV4ZWMiLCJjdXNfY29kZXMiOlsiQzAwMSIsIkMwMDIiXSwiZW50aXR5X2lkcyI6WyJFMSIsIkUyIl0sImV4ZWN1dGlvbl9pZCI6ImV4ZWMtMSIsImV4cCI6MTcwMDAwMDA2MCwiaWF0IjoxNzAwMDAwMDAwLCJpc3MiOiJ3bXMtYWdlbnQtczEiLCJqdGkiOiJqdGktMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNjIwZTRhZjY2NTA1YTA2ZWZlMjRmNDhhYTA1NDY5ZDhkYjQ2YjkwODc5NTQ5NDk2MzUzOTlkNjViZDdiMTM0YSIsIndhcmVob3VzZSI6IlcwMiJ9."
                    + "yRpgQ8G15mfOYwNsQX4-3aCoaKsIYU3atzEeCgv_4Fk";
    private static final String PREVIOUS_TOKEN =
            "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtcHJldmlvdXMiLCJ0eXAiOiJKV1QifQ."
                    + "eyJhY3Rpb25fY29kZSI6IkNIRUNLX0JBVENIIiwiYXVkIjoid21zLXMxLWV4ZWMiLCJjdXNfY29kZXMiOlsiQzAwMSIsIkMwMDIiXSwiZW50aXR5X2lkcyI6WyJFMSIsIkUyIl0sImV4ZWN1dGlvbl9pZCI6ImV4ZWMtMSIsImV4cCI6MTcwMDAwMDA2MCwiaWF0IjoxNzAwMDAwMDAwLCJpc3MiOiJ3bXMtYWdlbnQtczEiLCJqdGkiOiJqdGktMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNjIwZTRhZjY2NTA1YTA2ZWZlMjRmNDhhYTA1NDY5ZDhkYjQ2YjkwODc5NTQ5NDk2MzUzOTlkNjViZDdiMTM0YSIsIndhcmVob3VzZSI6IlcwMiJ9."
                    + "KtEJnMB2ATjvNxXXOABEjJlOrPWdgxCMXXXYaq36cIg";

    private S1ExecGrantProperties properties;
    private S1ExecGrantVerifier verifier;

    @BeforeEach
    void setUp() {
        properties = new S1ExecGrantProperties();
        properties.setCurrentKid("test-current");
        properties.setCurrentSecret(SECRET);
        properties.setPreviousKid("test-previous");
        properties.setPreviousSecret(SECRET);
        verifier = new S1ExecGrantVerifier(
                properties, Clock.fixed(Instant.ofEpochSecond(1700000001), ZoneOffset.UTC));
    }

    private S1ExecGrantClaims verify(String token) {
        return verifier.verify(
                token, "CHECK_BATCH", "W02", Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2"));
    }

    @Test
    @DisplayName("轮换窗口内：current 与 previous 两把 kid 都能验签")
    void bothKidsWorkDuringRotation() {
        assertEquals("exec-1", verify(CURRENT_TOKEN).getExecutionId());
        assertEquals("exec-1", verify(PREVIOUS_TOKEN).getExecutionId());
    }

    @Test
    @DisplayName("轮换收尾（previousKid 清空）后，旧 kid 令牌立刻失效")
    void retiredPreviousKidStopsVerifying() {
        properties.setPreviousKid(null);
        S1ExecGrantVerifier afterRotation = new S1ExecGrantVerifier(
                properties, Clock.fixed(Instant.ofEpochSecond(1700000001), ZoneOffset.UTC));
        assertEquals("exec-1", afterRotation.verify(
                CURRENT_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")).getExecutionId());
        assertThrows(S1ExecGrantException.class, () -> afterRotation.verify(
                PREVIOUS_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")));
    }

    @Test
    @DisplayName("再度轮换：新 current 生效，上一把 current 退为 previous 仍可用")
    void nextRotationKeepsOneGenerationOfGrace() {
        properties.setCurrentKid("test-previous");
        properties.setPreviousKid("test-current");
        S1ExecGrantVerifier rotated = new S1ExecGrantVerifier(
                properties, Clock.fixed(Instant.ofEpochSecond(1700000001), ZoneOffset.UTC));
        assertEquals("exec-1", rotated.verify(
                PREVIOUS_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")).getExecutionId());
        assertEquals("exec-1", rotated.verify(
                CURRENT_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")).getExecutionId());
    }

    @Test
    @DisplayName("previous 密钥过短时失败关闭，不会拿弱密钥验签")
    void weakPreviousSecretFailsClosed() {
        properties.setPreviousSecret("short");
        S1ExecGrantVerifier weak = new S1ExecGrantVerifier(
                properties, Clock.fixed(Instant.ofEpochSecond(1700000001), ZoneOffset.UTC));
        assertThrows(S1ExecGrantException.class, () -> weak.verify(
                PREVIOUS_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")));
    }
}
