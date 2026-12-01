package com.zeroone.star.project.s1.authorize;

import com.zeroone.star.project.components.jwt.JwtComponent;
import com.zeroone.star.project.components.user.UserHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class S1ExecGrantVerifierTest {

    private static final String SECRET = "test-only-s1-exec-grant-secret-32-bytes";
    private static final String EXPECTED_HASH =
            "620e4af66505a06efe24f48aa05469d8db46b9087954949635399d65bd7b134a";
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

    @Test
    @DisplayName("Java 验签接受 Python 签发的 current-kid 固定向量")
    void acceptsPythonCurrentVector() {
        S1ExecGrantClaims claims = verify(CURRENT_TOKEN);
        assertEquals("exec-1", claims.getExecutionId());
        assertEquals("CHECK_BATCH", claims.getActionCode());
        assertEquals("jti-1", claims.getJti());
        assertEquals(EXPECTED_HASH, claims.getTargetScopeHash());
        assertEquals(Arrays.asList("C001", "C002"), claims.getCusCodes());
    }

    @Test
    @DisplayName("previous-kid 轮换窗口仍可验签")
    void acceptsPreviousKidDuringRotation() {
        assertEquals("exec-1", verify(PREVIOUS_TOKEN).getExecutionId());
    }

    @Test
    @DisplayName("范围数组排序去重后与请求比对")
    void normalizesScopeArraysBeforeComparison() {
        S1ExecGrantClaims claims = verifier.verify(
                CURRENT_TOKEN, "CHECK_BATCH", "W02",
                Arrays.asList("C002", "C001", "C002"), Arrays.asList("E2", "E1", "E2"));
        assertEquals(EXPECTED_HASH, claims.getTargetScopeHash());
    }

    @Test
    @DisplayName("签名篡改失败关闭")
    void rejectsTamperedSignature() {
        String tampered = CURRENT_TOKEN.substring(0, CURRENT_TOKEN.length() - 1)
                + (CURRENT_TOKEN.endsWith("A") ? "B" : "A");
        assertThrows(S1ExecGrantException.class, () -> verify(tampered));
    }

    @Test
    @DisplayName("过期令牌失败关闭")
    void rejectsExpiredToken() {
        S1ExecGrantVerifier expired = new S1ExecGrantVerifier(
                properties, Clock.fixed(Instant.ofEpochSecond(1700000060), ZoneOffset.UTC));
        assertThrows(S1ExecGrantException.class,
                () -> expired.verify(CURRENT_TOKEN, "CHECK_BATCH", "W02",
                        Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")));
    }

    @Test
    @DisplayName("action、仓库、货主或实体任一不匹配均拒绝")
    void rejectsScopeOrActionMismatch() {
        assertThrows(S1ExecGrantException.class,
                () -> verifier.verify(CURRENT_TOKEN, "OTHER_ACTION", "W02",
                        Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")));
        assertThrows(S1ExecGrantException.class,
                () -> verifier.verify(CURRENT_TOKEN, "CHECK_BATCH", "W03",
                        Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2")));
        assertThrows(S1ExecGrantException.class,
                () -> verifier.verify(CURRENT_TOKEN, "CHECK_BATCH", "W02",
                        Collections.singletonList("C001"), Arrays.asList("E1", "E2")));
        assertThrows(S1ExecGrantException.class,
                () -> verifier.verify(CURRENT_TOKEN, "CHECK_BATCH", "W02",
                        Arrays.asList("C001", "C002"), Collections.singletonList("E1")));
    }

    @Test
    @DisplayName("未知 kid 或弱密钥配置均拒绝")
    void rejectsUnknownKidAndWeakSecret() {
        String[] parts = CURRENT_TOKEN.split("\\.");
        String unknownKid = "eyJhbGciOiJIUzI1NiIsImtpZCI6InVua25vd24iLCJ0eXAiOiJKV1QifQ."
                + parts[1] + "." + parts[2];
        assertThrows(S1ExecGrantException.class, () -> verify(unknownKid));

        properties.setCurrentSecret("too-short");
        assertThrows(S1ExecGrantException.class, () -> verify(CURRENT_TOKEN));
    }

    @Test
    @DisplayName("验签器必须注册为 Spring Bean，避免业务服务启动依赖缺失")
    void verifierIsSpringComponent() {
        assertNotNull(S1ExecGrantVerifier.class.getAnnotation(org.springframework.stereotype.Component.class));
    }

    @Test
    @DisplayName("authorize 包组件扫描可同时装配验签器、防重放、切面和事务管理器")
    void authorizePackageStartsWithScannedDependencies() {
        DataSource dataSource = mock(DataSource.class);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> dataSource);
            context.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
            context.registerBean(UserHolder.class, () -> mock(UserHolder.class));
            context.registerBean(JwtComponent.class, () -> mock(JwtComponent.class));
            context.scan("com.zeroone.star.project.s1.authorize");
            context.refresh();
            assertNotNull(context.getBean(S1ExecGrantVerifier.class));
            assertNotNull(context.getBean(S1ExecGrantReplayGuard.class));
            assertNotNull(context.getBean(S1HardAuthorizeAspect.class));
        }
    }

    @Test
    @DisplayName("Unicode 范围按 UTF-16 码元排序，与 Python/RFC 8785 一致")
    void unicodeScopeUsesUtf16Ordering() {
        String canonical = S1ExecGrantScope.canonicalJson(
                "W02", Arrays.asList("\uE000", "\uD800\uDC00"), Collections.emptyList());
        assertEquals("{\"cusCodes\":[\"\uD800\uDC00\",\"\uE000\"],\"entityIds\":[],\"warehouse\":\"W02\"}", canonical);
        assertEquals(
                "56a30a955302db828a18f0f69c349bdf8a1c11ef17d83ca51bd860c45fe601f5",
                S1ExecGrantScope.hash("W02", Arrays.asList("\uE000", "\uD800\uDC00"), Collections.emptyList()));
    }

    private S1ExecGrantClaims verify(String token) {
        return verifier.verify(
                token, "CHECK_BATCH", "W02",
                Arrays.asList("C001", "C002"), Arrays.asList("E1", "E2"));
    }
}
