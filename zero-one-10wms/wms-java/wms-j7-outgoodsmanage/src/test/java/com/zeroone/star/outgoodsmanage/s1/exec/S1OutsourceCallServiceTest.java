package com.zeroone.star.outgoodsmanage.s1.exec;

import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCallRequest;
import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCompensateRequest;
import com.zeroone.star.outgoodsmanage.s1.mapper.S1OutsourceDispatchMapper;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OutsourceCallVO;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyCoordinator;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyGate;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * {@link S1OutsourceCallService} 的行为用例（不连库）。
 *
 * <p>重点不在「能不能写进去」，而在四类边界：
 * 无票据 / 范围与票据不一致 / 开关关闭时一行都不写 / 补偿的三种状态分支。
 * 真库那一半在 {@code S1OutsourceCallMySqlIT}。</p>
 */
class S1OutsourceCallServiceTest {

    private S1OutsourceCallService service;

    private S1M3Properties properties;

    private FakeDispatchMapper mapper;

    private S1IdempotencyCoordinator coordinator;

    private S1IdempotencyGate gate;

    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        service = new S1OutsourceCallService();
        properties = new S1M3Properties();
        mapper = new FakeDispatchMapper();
        gate = mock(S1IdempotencyGate.class);
        coordinator = mock(S1IdempotencyCoordinator.class);
        when(coordinator.getGate()).thenReturn(gate);

        ReflectionTestUtils.setField(service, "dispatchMapper", mapper);
        ReflectionTestUtils.setField(service, "m3Properties", properties);
        ReflectionTestUtils.setField(service, "idempotencyCoordinator", coordinator);

        claims = new S1ExecGrantClaims("EXE-1", S1OutsourceCallService.ACTION_CODE, "WH-01",
                Collections.singletonList("C01"), Arrays.asList("E1", "E2"),
                "hash", "JTI-1", 0L, Long.MAX_VALUE);
    }

    private S1OutsourceCallRequest request() {
        S1OutsourceCallRequest request = new S1OutsourceCallRequest();
        request.setWarehouse("WH-01");
        request.setCusCodes(Collections.singletonList("C01"));
        request.setEntityIds(Arrays.asList("E1", "E2"));
        request.setWaveId("WAVE-1");
        request.setHeadcount(4);
        request.setDurationHours(new BigDecimal("2.5"));
        request.setUnitPrice(new BigDecimal("33.33"));
        request.setStepSeq(1);
        request.setReason("爆仓临时外包");
        return request;
    }

    private S1OutsourceCompensateRequest compensateRequest() {
        S1OutsourceCompensateRequest request = new S1OutsourceCompensateRequest();
        request.setWarehouse("WH-01");
        request.setCusCodes(Collections.singletonList("C01"));
        request.setEntityIds(Arrays.asList("E1", "E2"));
        request.setDispatchId("OSD-x");
        request.setStepSeq(1);
        request.setReason("外包方未到岗");
        return request;
    }

    @Test
    @DisplayName("write-enabled=false 时一行都不写，返回 PLANNED + dryRun")
    void dryRunWritesNothing() {
        S1OutsourceCallVO vo = service.dispatch(request(), claims);

        assertEquals(S1OutsourceCallService.STAGE_DRY_RUN, vo.getStage());
        assertEquals("PLANNED", vo.getStatus());
        assertTrue(vo.getDryRun());
        assertFalse(vo.getExecuted());
        assertEquals(0, mapper.insertCalls);
        assertTrue(vo.getAccepted());
    }

    @Test
    @DisplayName("dry_run 也照常计算费用与派工单号：只读演练要能看到会写成什么")
    void dryRunStillComputesCostAndDispatchId() {
        S1OutsourceCallVO vo = service.dispatch(request(), claims);

        // 33.33 × 4 × 2.5 = 333.30
        assertEquals(new BigDecimal("333.30"), vo.getEstimatedCost());
        assertNotNull(vo.getDispatchId());
        assertTrue(vo.getDispatchId().startsWith("OSD-"));
        assertEquals(40, vo.getDispatchId().length());
    }

    @Test
    @DisplayName("同一执行的同一范围重复计算，派工单号稳定不变")
    void dispatchIdIsDeterministic() {
        String first = service.dispatch(request(), claims).getDispatchId();
        String second = service.dispatch(request(), claims).getDispatchId();
        assertEquals(first, second);
    }

    @Test
    @DisplayName("换一次执行（不同 executionId）就换一个派工单号")
    void dispatchIdDependsOnExecution() {
        String first = service.dispatch(request(), claims).getDispatchId();
        S1ExecGrantClaims other = new S1ExecGrantClaims("EXE-2", S1OutsourceCallService.ACTION_CODE, "WH-01",
                Collections.singletonList("C01"), Arrays.asList("E1", "E2"),
                "hash", "JTI-2", 0L, Long.MAX_VALUE);
        assertFalse(first.equals(service.dispatch(request(), other).getDispatchId()));
    }

    @Test
    @DisplayName("write-enabled=true 时插入 DISPATCHED，并把操作人写进 created_by")
    void writeEnabledInsertsDispatched() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));

        S1OutsourceCallVO vo = service.dispatch(request(), claims);

        assertEquals(1, mapper.insertCalls);
        assertEquals("DISPATCHED", mapper.rows.get(0).getStatus());
        assertEquals("SYSTEM_AUTO", mapper.rows.get(0).getCreatedBy());
        assertEquals(S1OutsourceCallService.STAGE_EXECUTED, vo.getStage());
        assertTrue(vo.getExecuted());
        assertFalse(vo.getDryRun());
    }

    @Test
    @DisplayName("无票据直接 403，不碰库")
    void missingClaimsIsForbidden() {
        assertThrows(S1AuthorizationException.class, () -> service.dispatch(request(), null));
        assertEquals(0, mapper.insertCalls);
    }

    @Test
    @DisplayName("票据动作码不是 OUTSOURCE_CALL 时拒绝")
    void wrongActionCodeIsForbidden() {
        S1ExecGrantClaims wrong = new S1ExecGrantClaims("EXE-1", "WAVE_DEFER", "WH-01",
                Collections.singletonList("C01"), Arrays.asList("E1", "E2"),
                "hash", "JTI-1", 0L, Long.MAX_VALUE);
        assertThrows(S1AuthorizationException.class, () -> service.dispatch(request(), wrong));
    }

    @Test
    @DisplayName("票据货主范围与请求不一致时拒绝")
    void cusCodeScopeMismatchIsForbidden() {
        S1ExecGrantClaims wrong = new S1ExecGrantClaims("EXE-1", S1OutsourceCallService.ACTION_CODE, "WH-01",
                Collections.singletonList("C02"), Arrays.asList("E1", "E2"),
                "hash", "JTI-1", 0L, Long.MAX_VALUE);
        assertThrows(S1AuthorizationException.class, () -> service.dispatch(request(), wrong));
    }

    @Test
    @DisplayName("票据实体范围与请求不一致时拒绝")
    void entityScopeMismatchIsForbidden() {
        S1ExecGrantClaims wrong = new S1ExecGrantClaims("EXE-1", S1OutsourceCallService.ACTION_CODE, "WH-01",
                Collections.singletonList("C01"), Collections.singletonList("E1"),
                "hash", "JTI-1", 0L, Long.MAX_VALUE);
        assertThrows(S1AuthorizationException.class, () -> service.dispatch(request(), wrong));
    }

    @Test
    @DisplayName("范围比较与顺序无关：票据与请求的实体顺序不同不算不一致")
    void scopeComparisonIgnoresOrder() {
        S1ExecGrantClaims reversed = new S1ExecGrantClaims("EXE-1", S1OutsourceCallService.ACTION_CODE, "WH-01",
                Collections.singletonList("C01"), Arrays.asList("E2", "E1"),
                "hash", "JTI-1", 0L, Long.MAX_VALUE);
        assertEquals("PLANNED", service.dispatch(request(), reversed).getStatus());
    }

    @Test
    @DisplayName("人数超过上限时拒绝：上限是为了挡住打错一位的 2000 人")
    void headcountOverLimitIsRejected() {
        S1OutsourceCallRequest request = request();
        request.setHeadcount(properties.getMaxHeadcount() + 1);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.dispatch(request, claims));
        assertTrue(e.getMessage().contains("超过上限"));
    }

    @Test
    @DisplayName("缺少 stepSeq 时幂等键算不出来，直接拒绝")
    void missingStepSeqIsRejected() {
        S1OutsourceCallRequest request = request();
        request.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, request::idempotencyStepSeq);
    }

    @Test
    @DisplayName("缺少原因时拒绝：派工必须可回放审计")
    void missingReasonIsRejected() {
        S1OutsourceCallRequest request = request();
        request.setReason("  ");
        assertThrows(IllegalArgumentException.class, () -> service.dispatch(request, claims));
    }

    @Test
    @DisplayName("撞唯一键 → 不可重试终态失败，错误码写进失败账本")
    void duplicateKeyMapsToTerminalFailure() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.failNextInsertWithDuplicate = true;
        S1OutsourceDispatchRow existing = new S1OutsourceDispatchRow();
        existing.setDispatchId("OSD-existing");
        existing.setStatus("DISPATCHED");
        mapper.existingByExecution = existing;

        S1TerminalFailureException e = assertThrows(S1TerminalFailureException.class,
                () -> service.dispatch(request(), claims));
        assertEquals("OUTSOURCE_ALREADY_DISPATCHED", e.getCode());
        assertTrue(e.getMessage().contains("OSD-existing"));
    }

    @Test
    @DisplayName("补偿：开关关闭时只回 PLANNED，不动状态")
    void compensateDryRunWritesNothing() {
        mapper.seed(row("OSD-1", "DISPATCHED"));
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");

        S1OutsourceCallVO vo = service.compensate(request, claims);

        assertEquals("PLANNED", vo.getStatus());
        assertTrue(vo.getDryRun());
        assertEquals(0, mapper.cancelCalls);
        assertEquals("DISPATCHED", mapper.rows.get(0).getStatus());
    }

    @Test
    @DisplayName("补偿：单据不存在 → NOT_FOUND 终态失败（重试一万次也不会有）")
    void compensateMissingDispatchIsTerminal() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-missing");

        S1TerminalFailureException e = assertThrows(S1TerminalFailureException.class,
                () -> service.compensate(request, claims));
        assertEquals("OUTSOURCE_DISPATCH_NOT_FOUND", e.getCode());
    }

    @Test
    @DisplayName("补偿：仓库不符时拒绝，不去撤销别人的单")
    void compensateWarehouseMismatchIsForbidden() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.seed(row("OSD-1", "DISPATCHED"));
        mapper.rows.get(0).setWarehouseCode("WH-09");
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");

        assertThrows(S1AuthorizationException.class, () -> service.compensate(request, claims));
        assertEquals(0, mapper.cancelCalls);
    }

    @Test
    @DisplayName("补偿成功：状态置 CANCELLED，并把正向幂等记录置 COMPENSATED")
    void compensateCancelsAndMarksForward() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.seed(row("OSD-1", "DISPATCHED"));
        when(gate.markCompensated(anyString())).thenReturn(true);
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");

        S1OutsourceCallVO vo = service.compensate(request, claims);

        assertEquals("CANCELLED", vo.getStatus());
        assertTrue(vo.getExecuted());
        assertEquals("CANCELLED", mapper.rows.get(0).getStatus());
        String expectedKey = S1IdempotencyKeys.forwardKey(claims.getExecutionId(), 1);
        verify(gate).markCompensated(expectedKey);
    }

    @Test
    @DisplayName("补偿：已经撤销过 → 幂等成功（executed=false），不当失败")
    void compensateOnAlreadyCancelledIsIdempotent() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.seed(row("OSD-1", "CANCELLED"));
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");

        S1OutsourceCallVO vo = service.compensate(request, claims);

        assertEquals("CANCELLED", vo.getStatus());
        assertFalse(vo.getExecuted());
        assertEquals(1, mapper.cancelCalls);
    }

    @Test
    @DisplayName("补偿：状态既不是 DISPATCHED 也不是 CANCELLED → NOT_CANCELLABLE")
    void compensateOnForeignStatusIsTerminal() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.seed(row("OSD-1", "SETTLED"));
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");

        S1TerminalFailureException e = assertThrows(S1TerminalFailureException.class,
                () -> service.compensate(request, claims));
        assertEquals("OUTSOURCE_DISPATCH_NOT_CANCELLABLE", e.getCode());
    }

    @Test
    @DisplayName("补偿：缺少 stepSeq 时跳过正向回写，但撤销本身仍然成功")
    void compensateWithoutStepSeqSkipsForwardMark() {
        properties.setWriteEnabled(true);
        properties.setEnabledActions(Collections.singletonList(S1OutsourceCallService.ACTION_CODE));
        mapper.seed(row("OSD-1", "DISPATCHED"));
        S1OutsourceCompensateRequest request = compensateRequest();
        request.setDispatchId("OSD-1");
        request.setStepSeq(null);

        S1OutsourceCallVO vo = service.compensate(request, claims);

        assertTrue(vo.getExecuted());
        verify(gate, never()).markCompensated(anyString());
    }

    @Test
    @DisplayName("幂等范围不含 reason 与 stepSeq：改叙述不改指纹，改步号也不改")
    void idempotencyScopeExcludesNarrativeAndStep() {
        S1OutsourceCallRequest first = request();
        S1OutsourceCallRequest second = request();
        second.setReason("完全不同的说法");
        second.setStepSeq(9);

        Map<String, Object> a = S1OutsourceCallService.scopeOf(first);
        Map<String, Object> b = S1OutsourceCallService.scopeOf(second);

        assertEquals(a, b);
        assertFalse(a.containsKey("reason"));
        assertFalse(a.containsKey("stepSeq"));
        assertSame(a.get("warehouse"), "WH-01");
    }

    @Test
    @DisplayName("幂等范围能区分真正不同的请求：改人数就不是同一笔")
    void idempotencyScopeDistinguishesHeadcount() {
        S1OutsourceCallRequest other = request();
        other.setHeadcount(5);

        assertFalse(S1OutsourceCallService.scopeOf(request())
                .equals(S1OutsourceCallService.scopeOf(other)));
    }

    private static S1OutsourceDispatchRow row(String dispatchId, String status) {
        S1OutsourceDispatchRow row = new S1OutsourceDispatchRow();
        row.setDispatchId(dispatchId);
        row.setExecutionId("EXE-1");
        row.setWarehouseCode("WH-01");
        row.setWaveId("WAVE-1");
        row.setHeadcount(4);
        row.setDurationHours(new BigDecimal("2.5"));
        row.setUnitPrice(new BigDecimal("33.33"));
        row.setEstimatedCost(new BigDecimal("333.30"));
        row.setStatus(status);
        row.setCreatedBy("SYSTEM_AUTO");
        return row;
    }

    /**
     * 内存版 Mapper：把「撞唯一键」与「状态条件更新影响 0 行」这两件真库才会发生的事
     * 做成可控开关，这样补偿三条分支不必连库也能覆盖。
     */
    private static final class FakeDispatchMapper implements S1OutsourceDispatchMapper {

        private final List<S1OutsourceDispatchRow> rows = new ArrayList<>();

        private final Map<String, S1OutsourceDispatchRow> byId = new LinkedHashMap<>();

        private int insertCalls;

        private int cancelCalls;

        private boolean failNextInsertWithDuplicate;

        private S1OutsourceDispatchRow existingByExecution;

        @Override
        public int insert(S1OutsourceDispatchRow row) {
            insertCalls++;
            if (failNextInsertWithDuplicate) {
                failNextInsertWithDuplicate = false;
                throw new DuplicateKeyException("Duplicate entry for uk_outsource_exec");
            }
            rows.add(row);
            byId.put(row.getDispatchId(), row);
            return 1;
        }

        void seed(S1OutsourceDispatchRow row) {
            rows.add(row);
            byId.put(row.getDispatchId(), row);
        }

        @Override
        public S1OutsourceDispatchRow selectByDispatchId(String dispatchId) {
            return byId.get(dispatchId);
        }

        @Override
        public S1OutsourceDispatchRow selectByExecutionId(String executionId) {
            return existingByExecution;
        }

        @Override
        public int cancel(String dispatchId) {
            cancelCalls++;
            S1OutsourceDispatchRow row = byId.get(dispatchId);
            if (row == null || !"DISPATCHED".equals(row.getStatus())) {
                return 0;
            }
            row.setStatus("CANCELLED");
            return 1;
        }
    }
}
