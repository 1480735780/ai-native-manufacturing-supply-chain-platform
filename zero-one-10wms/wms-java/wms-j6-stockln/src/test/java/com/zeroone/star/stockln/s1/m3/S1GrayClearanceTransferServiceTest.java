package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S1GrayClearanceTransferServiceTest {

    private S1LedgerService ledger;
    private List<S1LedgerCommand> posted;

    @BeforeEach
    void setUp() {
        ledger = mock(S1LedgerService.class);
        posted = new ArrayList<>();
        try {
            when(ledger.post(any(S1LedgerCommand.class))).thenAnswer(invocation -> {
                S1LedgerCommand cmd = invocation.getArgument(0);
                posted.add(cmd);
                return S1LedgerResult.posted(1L + posted.size(), cmd.getBizIdemKey());
            });
        } catch (S1LedgerDisabledException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private S1ExecGrantClaims claims(String action, String warehouse, List<String> cusCodes) {
        return new S1ExecGrantClaims("EXEC-1", action, warehouse, cusCodes,
                Collections.singletonList("EXEC-1"), "scope-hash", "jti-1",
                Instant.now().getEpochSecond(), Instant.now().getEpochSecond() + 60);
    }

    private S1GrayClearanceTransferRequest request() {
        S1GrayClearanceTransferRequest request = new S1GrayClearanceTransferRequest();
        request.setWarehouse("W01");
        request.setExecutionId("EXEC-1");
        request.setStepSeq(1);
        request.setFromLocationCode("GRAY-01");
        request.setToLocationCode("CLEAR-09");
        request.setPalletId("PLT-1");
        request.setCusCode("C001");
        request.setGoodsId("G001");
        request.setGoodsBatch("B001");
        request.setProData("");
        request.setQty(new BigDecimal("12"));
        request.setBaseUnit("EA");
        request.setReason("灰区超期转清货");
        return request;
    }

    private S1ExecGrantClaims goodClaims() {
        return claims(S1GrayClearanceTransferService.ACTION_CODE, "W01", Arrays.asList("C001", "C002"));
    }

    @Test
    void dryRunWritesNothing() {
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, false);
        S1GrayClearanceTransferVO vo = service.transfer(request(), goodClaims());

        assertTrue(vo.isDryRun());
        assertFalse(vo.isExecuted());
        assertEquals(0, BigDecimal.ZERO.compareTo(vo.getMovedQty()));
        verify(ledger, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    void executedPostsOutThenInOnTheRightLocations() throws Exception {
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);
        S1GrayClearanceTransferVO vo = service.transfer(request(), goodClaims());

        assertEquals(2, posted.size());
        S1LedgerCommand out = posted.get(0);
        S1LedgerCommand in = posted.get(1);
        assertEquals(S1LedgerOp.LOCATION_MOVE_OUT, out.getOp());
        assertEquals(S1LedgerOp.LOCATION_MOVE_IN, in.getOp());
        assertEquals("GRAY-01", out.getKey().getLocationCode());
        assertEquals("CLEAR-09", in.getKey().getLocationCode());
        assertEquals("GRAY_CLEARANCE_TRANSFER:EXEC-1:1:out", out.getBizIdemKey());
        assertEquals("GRAY_CLEARANCE_TRANSFER:EXEC-1:1:in", in.getBizIdemKey());
        assertEquals(0, new BigDecimal("12").compareTo(out.getQty()));
        assertEquals("EA", out.getBaseUnit());
        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
    }

    @Test
    void sameLocationIsRejected() {
        S1GrayClearanceTransferRequest request = request();
        request.setToLocationCode("GRAY-01");
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.transfer(request, goodClaims()));
        assertTrue(error.getMessage().contains(S1GrayClearanceTransferService.CODE_SAME_LOCATION));
        verify(ledger, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    void missingFieldIsRejected() {
        S1GrayClearanceTransferRequest request = request();
        request.setCusCode("  ");
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.transfer(request, goodClaims()));
        assertTrue(error.getMessage().contains("货主"));
    }

    @Test
    void nonPositiveQtyIsRejected() {
        S1GrayClearanceTransferRequest request = request();
        request.setQty(BigDecimal.ZERO);
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        assertThrows(IllegalArgumentException.class, () -> service.transfer(request, goodClaims()));
    }

    @Test
    void missingClaimsIsForbidden() {
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);
        assertThrows(S1AuthorizationException.class, () -> service.transfer(request(), null));
    }

    @Test
    void claimsScopeMismatchesAreForbidden() {
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        assertThrows(S1AuthorizationException.class,
                () -> service.transfer(request(), claims("TTL_RELEASE", "W01", Arrays.asList("C001"))));
        assertThrows(S1AuthorizationException.class,
                () -> service.transfer(request(), claims(S1GrayClearanceTransferService.ACTION_CODE, "W02", Arrays.asList("C001"))));
        assertThrows(S1AuthorizationException.class,
                () -> service.transfer(request(), claims(S1GrayClearanceTransferService.ACTION_CODE, "W01", Arrays.asList("C999"))));
    }

    @Test
    void emptyCusScopeDoesNotFilter() throws Exception {
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);
        service.transfer(request(), claims(S1GrayClearanceTransferService.ACTION_CODE, "W01", Collections.emptyList()));
        assertEquals(2, posted.size());
    }

    @Test
    void physicalShortageBecomesTerminalFailure() throws Exception {
        when(ledger.post(any(S1LedgerCommand.class))).thenAnswer(invocation -> {
            posted.add(invocation.getArgument(0));
            throw new S1LedgerViolationException("physical_qty 不能为负：GRAY-01");
        });
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        S1TerminalFailureException error = assertThrows(S1TerminalFailureException.class,
                () -> service.transfer(request(), goodClaims()));
        assertEquals(S1GrayClearanceTransferService.CODE_EXCEEDS_PHYSICAL, error.getCode());
    }

    @Test
    void otherViolationIsRethrown() throws Exception {
        when(ledger.post(any(S1LedgerCommand.class))).thenAnswer(invocation -> {
            posted.add(invocation.getArgument(0));
            throw new S1LedgerViolationException("单位不一致：EA vs KG");
        });
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);

        S1LedgerViolationException error = assertThrows(S1LedgerViolationException.class,
                () -> service.transfer(request(), goodClaims()));
        assertTrue(error.getMessage().contains("单位不一致"));
    }

    @Test
    void replayedOnlyWhenBothPostingsReplay() throws Exception {
        when(ledger.post(any(S1LedgerCommand.class))).thenAnswer(invocation -> {
            S1LedgerCommand cmd = invocation.getArgument(0);
            posted.add(cmd);
            return S1LedgerResult.replayed(7L, cmd.getBizIdemKey());
        });
        S1GrayClearanceTransferService service = new S1GrayClearanceTransferService(ledger, true);
        assertTrue(service.transfer(request(), goodClaims()).isReplayed());
    }

    @Test
    void requestRequiresStepSeq() {
        S1GrayClearanceTransferRequest request = request();
        request.setStepSeq(null);
        assertThrows(IllegalArgumentException.class, request::idempotencyStepSeq);
    }

    @Test
    void idempotencyScopeExcludesReason() {
        S1GrayClearanceTransferRequest request = request();
        assertTrue(request.idempotencyScope().containsKey("fromLocationCode"));
        assertFalse(request.idempotencyScope().containsKey("reason"));
        verify(ledger, times(0)).post(any(S1LedgerCommand.class));
    }
}
