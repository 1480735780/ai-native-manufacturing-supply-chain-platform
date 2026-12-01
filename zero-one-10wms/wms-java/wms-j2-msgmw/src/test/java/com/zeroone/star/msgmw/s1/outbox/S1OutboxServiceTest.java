package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Outbox 服务的判定测试（Mapper 全部 mock）：这里锁的是"什么情况下允许改行、改成什么"，
 * 真 SQL 与并发留给 {@code S1OutboxMySqlIT}。
 */
class S1OutboxServiceTest {

    private S1OutboxMapper mapper;

    private S1OutboxProperties properties;

    private S1OutboxService service;

    @BeforeEach
    void setUp() {
        mapper = mock(S1OutboxMapper.class);
        properties = new S1OutboxProperties();
        service = new S1OutboxService(mapper, properties);
    }

    private static S1OutboxEntry entry(String status, long token) {
        S1OutboxEntry row = new S1OutboxEntry();
        row.setOutboxId("OUT-1");
        row.setStatus(status);
        row.setFencingToken(token);
        row.setRetryCount(0);
        return row;
    }

    // ---------- cancel ----------

    @Test
    void cancelUpdatesPendingRow() {
        S1OutboxEntry pending = entry(S1OutboxStatus.PENDING, 0L);
        S1OutboxEntry cancelled = entry(S1OutboxStatus.CANCELLED, 0L);
        when(mapper.selectById("OUT-1")).thenReturn(pending, cancelled);
        when(mapper.cancel("OUT-1")).thenReturn(1);

        S1OutboxEntry result = service.cancel("OUT-1");

        assertEquals(S1OutboxStatus.CANCELLED, result.getStatus());
        verify(mapper).cancel("OUT-1");
    }

    @Test
    void cancelRejectsWhenNoPendingRowWasAffected() {
        when(mapper.selectById("OUT-1")).thenReturn(entry(S1OutboxStatus.SENDING, 1L));
        when(mapper.cancel("OUT-1")).thenReturn(0);

        assertThrows(S1OutboxConflictException.class, () -> service.cancel("OUT-1"));
    }

    @Test
    void cancelRejectsBlankIdBeforeHittingDatabase() {
        assertThrows(IllegalArgumentException.class, () -> service.cancel("  "));
        verify(mapper, never()).selectById(anyString());
    }

    @Test
    void cancelReportsMissingRow() {
        when(mapper.selectById("OUT-1")).thenReturn(null);
        assertThrows(S1OutboxNotFoundException.class, () -> service.cancel("OUT-1"));
        verify(mapper, never()).cancel(anyString());
    }

    // ---------- resolve-manual ----------

    @Test
    void resolveRequiresEvidenceBeforeReadingTheRow() {
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveManual("OUT-1", "RETRY_ONCE", "   ", "u001"));
        verify(mapper, never()).selectById(anyString());
    }

    @Test
    void resolveRejectsUnknownAction() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.resolveManual("OUT-1", "FORCE_SEND", "已与客户确认", "u001"));
        assertTrue(ex.getMessage().contains("RETRY_ONCE"));
        verify(mapper, never()).selectById(anyString());
    }

    @Test
    void resolveRejectsRowsThatAreNotWaitingForHuman() {
        when(mapper.selectById("OUT-1")).thenReturn(entry(S1OutboxStatus.PENDING, 0L));

        assertThrows(S1OutboxConflictException.class,
                () -> service.resolveManual("OUT-1", "RETRY_ONCE", "已与客户确认", "u001"));
        verify(mapper, never()).resolveRetryOnce(anyString(), anyLong(), anyLong(), anyString(), anyString());
    }

    @Test
    void retryOnceBumpsTokenAndForcesNewProviderRequestId() {
        when(mapper.selectById("OUT-1"))
                .thenReturn(entry(S1OutboxStatus.MANUAL_CHECK, 3L), entry(S1OutboxStatus.PENDING, 4L));
        when(mapper.resolveRetryOnce(anyString(), anyLong(), anyLong(), anyString(), anyString())).thenReturn(1);

        S1OutboxEntry result = service.resolveManual("OUT-1", "RETRY_ONCE", "已与客户确认，同意重发", "u001");

        ArgumentCaptor<Long> expected = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> next = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> reqId = ArgumentCaptor.forClass(String.class);
        verify(mapper).resolveRetryOnce(eq("OUT-1"), expected.capture(), next.capture(), reqId.capture(), anyString());
        assertEquals(3L, expected.getValue());
        assertEquals(4L, next.getValue());
        assertEquals("OUT-1:f4", reqId.getValue());
        assertEquals(S1OutboxStatus.PENDING, result.getStatus());
    }

    @Test
    void retryOnceReportsConflictWhenCasLosesRace() {
        when(mapper.selectById("OUT-1")).thenReturn(entry(S1OutboxStatus.MANUAL_CHECK, 3L));
        when(mapper.resolveRetryOnce(anyString(), anyLong(), anyLong(), anyString(), anyString())).thenReturn(0);

        assertThrows(S1OutboxConflictException.class,
                () -> service.resolveManual("OUT-1", "RETRY_ONCE", "已确认", "u001"));
    }

    @Test
    void abandonWritesEvidenceAndKeepsToken() {
        when(mapper.selectById("OUT-1"))
                .thenReturn(entry(S1OutboxStatus.MANUAL_CHECK, 2L), entry(S1OutboxStatus.DEAD, 2L));
        when(mapper.resolveAbandon(anyString(), anyString())).thenReturn(1);

        S1OutboxEntry result = service.resolveManual("OUT-1", "ABANDON", "客户已拒收电话", "u001");

        verify(mapper).resolveAbandon(eq("OUT-1"), eq("ABANDON；operator=u001；客户已拒收电话"));
        assertEquals(S1OutboxStatus.DEAD, result.getStatus());
    }

    // ---------- complete ----------

    @Test
    void sentIsWrittenBackWithToken() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 7L);
        when(mapper.markSent("OUT-1", 7L, "BIZ-9")).thenReturn(1);

        service.complete(row, S1NoticeSendResult.sent("BIZ-9"));

        verify(mapper).markSent("OUT-1", 7L, "BIZ-9");
    }

    @Test
    void lostLeaseOnSuccessIsNotOverwrittenSilently() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 7L);
        when(mapper.markSent(anyString(), anyLong(), anyString())).thenReturn(0);

        // 0 行只意味着"这行已经不归我了"，不该抛异常中断同批其它行。
        assertDoesNotThrow(() -> service.complete(row, S1NoticeSendResult.sent("BIZ-9")));
    }

    @Test
    void retryableSchedulesBackoffWithIncrementedAttempt() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 1L);
        when(mapper.reschedule(anyString(), anyLong(), anyInt(), any())).thenReturn(1);

        service.complete(row, S1NoticeSendResult.retryable("HTTP 503"));

        ArgumentCaptor<Integer> attempt = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<LocalDateTime> at = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(mapper).reschedule(eq("OUT-1"), eq(1L), attempt.capture(), at.capture());
        assertEquals(1, attempt.getValue());
        long delay = Duration.between(LocalDateTime.now(), at.getValue()).getSeconds();
        // 基准 30s，退化到 10% 抖动内（attempt=1 时 factor 恰为 1.0，即正好 30s）。
        assertTrue(delay >= 27 && delay <= 35, "第 1 次重试应在约 30s 后，实际 " + delay + "s");
    }

    @Test
    void retryableAfterMaxAttemptsBecomesDead() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 1L);
        row.setRetryCount(4);
        when(mapper.markDead(anyString(), anyLong(), anyString())).thenReturn(1);

        service.complete(row, S1NoticeSendResult.retryable("HTTP 503"));

        verify(mapper).markDead(eq("OUT-1"), eq(1L), eq("EXHAUSTED:HTTP 503；已尝试 5 次"));
        verify(mapper, never()).reschedule(anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void nullRetryCountIsTreatedAsZero() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 1L);
        row.setRetryCount(null);
        when(mapper.reschedule(anyString(), anyLong(), anyInt(), any())).thenReturn(1);

        service.complete(row, S1NoticeSendResult.retryable("连接被拒绝"));

        ArgumentCaptor<Integer> attempt = ArgumentCaptor.forClass(Integer.class);
        verify(mapper).reschedule(anyString(), anyLong(), attempt.capture(), any());
        assertEquals(1, attempt.getValue());
    }

    @Test
    void permanentFailureGoesStraightToDead() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 1L);
        when(mapper.markDead(anyString(), anyLong(), anyString())).thenReturn(1);

        service.complete(row, S1NoticeSendResult.permanent("手机号非法"));

        verify(mapper).markDead(eq("OUT-1"), eq(1L), eq("PERMANENT:手机号非法"));
        verify(mapper, never()).reschedule(anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void unknownOutcomeNeverRetriesAutomatically() {
        S1OutboxEntry row = entry(S1OutboxStatus.SENDING, 1L);
        when(mapper.markManualCheck(anyString(), anyLong(), anyString())).thenReturn(1);

        service.complete(row, S1NoticeSendResult.unknown("超时，无法确认"));

        verify(mapper).markManualCheck(eq("OUT-1"), eq(1L), eq("UNKNOWN:超时，无法确认"));
        verify(mapper, never()).markDead(anyString(), anyLong(), anyString());
        verify(mapper, never()).reschedule(anyString(), anyLong(), anyInt(), any());
    }

    // ---------- claimBatch ----------

    @Test
    void claimBatchOnlyReturnsRowsItActuallyWon() {
        S1OutboxEntry a = entry(S1OutboxStatus.PENDING, 0L);
        a.setOutboxId("A");
        S1OutboxEntry b = entry(S1OutboxStatus.PENDING, 5L);
        b.setOutboxId("B");
        when(mapper.selectClaimable(20)).thenReturn(Arrays.asList(a, b));
        when(mapper.claim(eq("A"), eq(0L), anyString(), eq(60), eq(1L), eq("A:f1"))).thenReturn(1);
        when(mapper.claim(eq("B"), eq(5L), anyString(), eq(60), eq(6L), eq("B:f6"))).thenReturn(0);

        List<S1OutboxEntry> claimed = service.claimBatch("owner-1", 20, 60);

        assertEquals(1, claimed.size());
        assertEquals("A", claimed.get(0).getOutboxId());
        assertEquals(S1OutboxStatus.SENDING, claimed.get(0).getStatus());
        assertEquals("owner-1", claimed.get(0).getLeaseOwner());
        assertEquals(1L, claimed.get(0).getFencingToken());
        assertEquals("A:f1", claimed.get(0).getProviderReqId());
    }

    @Test
    void claimBatchWithNothingClaimableReturnsEmpty() {
        when(mapper.selectClaimable(anyInt())).thenReturn(Collections.emptyList());
        assertTrue(service.claimBatch("owner-1", 20, 60).isEmpty());
        verify(mapper, never()).claim(anyString(), anyLong(), anyString(), anyInt(), anyLong(), anyString());
    }

    // ---------- detail / 静态格式 ----------

    @Test
    void detailReportsMissingRow() {
        when(mapper.selectById("nope")).thenReturn(null);
        assertThrows(S1OutboxNotFoundException.class, () -> service.detail("nope"));
    }

    @Test
    void providerRequestIdCarriesTheFence() {
        assertEquals("OUT-9:f3", S1OutboxService.providerReqId("OUT-9", 3));
        assertEquals("OUT-9:f0", S1OutboxService.providerReqId("OUT-9", 0),
                "内部关联号按字面拼 token：真实调用前 claim 一定已经把 token 抬到 ≥1");
    }

    @Test
    void dedupeWindowKeyIsScopedToCustomerWaveTemplateAndDay() {
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 23, 59, 59);
        assertEquals("C001:W7788:TPL_ARRIVE:20261201", S1OutboxService.dedupeWindowKey("C001", "W7788", "TPL_ARRIVE", at));
        assertNotNull(S1OutboxService.dedupeWindowKey("C001", "W7788", "TPL_ARRIVE", null),
                "缺省时间戳时也要给出一个可用的去重键，不能返回 null");
    }

    @Test
    void statusTerminalityFollowsTheStateMachine() {
        assertFalse(S1OutboxStatus.isTerminal(S1OutboxStatus.PENDING));
        assertFalse(S1OutboxStatus.isTerminal(S1OutboxStatus.SENDING));
        assertFalse(S1OutboxStatus.isTerminal(S1OutboxStatus.MANUAL_CHECK));
        assertTrue(S1OutboxStatus.isTerminal(S1OutboxStatus.SENT));
        assertTrue(S1OutboxStatus.isTerminal(S1OutboxStatus.CANCELLED));
        assertTrue(S1OutboxStatus.isTerminal(S1OutboxStatus.DEAD));
    }

    @Test
    void entryDefaultsMissingNumbersToZero() {
        S1OutboxEntry row = new S1OutboxEntry();
        assertEquals(0L, row.tokenValue());
        assertEquals(0, row.retryValue());
        assertSame(row, row);
    }
}
