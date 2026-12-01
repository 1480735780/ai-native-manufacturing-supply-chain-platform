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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CUSTOMER_NOTICE 入队侧的单元测试：不连库，只锁服务自己的决定。
 *
 * <p>真库唯一键冲突由 {@code S1OutboxMySqlIT}/{@code S1OutboxCrashRecoveryMySqlIT} 覆盖；
 * 本类用 {@link DuplicateKeyException} 直接把「冲突」递进来。</p>
 */
class S1CustomerNoticeServiceTest {

    private S1OutboxMapper outboxMapper;
    private ObjectMapper objectMapper;
    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        outboxMapper = mock(S1OutboxMapper.class);
        objectMapper = new ObjectMapper();
        claims = claims(S1CustomerNoticeService.ACTION_CODE, "W01", Collections.singletonList("C001"));
    }

    @Test
    @DisplayName("dry-run 只算出会落成什么，不写库")
    void dryRunDoesNotInsert() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, false);

        S1CustomerNoticeVO vo = service.notify(request(), claims);

        assertFalse(vo.isExecuted());
        assertTrue(vo.isDryRun());
        assertFalse(vo.isDeduped());
        assertEquals("PLANNED", vo.getStatus());
        assertEquals("M3_DRY_RUN_NO_WRITE", vo.getStage());
        assertEquals("exec-9:2", vo.getIdempotencyKey());
        assertTrue(vo.getDedupeWindowKey().startsWith("C001:WAVE-7:ARRIVAL_NOTICE:"));
        verify(outboxMapper, never()).insert(any(S1OutboxEntry.class));
    }

    @Test
    @DisplayName("入队写入 PENDING 行，键与载荷都按契约落")
    void enqueueWritesPendingRow() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);

        S1CustomerNoticeVO vo = service.notify(request(), claims);

        ArgumentCaptor<S1OutboxEntry> captor = ArgumentCaptor.forClass(S1OutboxEntry.class);
        verify(outboxMapper, times(1)).insert(captor.capture());
        S1OutboxEntry entry = captor.getValue();
        assertEquals("exec-9:2", entry.getIdempotencyKey());
        assertEquals(vo.getOutboxId(), entry.getOutboxId());
        assertEquals(40, entry.getOutboxId().length());
        assertTrue(entry.getOutboxId().startsWith("S1MSG-"));
        assertEquals("PENDING", entry.getStatus());
        assertEquals("exec-9", entry.getExecutionId());
        assertEquals("C001", entry.getCusCode());
        assertEquals("SMS", entry.getChannel());
        assertEquals("ARRIVAL_NOTICE", entry.getTemplateCode());
        assertTrue(entry.getPayloadJson().contains("\"plate\":\"沪A12345\""));

        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
        assertFalse(vo.isDeduped());
        assertEquals("PENDING", vo.getStatus());
        assertEquals("M3_ENQUEUED", vo.getStage());
        assertEquals("jti-9", vo.getJti());
    }

    @Test
    @DisplayName("24h 去重命中时复用既有行，不新增")
    void dedupeReusesExistingRow() {
        S1OutboxEntry existing = new S1OutboxEntry();
        existing.setOutboxId("S1MSG-existing");
        existing.setStatus("PENDING");
        when(outboxMapper.insert(any(S1OutboxEntry.class))).thenThrow(new DuplicateKeyException("dup"));
        when(outboxMapper.selectByDedupeWindowKey(anyString())).thenReturn(existing);
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);

        S1CustomerNoticeVO vo = service.notify(request(), claims);

        assertTrue(vo.isDeduped());
        assertTrue(vo.isExecuted());
        assertEquals("S1MSG-existing", vo.getOutboxId());
        assertEquals("PENDING", vo.getStatus());
    }

    @Test
    @DisplayName("冲突却读不到既有行是终结性失败，不能当成功返回")
    void conflictWithoutRecordIsTerminal() {
        when(outboxMapper.insert(any(S1OutboxEntry.class))).thenThrow(new DuplicateKeyException("dup"));
        when(outboxMapper.selectByDedupeWindowKey(anyString())).thenReturn(null);
        when(outboxMapper.selectById(anyString())).thenReturn(null);
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);

        S1TerminalFailureException error = assertThrows(S1TerminalFailureException.class,
                () -> service.notify(request(), claims));
        assertEquals("NOTICE_ENQUEUE_CONFLICT", error.getCode());
    }

    @Test
    @DisplayName("没有票据一律拒绝")
    void nullClaimsForbidden() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        assertThrows(S1AuthorizationException.class, () -> service.notify(request(), null));
    }

    @Test
    @DisplayName("票据动作码不一致拒绝")
    void actionMismatchForbidden() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        S1ExecGrantClaims wrong = claims("TTL_RELEASE", "W01", Collections.singletonList("C001"));
        assertThrows(S1AuthorizationException.class, () -> service.notify(request(), wrong));
    }

    @Test
    @DisplayName("仓库超出票据范围拒绝")
    void warehouseMismatchForbidden() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        S1ExecGrantClaims other = claims(S1CustomerNoticeService.ACTION_CODE, "W02", Collections.singletonList("C001"));
        assertThrows(S1AuthorizationException.class, () -> service.notify(request(), other));
    }

    @Test
    @DisplayName("货主超出票据范围拒绝")
    void cusCodeOutsideClaimsForbidden() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        S1ExecGrantClaims other = claims(S1CustomerNoticeService.ACTION_CODE, "W01", Collections.singletonList("C777"));
        assertThrows(S1AuthorizationException.class, () -> service.notify(request(), other));
    }

    @Test
    @DisplayName("票据不带货主范围时不做货主过滤")
    void emptyClaimCusCodesSkipsFilter() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        S1ExecGrantClaims broad = claims(S1CustomerNoticeService.ACTION_CODE, "W01", Collections.<String>emptyList());

        S1CustomerNoticeVO vo = service.notify(request(), broad);

        assertTrue(vo.isExecuted());
        verify(outboxMapper, times(1)).insert(any(S1OutboxEntry.class));
    }

    @Test
    @DisplayName("缺字段逐项拒绝，且不触达 Outbox")
    void missingFieldsRejected() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);

        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("executionId"), claims));
        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("warehouse"), claims));
        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("cusCode"), claims));
        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("waveId"), claims));
        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("channel"), claims));
        assertThrows(IllegalArgumentException.class, () -> service.notify(mutate("templateCode"), claims));

        S1CustomerNoticeRequest noStep = request();
        noStep.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, () -> service.notify(noStep, claims));

        verify(outboxMapper, never()).insert(any(S1OutboxEntry.class));
    }

    @Test
    @DisplayName("出队主键由幂等键唯一决定，长度对齐列宽")
    void outboxIdIsDeterministic() {
        String first = S1CustomerNoticeService.outboxId("exec-9:2");
        String again = S1CustomerNoticeService.outboxId("exec-9:2");
        String other = S1CustomerNoticeService.outboxId("exec-9:3");

        assertEquals(first, again);
        assertTrue(!first.equals(other));
        assertEquals(40, first.length());
        assertTrue(first.startsWith("S1MSG-"));
    }

    @Test
    @DisplayName("24h 去重键形状为 {cus}:{wave}:{tpl}:{yyyymmdd}")
    void dedupeWindowKeyShape() {
        String key = S1CustomerNoticeService.dedupeWindowKey(request());
        String[] parts = key.split(":");
        assertEquals(4, parts.length);
        assertEquals("C001", parts[0]);
        assertEquals("WAVE-7", parts[1]);
        assertEquals("ARRIVAL_NOTICE", parts[2]);
        assertEquals(8, parts[3].length());
        assertTrue(parts[3].matches("\\d{8}"));
    }

    @Test
    @DisplayName("载荷为空时写成 {}，不是 null")
    void nullPayloadSerializesAsEmptyObject() {
        S1CustomerNoticeService service = new S1CustomerNoticeService(outboxMapper, objectMapper, true);
        S1CustomerNoticeRequest request = request();
        request.setPayload(null);

        service.notify(request, claims);

        ArgumentCaptor<S1OutboxEntry> captor = ArgumentCaptor.forClass(S1OutboxEntry.class);
        verify(outboxMapper).insert(captor.capture());
        assertEquals("{}", captor.getValue().getPayloadJson());
    }

    private S1ExecGrantClaims claims(String actionCode, String warehouse, java.util.List<String> cusCodes) {
        return new S1ExecGrantClaims("exec-9", actionCode, warehouse, cusCodes,
                Collections.singletonList("exec-9"), "hash-9", "jti-9", 1700000000L, 1700000006L);
    }

    private S1CustomerNoticeRequest request() {
        S1CustomerNoticeRequest request = new S1CustomerNoticeRequest();
        request.setExecutionId("exec-9");
        request.setStepSeq(2);
        request.setWarehouse("W01");
        request.setCusCode("C001");
        request.setWaveId("WAVE-7");
        request.setChannel("SMS");
        request.setTemplateCode("ARRIVAL_NOTICE");
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("plate", "沪A12345");
        request.setPayload(payload);
        request.setReason("到货提醒");
        return request;
    }

    private S1CustomerNoticeRequest mutate(String field) {
        S1CustomerNoticeRequest request = request();
        if ("executionId".equals(field)) {
            request.setExecutionId(" ");
        } else if ("warehouse".equals(field)) {
            request.setWarehouse(null);
        } else if ("cusCode".equals(field)) {
            request.setCusCode("");
        } else if ("waveId".equals(field)) {
            request.setWaveId("  ");
        } else if ("channel".equals(field)) {
            request.setChannel(null);
        } else if ("templateCode".equals(field)) {
            request.setTemplateCode("");
        }
        return request;
    }
}
