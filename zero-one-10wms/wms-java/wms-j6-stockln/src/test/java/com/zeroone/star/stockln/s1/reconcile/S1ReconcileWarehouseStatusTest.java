package com.zeroone.star.stockln.s1.reconcile;

import com.zeroone.star.project.s1.ledger.S1ReconcileStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：仓库对账状态只读查询（{@code GET /stock/s1/reconcile/status}）的单元测试
 * </p>
 *
 * <p>
 * 这里只验证「装配与派生字段」：把 mapper 的行原样透出、并按
 * {@link S1ReconcileStatus#isFrozen} 标出冻结。真正的分组 SQL 由
 * {@code S1ReconcileMySqlIT} 之外的真库途径覆盖——本类不连库。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1ReconcileWarehouseStatusTest {

    private S1ReconcileMapper mapper;
    private S1ReconcileService service;

    @BeforeEach
    void setUp() {
        mapper = mock(S1ReconcileMapper.class);
        service = new S1ReconcileService();
        ReflectionTestUtils.setField(service, "reconcileMapper", mapper);
        ReflectionTestUtils.setField(service, "reconcileProperties", new S1ReconcileProperties());
    }

    private static S1ReconcileWarehouseStatus row(String warehouse, String status, int rows, String updatedAt) {
        S1ReconcileWarehouseStatus row = new S1ReconcileWarehouseStatus();
        row.setWarehouseCode(warehouse);
        row.setReconcileStatus(status);
        row.setBalanceRows(rows);
        row.setLastUpdatedAt(updatedAt);
        return row;
    }

    @Test
    @DisplayName("driftFrozenRowsAreMarkedFrozen")
    void driftFrozenRowsAreMarkedFrozen() {
        when(mapper.selectWarehouseStatus()).thenReturn(Collections.singletonList(
                row("W01", S1ReconcileStatus.DRIFT_FROZEN, 7, "2026-12-02 08:00:00")));

        List<S1ReconcileWarehouseStatus> result = service.warehouseStatus();

        assertEquals(1, result.size());
        assertTrue(result.get(0).isFrozen());
        assertEquals(7, result.get(0).getBalanceRows());
        assertEquals("2026-12-02 08:00:00", result.get(0).getLastUpdatedAt());
        verify(mapper).selectWarehouseStatus();
    }

    @Test
    @DisplayName("normalAndUnfreezingRowsAreNotMarkedFrozen")
    void normalAndUnfreezingRowsAreNotMarkedFrozen() {
        List<S1ReconcileWarehouseStatus> rows = new ArrayList<>();
        rows.add(row("W01", S1ReconcileStatus.OK, 3, null));
        rows.add(row("W01", S1ReconcileStatus.UNFREEZE_PENDING, 1, null));
        rows.add(row("W01", S1ReconcileStatus.UNFREEZE_VERIFYING, 2, null));
        when(mapper.selectWarehouseStatus()).thenReturn(rows);

        List<S1ReconcileWarehouseStatus> result = service.warehouseStatus();

        assertEquals(3, result.size());
        for (S1ReconcileWarehouseStatus item : result) {
            assertFalse(item.isFrozen(), "只有 DRIFT_FROZEN 拒绝记账，解冻中间态不应被标成冻结");
        }
    }

    @Test
    @DisplayName("nullListAndNullElementAreTolerated")
    void nullListAndNullElementAreTolerated() {
        when(mapper.selectWarehouseStatus()).thenReturn(null);
        assertTrue(service.warehouseStatus().isEmpty());

        when(mapper.selectWarehouseStatus()).thenReturn(Arrays.asList(
                row("W01", S1ReconcileStatus.OK, 1, null), null));
        List<S1ReconcileWarehouseStatus> result = service.warehouseStatus();
        assertEquals(1, result.size());
        assertFalse(result.get(0).isFrozen());
    }

    @Test
    @DisplayName("unknownStatusIsNotFrozen")
    void unknownStatusIsNotFrozen() {
        when(mapper.selectWarehouseStatus()).thenReturn(Collections.singletonList(
                row("W02", null, 0, null)));

        List<S1ReconcileWarehouseStatus> result = service.warehouseStatus();

        assertEquals(1, result.size());
        assertFalse(result.get(0).isFrozen());
    }
}
