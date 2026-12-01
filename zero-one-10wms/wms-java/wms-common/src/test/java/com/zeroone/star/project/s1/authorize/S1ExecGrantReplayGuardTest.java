package com.zeroone.star.project.s1.authorize;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S1ExecGrantReplayGuardTest {

    private S1ExecGrantReplayGuard guard;
    private JdbcTemplate jdbcTemplate;
    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        guard = new S1ExecGrantReplayGuard(mock(DataSource.class));
        jdbcTemplate = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(guard, "jdbcTemplate", jdbcTemplate);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        claims = new S1ExecGrantClaims(
                "exec-1", "CHECK_BATCH", "W02", Collections.emptyList(),
                Collections.singletonList("E1"), "hash", "jti-1", 1700000000L, 1700000060L);
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @DisplayName("业务事务内消费 jti 时写入执行 ID、动作与过期时间")
    void consumesJtiInsideBusinessTransaction() {
        guard.consume(claims);

        verify(jdbcTemplate).update(
                contains("INSERT INTO `s1_exec_grant_used`"),
                eq("jti-1"), eq("exec-1"), eq("CHECK_BATCH"),
                eq(Timestamp.from(Instant.ofEpochSecond(1700000060L))));
    }

    @Test
    @DisplayName("唯一键冲突转换为 403，业务不得继续")
    void rejectsDuplicateJti() {
        when(jdbcTemplate.update(
                contains("INSERT INTO `s1_exec_grant_used`"),
                eq("jti-1"), eq("exec-1"), eq("CHECK_BATCH"),
                eq(Timestamp.from(Instant.ofEpochSecond(1700000060L)))))
                .thenThrow(new DuplicateKeyException("duplicate jti"));
        S1ExecGrantException error = assertThrows(S1ExecGrantException.class, () -> guard.consume(claims));
        assertEquals(403, error.getStatus());
    }

    @Test
    @DisplayName("事务外消费直接拒绝，避免 jti 与业务提交分离")
    void rejectsConsumptionOutsideTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThrows(IllegalStateException.class, () -> guard.consume(claims));
    }

    @Test
    @DisplayName("claims 为空直接拒绝")
    void rejectsNullClaims() {
        assertThrows(IllegalArgumentException.class, () -> guard.consume(null));
    }
}
