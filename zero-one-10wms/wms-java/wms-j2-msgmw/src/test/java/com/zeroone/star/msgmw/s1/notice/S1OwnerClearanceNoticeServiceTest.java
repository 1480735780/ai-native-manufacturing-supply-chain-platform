package com.zeroone.star.msgmw.s1.notice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.msgmw.s1.outbox.S1OutboxEntry;
import com.zeroone.star.msgmw.s1.outbox.S1OutboxMapper;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OWNER_CLEARANCE_NOTICE 入队服务的单元测试。
 *
 * <p>重点在「与客户通知互不干扰」：动作码不同、主键前缀不同、去重键虽然同形状但模板不同。</p>
 */
class S1OwnerClearanceNoticeServiceTest {

    private S1OutboxMapper outboxMapper;
    private S1OwnerClearanceNoticeService service;

    @BeforeEach
    void setUp() {
        outboxMapper = mock(S1OutboxMapper.class);
        service = new S1OwnerClearanceNoticeService(outboxMapper, new ObjectMapper(), true);
    }

    @Test
    @DisplayName("入队一行 PENDING，动作码与主键前缀与客户通知不同")
    void enqueuesPendingRow() {
        S1CustomerNoticeVO vo = service.notify(request(), claims(S1OwnerClearanceNoticeService.ACTION_CODE));

        ArgumentCaptor<S1OutboxEntry> captor = ArgumentCaptor.forClass(S1OutboxEntry.class);
        verify(outboxMapper).insert(captor.capture());
        S1OutboxEntry entry = captor.getValue();
        assertEquals("PENDING", entry.getStatus());
        assertTrue(entry.getOutboxId().startsWith("OCN-"));
        assertEquals(40, entry.getOutboxId().length());
        assertEquals("exec-9:2", entry.getIdempotencyKey());
        assertTrue(entry.getDedupeWindowKey().startsWith("C001:WAVE-3:CLEARANCE_DONE:"));
        assertEquals("{\"ref\":\"DO-1\"}", entry.getPayloadJson());

        assertEquals("OWNER_CLEARANCE_NOTICE", vo.getActionCode());
        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
        assertEquals("M3_ENQUEUED", vo.getStage());
    }

    @Test
    @DisplayName("dry-run 不写库")
    void dryRunDoesNotInsert() {
        S1CustomerNoticeVO vo = new S1OwnerClearanceNoticeService(outboxMapper, new ObjectMapper(), false)
                .notify(request(), claims(S1OwnerClearanceNoticeService.ACTION_CODE));

        assertFalse(vo.isExecuted());
        assertTrue(vo.isDryRun());
        assertEquals("PLANNED", vo.getStatus());
        assertEquals("M3_DRY_RUN_NO_WRITE", vo.getStage());
        verify(outboxMapper, never()).insert(any(S1OutboxEntry.class));
    }

    @Test
    @DisplayName("命中当日去重复用既有行")
    void duplicateReusesExistingRow() {
        when(outboxMapper.insert(any(S1OutboxEntry.class))).thenThrow(new DuplicateKeyException("dup"));
        S1OutboxEntry existing = new S1OutboxEntry();
        existing.setOutboxId("OCN-EXISTING");
        existing.setStatus("SENT");
        when(outboxMapper.selectByDedupeWindowKey(any(String.class))).thenReturn(existing);

        S1CustomerNoticeVO vo = service.notify(request(), claims(S1OwnerClearanceNoticeService.ACTION_CODE));

        assertTrue(vo.isDeduped());
        assertEquals("OCN-EXISTING", vo.getOutboxId());
        assertEquals("SENT", vo.getStatus());
    }

    @Test
    @DisplayName("冲突且读不到既有行是终结性失败")
    void duplicateWithoutRowIsTerminal() {
        when(outboxMapper.insert(any(S1OutboxEntry.class))).thenThrow(new DuplicateKeyException("dup"));
        when(outboxMapper.selectByDedupeWindowKey(any(String.class))).thenReturn(null);
        when(outboxMapper.selectById(any(String.class))).thenReturn(null);

        assertThrows(S1TerminalFailureException.class,
                () -> service.notify(request(), claims(S1OwnerClearanceNoticeService.ACTION_CODE)));
    }

    @Test
    @DisplayName("票据动作码写成客户通知就拒绝")
    void wrongActionCodeForbidden() {
        assertThrows(S1AuthorizationException.class,
                () -> service.notify(request(), claims(S1CustomerNoticeService.ACTION_CODE)));
    }

    @Test
    @DisplayName("主键与客户通知不撞：同一幂等键两边算出的行不同")
    void outboxIdDiffersFromCustomerNotice() {
        String key = "exec-9:2";
        assertFalse(S1OwnerClearanceNoticeService.outboxId(key)
                .equals(S1CustomerNoticeService.outboxId(key)));
    }

    private S1ExecGrantClaims claims(String actionCode) {
        return new S1ExecGrantClaims("exec-9", actionCode, "W01", Collections.singletonList("C001"),
                Collections.singletonList("exec-9"), "hash-9", "jti-9", 1700000000L, 1700000006L);
    }

    private S1CustomerNoticeRequest request() {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("ref", "DO-1");
        S1CustomerNoticeRequest request = new S1CustomerNoticeRequest();
        request.setExecutionId("exec-9");
        request.setStepSeq(2);
        request.setWarehouse("W01");
        request.setCusCode("C001");
        request.setWaveId("WAVE-3");
        request.setChannel("EMAIL");
        request.setTemplateCode("CLEARANCE_DONE");
        request.setPayload(payload);
        request.setReason("放行完成");
        return request;
    }
}
