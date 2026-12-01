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
 * TTL_RESTORE 的单元测试：只锁服务自己的决定。
 *
 * <p>重点在 {@code locked_temp_qty} 而不是 {@code reserved_high_qty}：
 * 两个字段语义相反，写错 counter 不会报错，只会让账本悄悄少算。</p>
 */
class S1TtlRestoreServiceTest {

    private S1LedgerService ledgerService;
    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        claims = new S1ExecGrantClaims("exec-1", S1TtlRestoreService.ACTION_CODE, "W01",
                Collections.singletonList("C001"), Collections.singletonList("exec-1"),
                "hash-1", "jti-1", 1700000000L, 1700000006L);
    }

    @Test
    @DisplayName("dry-run 只拼命令，不写账本")
    void dryRunDoesNotPost() {
        S1TtlRestoreVO vo = new S1TtlRestoreService(ledgerService, false).restore(request(), claims);

        assertFalse(vo.isExecuted());
        assertTrue(vo.isDryRun());
        assertEquals("M3_DRY_RUN_NO_WRITE", vo.getStage());
        assertEquals("40", vo.getReleasedQty());
        assertEquals("exec-1:4", vo.getIdempotencyKey());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("放行后按 TTL_RESTORE + LOCKED_TEMP 记账")
    void executedPostsTtlRestore() {
        S1LedgerService ledger = ledgerReturning(7L, false);
        S1TtlRestoreVO vo = new S1TtlRestoreService(ledger, true).restore(request(), claims);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledger, times(1)).post(captor.capture());
        S1LedgerCommand command = captor.getValue();
        assertEquals(S1LedgerOp.TTL_RESTORE, command.getOp());
        assertEquals(S1LedgerCounter.LOCKED_TEMP, command.getCounter());
        assertEquals("TTL_RESTORE:exec-1:4", command.getBizIdemKey());
        assertEquals(new BigDecimal("40"), command.getQty());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, command.getKey().getStorageBucket());
        assertEquals("A-01-01", command.getKey().getLocationCode());
        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
        assertEquals(7L, vo.getLedgerId());
    }

    @Test
    @DisplayName("重放会标出来，但形状不变")
    void replayedIsFlagged() {
        S1TtlRestoreVO vo = new S1TtlRestoreService(ledgerReturning(11L, true), true).restore(request(), claims);
        assertTrue(vo.isReplayed());
        assertTrue(vo.isExecuted());
        assertEquals(11L, vo.getLedgerId());
    }

    @Test
    @DisplayName("没有票据一律拒绝")
    void nullClaimsForbidden() {
        assertThrows(S1AuthorizationException.class,
                () -> new S1TtlRestoreService(ledgerService, true).restore(request(), null));
    }

    @Test
    @DisplayName("归还超过锁定量是终结性失败")
    void exceedsLockedBecomesTerminal() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException("locked_temp_qty 不能为负：-5"));
        S1TtlRestoreService service = new S1TtlRestoreService(ledgerService, true);

        S1TerminalFailureException error = assertThrows(S1TerminalFailureException.class,
                () -> service.restore(request(), claims));
        assertEquals(S1TtlRestoreService.CODE_EXCEEDS_LOCKED, error.getCode());
    }

    @Test
    @DisplayName("别的账本违规原样上抛")
    void otherViolationPropagates() {
        S1LedgerViolationException original = new S1LedgerViolationException("physical_qty 不能为负：-1");
        when(ledgerService.post(any(S1LedgerCommand.class))).thenThrow(original);

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> new S1TtlRestoreService(ledgerService, true).restore(request(), claims));
        assertSame(original, thrown);
    }

    @Test
    @DisplayName("缺字段与非法数量逐项拒绝")
    void missingFieldsRejected() {
        S1TtlRestoreService service = new S1TtlRestoreService(ledgerService, true);

        S1TtlRestoreRequest noUnit = request();
        noUnit.setBaseUnit(" ");
        assertThrows(IllegalArgumentException.class, () -> service.restore(noUnit, claims));

        S1TtlRestoreRequest noStep = request();
        noStep.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, () -> service.restore(noStep, claims));

        S1TtlRestoreRequest negative = request();
        negative.setQty(new BigDecimal("-1"));
        assertThrows(IllegalArgumentException.class, () -> service.restore(negative, claims));

        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("业务幂等键只由动作、执行号与步骤决定")
    void bizKeyIsStable() {
        assertEquals("TTL_RESTORE:exec-1:4", S1TtlRestoreService.bizKey("exec-1", 4));
    }

    private S1LedgerService ledgerReturning(long ledgerId, boolean replayed) {
        S1LedgerResult result = replayed
                ? S1LedgerResult.replayed(ledgerId, "exec-1:4")
                : S1LedgerResult.posted(ledgerId, "exec-1:4");
        S1LedgerService service = mock(S1LedgerService.class);
        when(service.post(any(S1LedgerCommand.class))).thenReturn(result);
        return service;
    }

    private S1TtlRestoreRequest request() {
        S1TtlRestoreRequest request = new S1TtlRestoreRequest();
        request.setWarehouse("W01");
        request.setExecutionId("exec-1");
        request.setStepSeq(4);
        request.setLocationCode("A-01-01");
        request.setPalletId("PLT-1");
        request.setCusCode("C001");
        request.setGoodsId("G-1");
        request.setGoodsBatch("B-2026");
        request.setProData("2026-01-01");
        request.setQty(new BigDecimal("40"));
        request.setBaseUnit("EA");
        request.setReason("促销结束");
        return request;
    }
}
