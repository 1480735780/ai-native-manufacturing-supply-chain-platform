package com.zeroone.star.stockln.s1.idempotency;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 幂等对账判定的单测
 * </p>
 *
 * <p>
 * 锁死的是"超时后该怎么处置"这组最容易写错的规则，而不是 SQL 能不能跑：
 * </p>
 * <ol>
 *     <li>{@code NOT_FOUND} 必须是"重试"，不能是"失败"——已经回滚与仍在途在这里不可区分；</li>
 *     <li>不认识的数据库状态串必须转人工，绝不能被猜成成功；</li>
 *     <li>表没建必须报 503 能力不可用，不能伪装成 NOT_FOUND 让调用方无限重试；</li>
 *     <li>键为空/超长属于调用方错误，必须在打库之前就拒掉。</li>
 * </ol>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("S1 幂等对账判定")
class S1IdempotencyLookupServiceTest {

    private S1IdempotencyLookupService service;

    private S1IdempotencyMapper mapper;

    @BeforeEach
    void setUp() {
        service = new S1IdempotencyLookupService();
        mapper = mock(S1IdempotencyMapper.class);
        ReflectionTestUtils.setField(service, "idempotencyMapper", mapper);
    }

    private static S1IdempotencyRecord record(String status) {
        S1IdempotencyRecord record = new S1IdempotencyRecord();
        record.setIdempotencyKey("EXEC-1:2");
        record.setServiceName("j7");
        record.setEndpoint("/outbound/s1/ops-start");
        record.setActorId("zhangsan");
        record.setRequestHash("abcdef0123456789");
        record.setStatus(status);
        record.setResponseJson("{\"ok\":true}");
        return record;
    }

    private static S1IdempotencyFailure failure() {
        S1IdempotencyFailure failure = new S1IdempotencyFailure();
        failure.setIdempotencyKey("EXEC-1:2");
        failure.setServiceName("j7");
        failure.setEndpoint("/outbound/s1/ops-start");
        failure.setErrorCode("S1_MOBILE_INVALID");
        failure.setErrorMessage("手机号格式非法，重试也不会成功");
        return failure;
    }

    // ---------------------------------------------------------------- 判定

    @Test
    @DisplayName("两张表都没有：NOT_FOUND 必须判成可重试，不能判成失败")
    void missingEverywhereIsRetryableNotFound() {
        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_NOT_FOUND, view.getState());
        assertFalse(view.isFound());
        assertFalse(view.isFinalState(), "NOT_FOUND 不是终态");
        assertTrue(view.isRetryable(), "已回滚 OR 仍在途，必须带原键重试");
        assertEquals(S1IdempotencyView.ADVICE_RETRY_SAME_KEY, view.getRetryAdvice());
        assertNull(view.getResponseJson());
    }

    @Test
    @DisplayName("只有失败表有行：确定性失败，终态且不可重试，并带出失败原因")
    void failureLogOnlyIsTerminal() {
        when(mapper.selectFailure("EXEC-1:2")).thenReturn(failure());

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_FAILED_TERMINAL, view.getState());
        assertTrue(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_STOP_FAILED, view.getRetryAdvice());
        assertEquals("S1_MOBILE_INVALID", view.getFailureCode());
        assertEquals("手机号格式非法，重试也不会成功", view.getFailureMessage());
        assertEquals("j7", view.getServiceName(), "失败表也要带出是哪个服务哪个端点");
        assertEquals("/outbound/s1/ops-start", view.getEndpoint());
    }

    @Test
    @DisplayName("SUCCEEDED：终态，直接重放响应")
    void succeededIsReplayable() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record("SUCCEEDED"));

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_SUCCEEDED, view.getState());
        assertTrue(view.isFound());
        assertTrue(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_REPLAY_SUCCEEDED, view.getRetryAdvice());
        assertEquals("{\"ok\":true}", view.getResponseJson());
        assertEquals("abcdef0123456789", view.getRequestHash());
        assertEquals("zhangsan", view.getActorId());
    }

    @Test
    @DisplayName("COMPENSATED：终态，同键重试没有意义")
    void compensatedStopsRetry() {
        when(mapper.selectRecord("comp:EXEC-1:2")).thenReturn(record("COMPENSATED"));

        S1IdempotencyView view = service.lookup("comp:EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_COMPENSATED, view.getState());
        assertTrue(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_STOP_COMPENSATED, view.getRetryAdvice());
    }

    @Test
    @DisplayName("COMMITTED_PENDING_RESP：门闩插了但事务没提交完，非终态，继续重试")
    void pendingResponseIsRetryable() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record("COMMITTED_PENDING_RESP"));

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_COMMITTED_PENDING, view.getState());
        assertFalse(view.isFinalState());
        assertTrue(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_RETRY_SAME_KEY, view.getRetryAdvice());
    }

    @Test
    @DisplayName("不认识的数据库状态：原样带回并转人工，绝不猜成成功")
    void unknownStatusGoesToHumanReview() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record("PARTIALLY_ROLLED_BACK"));

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals("PARTIALLY_ROLLED_BACK", view.getState(), "未知状态必须原样暴露，便于排查");
        assertFalse(view.isFinalState());
        assertFalse(view.isRetryable(), "不认识就不许自动重试");
        assertEquals(S1IdempotencyView.ADVICE_HUMAN_REVIEW, view.getRetryAdvice());
    }

    @Test
    @DisplayName("状态为 null 当作未知状态处理，不能当成成功")
    void nullStatusIsNotSuccess() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record(null));

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertFalse(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_HUMAN_REVIEW, view.getRetryAdvice());
    }

    @Test
    @DisplayName("两张表都有行：以幂等表为准（失败表可能留着上次失败、这次已成功的痕迹）")
    void recordWinsOverFailureLog() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record("SUCCEEDED"));
        when(mapper.selectFailure("EXEC-1:2")).thenReturn(failure());

        S1IdempotencyView view = service.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_SUCCEEDED, view.getState());
        assertNull(view.getFailureCode());
    }

    // ---------------------------------------------------------------- 入参

    @Test
    @DisplayName("键两端空白被裁掉再查库")
    void keyIsTrimmed() {
        when(mapper.selectRecord("EXEC-1:2")).thenReturn(record("SUCCEEDED"));

        service.lookup("  EXEC-1:2  ");

        verify(mapper).selectRecord("EXEC-1:2");
    }

    @Test
    @DisplayName("空白键在打库之前就被拒掉")
    void blankKeyRejectedBeforeQuery() {
        assertThrows(IllegalArgumentException.class, () -> service.lookup("   "));
        assertThrows(IllegalArgumentException.class, () -> service.lookup(null));

        verify(mapper, never()).selectRecord(anyString());
        verify(mapper, never()).selectFailure(anyString());
    }

    @Test
    @DisplayName("128 字符的键合法，129 字符被拒（列宽上限，不能截断后查）")
    void keyLengthBoundary() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 128; i++) {
            sb.append('k');
        }
        String longest = sb.toString();
        assertDoesNotThrow(() -> service.lookup(longest));

        assertThrows(IllegalArgumentException.class, () -> service.lookup(longest + "k"));
    }

    // ---------------------------------------------------------------- 表缺失与其它异常

    @Test
    @DisplayName("表不存在（MySQL 1146）报能力不可用，而不是 NOT_FOUND")
    void missingTableIsUnavailableNotNotFound() {
        when(mapper.selectRecord(anyString())).thenThrow(new BadSqlGrammarException(
                "查询幂等表", "SELECT ...", new SQLException(
                "Table 'zo_wms.s1_idempotency_record' doesn't exist", "42S02", 1146)));

        S1IdempotencyUnavailableException ex = assertThrows(S1IdempotencyUnavailableException.class,
                () -> service.lookup("EXEC-1:2"));

        assertTrue(ex.getMessage().contains("migrate_s1_m3_exec_safety.sql"), "报错要直接告诉运维该跑哪个脚本");
    }

    @Test
    @DisplayName("只有 SQLState=42S02 也算表不存在")
    void sqlState42S02CountsAsMissingTable() {
        assertTrue(S1IdempotencyLookupService.isTableMissing(
                new BadSqlGrammarException("t", "s", new SQLException("gone", "42S02", 0))));
    }

    @Test
    @DisplayName("普通 SQL 异常（比如唯一键冲突 1062）不能被误判成表不存在")
    void ordinarySqlErrorIsNotMissingTable() {
        assertFalse(S1IdempotencyLookupService.isTableMissing(
                new BadSqlGrammarException("t", "s", new SQLException("Duplicate entry", "23000", 1062))));
        assertFalse(S1IdempotencyLookupService.isTableMissing(new IllegalStateException("兜底")));
        assertFalse(S1IdempotencyLookupService.isTableMissing(null));
    }

    @Test
    @DisplayName("其它数据访问异常原样抛出：不吞、不改写、不降级")
    void otherDataAccessExceptionPropagates() {
        DataIntegrityViolationException boom = new DataIntegrityViolationException("数据库说不行");
        when(mapper.selectRecord(anyString())).thenThrow(boom);

        DataIntegrityViolationException thrown = assertThrows(DataIntegrityViolationException.class,
                () -> service.lookup("EXEC-1:2"));

        assertSame(boom, thrown);
    }
}
