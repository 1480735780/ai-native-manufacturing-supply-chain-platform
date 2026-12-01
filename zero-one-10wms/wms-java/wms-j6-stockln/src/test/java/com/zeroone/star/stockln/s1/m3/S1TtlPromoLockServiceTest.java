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
 * TTL_PROMO_LOCK 的单测：锁的是 {@code locked_temp_qty}，不是 {@code reserved_high_qty}。
 * 这条断言就是为了防止「照抄 TTL_RELEASE 的 counter」这种最像样的事故。
 */
class S1TtlPromoLockServiceTest {

    private S1ExecGrantClaims claims;

    @BeforeEach
    void setUp() {
        claims = claims(S1TtlPromoLockService.ACTION_CODE, "W01", Collections.singletonList("C001"));
    }

    @Test
    @DisplayName("dry-run 只拼命令，不写账本")
    void dryRunDoesNotPost() {
        S1LedgerService ledger = mock(S1LedgerService.class);
        S1TtlPromoLockVO vo = new S1TtlPromoLockService(ledger, false).lock(request(), claims);

        assertFalse(vo.isExecuted());
        assertTrue(vo.isDryRun());
        assertEquals("M3_DRY_RUN_NO_WRITE", vo.getStage());
        assertEquals("30", vo.getLockedQty());
        assertEquals("exec-2:5", vo.getIdempotencyKey());
        verify(ledger, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("放行后按 LOCK + LOCKED_TEMP 记账")
    void executedPostsLock() {
        S1LedgerService ledger = posted(21L, false);
        S1TtlPromoLockVO vo = new S1TtlPromoLockService(ledger, true).lock(request(), claims);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledger, times(1)).post(captor.capture());
        S1LedgerCommand command = captor.getValue();
        assertEquals(S1LedgerOp.LOCK, command.getOp());
        assertEquals(S1LedgerCounter.LOCKED_TEMP, command.getCounter());
        assertEquals(new BigDecimal("30"), command.getQty());
        assertEquals("TTL_PROMO_LOCK:exec-2:5", command.getBizIdemKey());
        assertEquals("TTL_PROMO_LOCK", command.getOperatorId());

        S1LotKey key = command.getKey();
        assertEquals("W01", key.getWarehouseCode());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, key.getStorageBucket());
        assertEquals("B-02-03", key.getLocationCode());
        assertEquals("C001", key.getCusCode());
        assertEquals("G-2", key.getGoodsId());

        assertTrue(vo.isExecuted());
        assertEquals(21L, vo.getLedgerId());
        assertEquals("M3_EXECUTED", vo.getStage());
    }

    @Test
    @DisplayName("重放照样标出来")
    void replayedFlagged() {
        S1TtlPromoLockVO vo = new S1TtlPromoLockService(posted(22L, true), true).lock(request(), claims);
        assertTrue(vo.isReplayed());
        assertTrue(vo.isExecuted());
        assertEquals(22L, vo.getLedgerId());
    }

    @Test
    @DisplayName("没有票据一律拒绝")
    void nullClaimsForbidden() {
        assertThrows(S1AuthorizationException.class,
                () -> new S1TtlPromoLockService(mock(S1LedgerService.class), true).lock(request(), null));
    }

    @Test
    @DisplayName("票据三处不匹配都拒绝")
    void claimsScopeEnforced() {
        S1TtlPromoLockService service = new S1TtlPromoLockService(mock(S1LedgerService.class), true);

        assertThrows(S1AuthorizationException.class,
                () -> service.lock(request(), claims("TTL_RELEASE", "W01", Collections.singletonList("C001"))));
        assertThrows(S1AuthorizationException.class,
                () -> service.lock(request(), claims(S1TtlPromoLockService.ACTION_CODE, "W09", Collections.singletonList("C001"))));
        assertThrows(S1AuthorizationException.class,
                () -> service.lock(request(), claims(S1TtlPromoLockService.ACTION_CODE, "W01", Collections.singletonList("C999"))));
    }

    @Test
    @DisplayName("票据不带货主范围时不做货主过滤")
    void emptyCusCodesSkipsFilter() {
        S1LedgerService ledger = posted(23L, false);
        S1TtlPromoLockService service = new S1TtlPromoLockService(ledger, true);
        service.lock(request(), claims(S1TtlPromoLockService.ACTION_CODE, "W01", Collections.<String>emptyList()));
        verify(ledger, times(1)).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("缺字段与非法数量逐项拒绝，且不触达账本")
    void invalidRequestsRejected() {
        S1LedgerService ledger = mock(S1LedgerService.class);
        S1TtlPromoLockService service = new S1TtlPromoLockService(ledger, true);

        S1TtlPromoLockRequest noWarehouse = request();
        noWarehouse.setWarehouse(" ");
        assertThrows(IllegalArgumentException.class, () -> service.lock(noWarehouse, claims));

        S1TtlPromoLockRequest noStep = request();
        noStep.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, () -> service.lock(noStep, claims));

        S1TtlPromoLockRequest noUnit = request();
        noUnit.setBaseUnit(null);
        assertThrows(IllegalArgumentException.class, () -> service.lock(noUnit, claims));

        S1TtlPromoLockRequest negative = request();
        negative.setQty(new BigDecimal("-1"));
        assertThrows(IllegalArgumentException.class, () -> service.lock(negative, claims));

        verify(ledger, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("可用量不足是终结性失败")
    void exceedsAvailableBecomesTerminal() {
        S1LedgerService ledger = mock(S1LedgerService.class);
        when(ledger.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException("available_unallocated_qty 不能为负：-3"));
        S1TerminalFailureException error = assertThrows(S1TerminalFailureException.class,
                () -> new S1TtlPromoLockService(ledger, true).lock(request(), claims));
        assertEquals(S1TtlPromoLockService.CODE_EXCEEDS_AVAILABLE, error.getCode());
    }

    @Test
    @DisplayName("别的账本违规原样上抛")
    void otherViolationPropagates() {
        S1LedgerService ledger = mock(S1LedgerService.class);
        S1LedgerViolationException original = new S1LedgerViolationException("physical_qty 不能为负：-1");
        when(ledger.post(any(S1LedgerCommand.class))).thenThrow(original);
        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> new S1TtlPromoLockService(ledger, true).lock(request(), claims));
        assertSame(original, thrown);
    }

    @Test
    @DisplayName("业务幂等键只由执行号与步骤决定")
    void bizKeyStable() {
        assertEquals("TTL_PROMO_LOCK:exec-2:5", S1TtlPromoLockService.bizKey("exec-2", 5));
    }

    private S1LedgerService posted(long ledgerId, boolean replayed) {
        S1LedgerService ledger = mock(S1LedgerService.class);
        when(ledger.post(any(S1LedgerCommand.class))).thenReturn(
                replayed ? S1LedgerResult.replayed(ledgerId, "exec-2:5")
                        : S1LedgerResult.posted(ledgerId, "exec-2:5"));
        return ledger;
    }

    private S1ExecGrantClaims claims(String actionCode, String warehouse, java.util.List<String> cusCodes) {
        return new S1ExecGrantClaims("exec-2", actionCode, warehouse, cusCodes,
                Collections.singletonList("exec-2"), "hash-2", "jti-2", 1700000000L, 1700000006L);
    }

    private S1TtlPromoLockRequest request() {
        S1TtlPromoLockRequest request = new S1TtlPromoLockRequest();
        request.setWarehouse("W01");
        request.setExecutionId("exec-2");
        request.setStepSeq(5);
        request.setLocationCode("B-02-03");
        request.setPalletId("PLT-2");
        request.setCusCode("C001");
        request.setGoodsId("G-2");
        request.setGoodsBatch("B-2027");
        request.setProData("2027-02-02");
        request.setQty(new BigDecimal("30"));
        request.setBaseUnit("EA");
        request.setReason("618 促销");
        return request;
    }
}
