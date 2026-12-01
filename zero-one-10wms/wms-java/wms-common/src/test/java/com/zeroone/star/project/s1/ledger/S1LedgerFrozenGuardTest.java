package com.zeroone.star.project.s1.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：冻结行（DRIFT_FROZEN）拒绝记账的守门测试
 * </p>
 *
 * <p>
 * M2 冻结清单 §6.1「数量 0 容忍」：对账一旦发现偏移就冻结该余额行，
 * 账本必须同时停止写入——否则冻结形同虚设，人工处置完的差异会被新的记账再次冲掉。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("S1 账本 · 冻结行 fail-closed")
class S1LedgerFrozenGuardTest {

    private S1LedgerMapper mapper;
    private S1LedgerProperties properties;
    private S1LedgerService service;

    @BeforeEach
    void setUp() {
        mapper = mock(S1LedgerMapper.class);
        properties = new S1LedgerProperties();
        properties.setEnabled(true);
        service = new S1LedgerService(mapper, properties);
    }

    private S1LedgerCommand command(S1LedgerOp op) {
        return S1LedgerCommand.builder()
                .op(op)
                .key(S1LotKey.builder()
                        .warehouseCode("W01")
                        .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                        .locationCode("KW-A-01")
                        .palletId("PALLET-1")
                        .cusCode("1250")
                        .goodsId("RL001")
                        .goodsBatch("B1")
                        .proData("2026-12-01")
                        .build())
                .qty(new BigDecimal("10"))
                .baseUnit("KG")
                .bizIdemKey("FROZEN-GUARD-" + op.name())
                .build();
    }

    private S1LotBalanceRow frozenRow() {
        S1LotBalanceRow row = S1LotBalanceRow.zeroOf(command(S1LedgerOp.PUTAWAY).getKey(), "KG");
        row.setReconcileStatus(S1ReconcileStatus.DRIFT_FROZEN);
        row.setVersion(3L);
        row.setPhysicalQty(new BigDecimal("10"));
        return row;
    }

    /**
     * 流水主键由数据库自增生成，单测里补一个假的主键回去。
     */
    private void stubLedgerInsert(final long ledgerId) {
        doAnswer(invocation -> {
            S1LedgerRecord record = invocation.getArgument(0);
            record.setLedgerId(ledgerId);
            return 1;
        }).when(mapper).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("冻结行上记账被拒绝，且不写余额也不写流水")
    void frozenRowRejectsPosting() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(frozenRow());
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(command(S1LedgerOp.PUTAWAY)));

        assertTrue(ex.getMessage().contains("DRIFT_FROZEN"), ex.getMessage());
        assertTrue(ex.getMessage().contains("人工处置"), ex.getMessage());
        verify(mapper, never()).insertBalance(any(S1LotBalanceRow.class));
        verify(mapper, never()).updateByVersion(any(S1LotBalanceRow.class), anyLong());
        verify(mapper, never()).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("冻结行上其它写操作同样被拒绝（ALLOCATE / TRANSFER_OUT / DEDUCT / RESERVE_HIGH / LOCK）")
    void frozenRowRejectsEveryWriteOp() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(frozenRow());
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);

        for (S1LedgerOp op : new S1LedgerOp[]{S1LedgerOp.ALLOCATE, S1LedgerOp.TRANSFER_OUT,
                S1LedgerOp.DEDUCT, S1LedgerOp.RESERVE_HIGH, S1LedgerOp.LOCK}) {
            assertThrows(S1LedgerViolationException.class, () -> service.post(command(op)),
                    "冻结行必须拒绝 " + op);
        }
        verify(mapper, never()).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("人工确认后的对冲流水 RECONCILE_FIX 可以写冻结行（处置出口）")
    void reconcileFixMayWriteFrozenRow() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(frozenRow());
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), anyLong())).thenReturn(1);
        stubLedgerInsert(77L);

        S1LedgerCommand fix = S1LedgerCommand.builder()
                .op(S1LedgerOp.RECONCILE_FIX)
                .key(command(S1LedgerOp.PUTAWAY).getKey())
                .qty(new BigDecimal("3"))
                .baseUnit("KG")
                .counter(S1LedgerCounter.PHYSICAL)
                .bizIdemKey("RECONCILE-FIX-1")
                .build();

        S1LedgerResult result = service.post(fix);

        assertFalse(result.isReplayed());
        verify(mapper).updateByVersion(any(S1LotBalanceRow.class), anyLong());
    }

    @Test
    @DisplayName("解冻中间态（UNFREEZE_PENDING / UNFREEZE_VERIFYING）不挡记账")
    void unfreezingStatesStillAllowPosting() {
        S1LotBalanceRow row = frozenRow();
        row.setReconcileStatus(S1ReconcileStatus.UNFREEZE_PENDING);
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(row);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), anyLong())).thenReturn(1);
        when(mapper.insertLedger(any(S1LedgerRecord.class))).thenAnswer(invocation -> {
            S1LedgerRecord record = invocation.getArgument(0);
            record.setLedgerId(88L);
            return 1;
        });

        service.post(command(S1LedgerOp.PUTAWAY));

        verify(mapper).updateByVersion(any(S1LotBalanceRow.class), anyLong());
    }

    @Test
    @DisplayName("正常行（OK）记账不受影响")
    void normalRowIsNotBlocked() {
        S1LotBalanceRow row = frozenRow();
        row.setReconcileStatus(S1ReconcileStatus.OK);
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(row);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), anyLong())).thenReturn(1);
        when(mapper.insertLedger(any(S1LedgerRecord.class))).thenAnswer(invocation -> {
            S1LedgerRecord record = invocation.getArgument(0);
            record.setLedgerId(88L);
            return 1;
        });

        service.post(command(S1LedgerOp.PUTAWAY));

        verify(mapper).updateByVersion(any(S1LotBalanceRow.class), anyLong());
    }

    @Test
    @DisplayName("新建行不受冻结守卫影响（没有行就没有冻结态）")
    void newRowIsNotBlocked() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(null);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.insertBalance(any(S1LotBalanceRow.class))).thenReturn(1);
        when(mapper.insertLedger(any(S1LedgerRecord.class))).thenAnswer(invocation -> {
            S1LedgerRecord record = invocation.getArgument(0);
            record.setLedgerId(88L);
            return 1;
        });

        service.post(command(S1LedgerOp.PUTAWAY));

        verify(mapper).insertBalance(any(S1LotBalanceRow.class));
    }
}
