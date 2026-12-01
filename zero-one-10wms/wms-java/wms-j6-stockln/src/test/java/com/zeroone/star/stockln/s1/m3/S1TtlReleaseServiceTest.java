package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerCounter;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TTL_RELEASE 的单元测试：只锁服务自己的决定，不连库。
 *
 * <p>账本的不变量（{@code reserved_high_qty >= release_qty}）在 {@code S1LedgerService}
 * 里，本类只验证「违规被翻译成终结性失败」这一步，账本侧由既有 {@code S1LedgerServiceTest}
 * 与真库用例覆盖。</p>
 */
class S1TtlReleaseServiceTest {

    private S1LedgerService ledgerService;
    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        claims = claims(S1TtlReleaseService.ACTION_CODE, "W01", Collections.singletonList("C001"));
    }

    @Test
    @DisplayName("dry-run 只拼命令，不写账本")
    void dryRunDoesNotPost() {
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, false);

        S1TtlReleaseVO vo = service.release(request(), claims);

        assertFalse(vo.isExecuted());
        assertTrue(vo.isDryRun());
        assertEquals("M3_DRY_RUN_NO_WRITE", vo.getStage());
        assertEquals("40", vo.getReleasedQty());
        assertEquals("exec-1:3", vo.getIdempotencyKey());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("放行后按 RESERVE_RELEASE + RESERVED_HIGH 记账，键与单位原样")
    void executedPostsReserveRelease() {
        S1LedgerService service = ledgerServiceReturning(9L, false);
        S1TtlReleaseService ttl = new S1TtlReleaseService(service, true);

        S1TtlReleaseVO vo = ttl.release(request(), claims);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(service, times(1)).post(captor.capture());
        S1LedgerCommand command = captor.getValue();
        assertEquals(S1LedgerOp.RESERVE_RELEASE, command.getOp());
        assertEquals(S1LedgerCounter.RESERVED_HIGH, command.getCounter());
        assertEquals(new BigDecimal("40"), command.getQty());
        assertEquals("EA", command.getBaseUnit());
        assertEquals("exec-1", command.getExecutionId());
        assertEquals("TTL_RELEASE:exec-1:3", command.getBizIdemKey());
        assertEquals("TTL_RELEASE", command.getOperatorId());

        S1LotKey key = command.getKey();
        assertEquals("W01", key.getWarehouseCode());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, key.getStorageBucket());
        assertEquals("A-01-01", key.getLocationCode());
        assertEquals("PLT-1", key.getPalletId());
        assertEquals("C001", key.getCusCode());
        assertEquals("G-1", key.getGoodsId());
        assertEquals("B-2026", key.getGoodsBatch());
        assertEquals("2026-01-01", key.getProData());

        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
        assertEquals(9L, vo.getLedgerId());
        assertEquals("M3_EXECUTED", vo.getStage());
    }

    @Test
    @DisplayName("重放不改变结果形状，但会标出来")
    void replayedIsFlagged() {
        S1LedgerService ledger = ledgerServiceReturning(11L, true);
        S1TtlReleaseVO vo = new S1TtlReleaseService(ledger, true).release(request(), claims);

        assertTrue(vo.isReplayed());
        assertTrue(vo.isExecuted());
        assertEquals(11L, vo.getLedgerId());
    }

    @Test
    @DisplayName("空托盘/空批次按空串入键，而不是 null")
    void blankOptionalPartsBecomeEmptyStrings() {
        S1LedgerService ledger = ledgerServiceReturning(1L, false);
        S1TtlReleaseRequest request = request();
        request.setPalletId(null);
        request.setGoodsBatch("  ");
        request.setProData(null);

        new S1TtlReleaseService(ledger, true).release(request, claims);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledger).post(captor.capture());
        S1LotKey key = captor.getValue().getKey();
        assertEquals("", key.getPalletId());
        assertEquals("", key.getGoodsBatch());
        assertEquals("", key.getProData());
    }

    @Test
    @DisplayName("没有票据一律拒绝")
    void nullClaimsForbidden() {
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);
        assertThrows(S1AuthorizationException.class, () -> service.release(request(), null));
    }

    @Test
    @DisplayName("票据动作码不一致拒绝")
    void actionMismatchForbidden() {
        claims = claims("CHECK_BATCH", "W01", Collections.singletonList("C001"));
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);
        assertThrows(S1AuthorizationException.class, () -> service.release(request(), claims));
    }

    @Test
    @DisplayName("仓库超出票据范围拒绝")
    void warehouseMismatchForbidden() {
        claims = claims(S1TtlReleaseService.ACTION_CODE, "W02", Collections.singletonList("C001"));
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);
        assertThrows(S1AuthorizationException.class, () -> service.release(request(), claims));
    }

    @Test
    @DisplayName("货主超出票据范围拒绝")
    void cusCodeOutsideClaimsForbidden() {
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);
        S1TtlReleaseRequest request = request();
        request.setCusCode("C999");
        assertThrows(S1AuthorizationException.class, () -> service.release(request, claims));
    }

    @Test
    @DisplayName("票据不带货主范围时不做货主过滤")
    void emptyCusCodesSkipsCustomerFilter() {
        claims = claims(S1TtlReleaseService.ACTION_CODE, "W01", Collections.<String>emptyList());
        S1LedgerService ledger = ledgerServiceReturning(2L, false);
        S1TtlReleaseRequest request = request();
        request.setCusCode("C999");

        new S1TtlReleaseService(ledger, true).release(request, claims);

        verify(ledger, times(1)).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("缺字段逐项拒绝，且不触达账本")
    void missingFieldsRejected() {
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);

        S1TtlReleaseRequest noWarehouse = request();
        noWarehouse.setWarehouse("  ");
        assertThrows(IllegalArgumentException.class, () -> service.release(noWarehouse, claims));

        S1TtlReleaseRequest noExecution = request();
        noExecution.setExecutionId(null);
        assertThrows(IllegalArgumentException.class, () -> service.release(noExecution, claims));

        S1TtlReleaseRequest noStep = request();
        noStep.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, () -> service.release(noStep, claims));

        S1TtlReleaseRequest noUnit = request();
        noUnit.setBaseUnit("");
        assertThrows(IllegalArgumentException.class, () -> service.release(noUnit, claims));

        S1TtlReleaseRequest zeroQty = request();
        zeroQty.setQty(BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class, () -> service.release(zeroQty, claims));

        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("释放超过预留是终结性失败，不是可重试错误")
    void exceedsReservedBecomesTerminal() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException("reserved_high_qty 不能为负：-5"));
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);

        S1TerminalFailureException error = assertThrows(S1TerminalFailureException.class,
                () -> service.release(request(), claims));
        assertEquals("TTL_RELEASE_EXCEEDS_RESERVED", error.getCode());
        assertTrue(error.getMessage().contains("reserved_high_qty"));
    }

    @Test
    @DisplayName("别的账本违规原样上抛，不吞成 409")
    void otherViolationPropagates() {
        S1LedgerViolationException original = new S1LedgerViolationException("physical_qty 不能为负：-1");
        when(ledgerService.post(any(S1LedgerCommand.class))).thenThrow(original);
        S1TtlReleaseService service = new S1TtlReleaseService(ledgerService, true);

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> service.release(request(), claims));
        assertSame(original, thrown);
    }

    @Test
    @DisplayName("业务幂等键只由执行号与步骤决定")
    void bizKeyIsStable() {
        assertEquals("TTL_RELEASE:exec-1:3", S1TtlReleaseService.bizKey("exec-1", 3));
    }

    private S1LedgerService ledgerServiceReturning(long ledgerId, boolean replayed) {
        S1LedgerResult result = replayed
                ? S1LedgerResult.replayed(ledgerId, "exec-1:3")
                : S1LedgerResult.posted(ledgerId, "exec-1:3");
        S1LedgerService service = mock(S1LedgerService.class);
        when(service.post(any(S1LedgerCommand.class))).thenReturn(result);
        return service;
    }

    private S1ExecGrantClaims claims(String actionCode, String warehouse, java.util.List<String> cusCodes) {
        return new S1ExecGrantClaims("exec-1", actionCode, warehouse, cusCodes,
                Collections.singletonList("exec-1"), "hash-1", "jti-1", 1700000000L, 1700000006L);
    }

    private S1TtlReleaseRequest request() {
        S1TtlReleaseRequest request = new S1TtlReleaseRequest();
        request.setWarehouse("W01");
        request.setExecutionId("exec-1");
        request.setStepSeq(3);
        request.setLocationCode("A-01-01");
        request.setPalletId("PLT-1");
        request.setCusCode("C001");
        request.setGoodsId("G-1");
        request.setGoodsBatch("B-2026");
        request.setProData("2026-01-01");
        request.setQty(new BigDecimal("40"));
        request.setBaseUnit("EA");
        request.setReason("有效期到期");
        return request;
    }
}
