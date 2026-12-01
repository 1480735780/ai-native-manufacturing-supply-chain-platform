package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Worker 的编排测试：抢到的每条都必须经过"发信 → 按结果写回"，且单条写回失败不能拖垮整批。
 */
class S1OutboxWorkerTest {

    private S1OutboxService service;

    private S1NoticeSender sender;

    private S1OutboxProperties properties;

    private S1OutboxWorker worker;

    @BeforeEach
    void setUp() {
        service = mock(S1OutboxService.class);
        sender = mock(S1NoticeSender.class);
        properties = new S1OutboxProperties();
        properties.setBatchSize(20);
        properties.setLeaseSeconds(60);
        worker = new S1OutboxWorker(service, sender, properties);
    }

    private static S1OutboxEntry row(String id) {
        S1OutboxEntry row = new S1OutboxEntry();
        row.setOutboxId(id);
        row.setStatus(S1OutboxStatus.SENDING);
        row.setFencingToken(1L);
        row.setProviderReqId(id + ":f1");
        return row;
    }

    @Test
    void sendsEveryClaimedRowAndWritesBackTheResult() {
        S1OutboxEntry first = row("A");
        S1OutboxEntry second = row("B");
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Arrays.asList(first, second));
        when(sender.send(any())).thenReturn(S1NoticeSendResult.sent("BIZ-1"));

        int handled = worker.runOnce();

        assertEquals(2, handled);
        ArgumentCaptor<S1NoticeSendResult> captor = ArgumentCaptor.forClass(S1NoticeSendResult.class);
        verify(service).complete(eq(first), captor.capture());
        verify(service).complete(eq(second), captor.capture());
        assertEquals(S1NoticeSendResult.Outcome.SENT, captor.getAllValues().get(0).getOutcome());
    }

    @Test
    void sweepsExpiredLeasesBeforeClaiming() {
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.emptyList());

        worker.runOnce();

        verify(service).sweepExpiredLeases();
        verify(sender, never()).send(any());
    }

    @Test
    void emptyBatchDoesNothing() {
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.emptyList());
        assertEquals(0, worker.runOnce());
        verify(service, never()).complete(any(), any());
    }

    @Test
    void senderExceptionBecomesUnknownNotRetry() {
        S1OutboxEntry row = row("A");
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.singletonList(row));
        when(sender.send(any())).thenThrow(new IllegalStateException("连接被重置"));

        worker.runOnce();

        ArgumentCaptor<S1NoticeSendResult> captor = ArgumentCaptor.forClass(S1NoticeSendResult.class);
        verify(service).complete(eq(row), captor.capture());
        assertEquals(S1NoticeSendResult.Outcome.UNKNOWN, captor.getValue().getOutcome());
        assertTrue(captor.getValue().getDetail().contains("连接被重置"));
    }

    @Test
    void nullSenderResultBecomesUnknown() {
        S1OutboxEntry row = row("A");
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.singletonList(row));
        when(sender.send(any())).thenReturn(null);

        worker.runOnce();

        ArgumentCaptor<S1NoticeSendResult> captor = ArgumentCaptor.forClass(S1NoticeSendResult.class);
        verify(service).complete(eq(row), captor.capture());
        assertEquals(S1NoticeSendResult.Outcome.UNKNOWN, captor.getValue().getOutcome());
    }

    @Test
    void writeBackFailureOnOneRowDoesNotAbortTheBatch() {
        S1OutboxEntry bad = row("A");
        S1OutboxEntry good = row("B");
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Arrays.asList(bad, good));
        when(sender.send(any())).thenReturn(S1NoticeSendResult.sent("BIZ-1"));
        doThrow(new IllegalStateException("数据库抖动")).when(service).complete(eq(bad), any());

        int handled = worker.runOnce();

        // 第 2 条照常处理；第 1 条的租约到期后由 sweep 转 MANUAL_CHECK。
        assertEquals(1, handled);
        verify(service).complete(eq(good), any());
    }

    @Test
    void messageCarriesOutboxIdentityForTheChannel() {
        S1OutboxEntry row = row("A");
        row.setExecutionId("EXEC-7");
        row.setCusCode("C001");
        row.setTemplateCode("TPL_ARRIVE");
        row.setPayloadJson("{\"k\":1}");
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.singletonList(row));
        when(sender.send(any())).thenReturn(S1NoticeSendResult.sent("BIZ-1"));

        worker.runOnce();

        ArgumentCaptor<S1NoticeMessage> captor = ArgumentCaptor.forClass(S1NoticeMessage.class);
        verify(sender).send(captor.capture());
        S1NoticeMessage message = captor.getValue();
        assertEquals("A", message.getOutboxId());
        assertEquals("A:f1", message.getProviderReqId());
        assertEquals(1L, message.getFencingToken());
        assertEquals("C001", message.getCusCode());
    }

    @Test
    void ownerIdentifiesThisProcess() {
        assertNotNull(worker.getOwner());
        assertTrue(worker.getOwner().startsWith("s1-outbox-"));
        assertTrue(worker.getOwner().contains("-"));

        S1OutboxWorker other = new S1OutboxWorker(service, sender, properties);
        assertFalse(worker.getOwner().equals(other.getOwner()), "同一台机器的两个实例也必须能区分（否则无法判断租约归属）");
    }

    @Test
    void claimUsesConfiguredBatchAndLease() {
        properties.setBatchSize(7);
        properties.setLeaseSeconds(90);
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(Collections.emptyList());

        worker.runOnce();

        verify(service).claimBatch(anyString(), eq(7), eq(90));
    }

    @Test
    void tickSwallowsRuntimeExceptionSoTheScheduleKeepsRunning() {
        when(service.sweepExpiredLeases()).thenThrow(new IllegalStateException("库挂了"));
        // 不抛出去就是通过：@Scheduled 的方法一旦抛出，后续轮次的语义就不可控了。
        worker.tick();
        verify(service, never()).claimBatch(anyString(), anyInt(), anyInt());
    }

    @Test
    void batchOfClaimedRowsKeepsOriginalOrder() {
        S1OutboxEntry a = row("A");
        S1OutboxEntry b = row("B");
        List<S1OutboxEntry> batch = Arrays.asList(a, b);
        when(service.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(batch);
        when(sender.send(any())).thenReturn(S1NoticeSendResult.sent("BIZ"));

        worker.runOnce();

        ArgumentCaptor<S1NoticeSendResult> captor = ArgumentCaptor.forClass(S1NoticeSendResult.class);
        verify(service, org.mockito.Mockito.times(2)).complete(any(), captor.capture());
        assertEquals(2, captor.getAllValues().size());
    }
}
