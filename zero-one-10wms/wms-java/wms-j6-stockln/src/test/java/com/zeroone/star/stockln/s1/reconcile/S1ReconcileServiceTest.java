package com.zeroone.star.stockln.s1.reconcile;

import com.zeroone.star.project.s1.ledger.S1ReconcileStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 三方对账服务的判定与冻结状态机测试
 * </p>
 *
 * <p>
 * 用 mock 的 Mapper 精确摆布两侧数字，验证三件事：
 * ① 数量对得上就不动账本；② 对不上就冻结该仓且绝不动数量；
 * ③ 解冻必须人工确认，且要连续两次对账正常才放行。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("S1 三方对账 · 判定与冻结状态机")
class S1ReconcileServiceTest {

    private S1ReconcileMapper mapper;
    private S1ReconcileProperties properties;
    private S1ReconcileService service;

    @BeforeEach
    void setUp() {
        mapper = mock(S1ReconcileMapper.class);
        properties = new S1ReconcileProperties();
        properties.setWarehouse("W01");
        service = new S1ReconcileService();
        ReflectionTestUtils.setField(service, "reconcileMapper", mapper);
        ReflectionTestUtils.setField(service, "reconcileProperties", properties);
        stubEmpty();
    }

    private void stubEmpty() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(new ArrayList<>());
        when(mapper.selectLedgerInTransitRows(anyString())).thenReturn(new ArrayList<>());
        when(mapper.selectBusinessNetRows()).thenReturn(new ArrayList<>());
        when(mapper.selectPendingRows()).thenReturn(new ArrayList<>());
        when(mapper.selectBusinessInTransitRows()).thenReturn(new ArrayList<>());
        when(mapper.selectConservationViolations(anyString())).thenReturn(new ArrayList<>());
        when(mapper.selectUnitMismatchRows()).thenReturn(new ArrayList<>());
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(new ArrayList<>());
        when(mapper.countBalanceRows(anyString())).thenReturn(0);
    }

    private static S1ReconcileNetRow netRow(String cus, String location, String physical, String allocated) {
        S1ReconcileNetRow row = new S1ReconcileNetRow();
        row.setCusCode(cus);
        row.setLocationCode(location);
        row.setPhysicalQty(new BigDecimal(physical));
        row.setAllocatedQty(new BigDecimal(allocated));
        return row;
    }

    private static S1ReconcileQtyRow qtyRow(String cus, String location, String qty) {
        S1ReconcileQtyRow row = new S1ReconcileQtyRow();
        row.setCusCode(cus);
        row.setLocationCode(location);
        row.setQty(new BigDecimal(qty));
        return row;
    }

    @Test
    @DisplayName("两侧数量一致：不冻结，状态 OK")
    void matchedLedgerAndBusinessReportOk() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100", "20")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "80")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        assertEquals(0, report.getDriftCount());
        assertEquals(0, new BigDecimal("80").compareTo(report.getLedgerNetQty()));
        assertEquals(0, new BigDecimal("80").compareTo(report.getBusinessNetQty()));
        verify(mapper, never()).freezeWarehouse(anyString());
    }

    @Test
    @DisplayName("账本比业务多：冻结该仓，差异清单出一条，且不改任何数量")
    void onHandDriftFreezesWarehouse() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100", "20")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "70")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        assertEquals(1, report.getDriftCount());
        assertEquals(S1ReconcileDiff.REASON_ON_HAND_DRIFT, report.getDiffs().get(0).getReason());
        assertEquals(0, new BigDecimal("10").compareTo(report.getDiffs().get(0).getDiffQty()));
        verify(mapper).freezeWarehouse("W01");
    }

    @Test
    @DisplayName("业务侧有、账本侧没有的储位也算漂移")
    void keyOnlyInBusinessIsDrift() {
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-B-01", "30")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(1, report.getDriftCount());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
    }

    @Test
    @DisplayName("待上架量要从业务侧扣掉，否则两边永远差一份")
    void pendingIsSubtractedFromBusinessSide() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "80", "0")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "100")));
        when(mapper.selectPendingRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "20")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(0, report.getDriftCount());
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
    }

    @Test
    @DisplayName("差额恰好为 0.000 不算漂移（数量 0 容忍是对漂移的容忍，不是对非零的放行）")
    void zeroDiffIsNotDrift() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100.000", "20.000")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "80.000")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(0, report.getDriftCount());
        verify(mapper, never()).freezeWarehouse(anyString());
    }

    @Test
    @DisplayName("在途对不上：冻结该仓并单独记在途差异")
    void inTransitDriftFreezesWarehouse() {
        when(mapper.selectLedgerInTransitRows(anyString())).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "40")));
        when(mapper.selectBusinessInTransitRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "25")));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(1, report.getInTransitDriftCount());
        assertEquals(S1ReconcileDiff.REASON_IN_TRANSIT_DRIFT, report.getInTransitDiffs().get(0).getReason());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        verify(mapper).freezeWarehouse("W01");
    }

    @Test
    @DisplayName("守恒违规：占用超过实物，冻结该仓")
    void conservationViolationFreezesWarehouse() {
        S1ReconcileConservationRow row = new S1ReconcileConservationRow();
        row.setCusCode("1250");
        row.setLocationCode("KW-A-01");
        row.setStorageBucket("ON_HAND");
        row.setPhysicalQty(new BigDecimal("10"));
        row.setOccupiedQty(new BigDecimal("12"));
        when(mapper.selectConservationViolations(anyString())).thenReturn(Arrays.asList(row));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(1, report.getConservationViolationCount());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        verify(mapper).freezeWarehouse("W01");
    }

    @Test
    @DisplayName("RECON_2 单位换算不一致：出人工修复单但不冻结整仓（会签 A9）")
    void unitMismatchProducesRepairOrderWithoutFreezing() {
        S1ReconcileUnitRow row = new S1ReconcileUnitRow();
        row.setCusCode("1250");
        row.setLocationCode("KW-A-01");
        row.setPalletId("BIN-A01");
        row.setGoodsId("RL001");
        row.setGoodsQua(new BigDecimal("2"));
        row.setBaseGoodscount(new BigDecimal("100"));
        row.setBaseUnit("瓶");
        row.setChlShl(new BigDecimal("50"));
        when(mapper.selectUnitMismatchRows()).thenReturn(Arrays.asList(row));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(1, report.getRepairOrderCount());
        assertEquals(S1ReconcileDiff.REASON_UNIT_MISMATCH, report.getRepairOrders().get(0).getReason());
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        assertTrue(report.getSummary().contains("不冻结整仓"));
        verify(mapper, never()).freezeWarehouse(anyString());
    }

    @Test
    @DisplayName("数量漂移与单位换算不一致同时出现：仍然冻结（A9 只放宽口径项）")
    void driftAlongsideUnitMismatchStillFreezes() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "60", "0")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "100")));
        S1ReconcileUnitRow row = new S1ReconcileUnitRow();
        row.setCusCode("1250");
        row.setLocationCode("KW-A-01");
        row.setPalletId("BIN-A01");
        row.setGoodsId("RL001");
        row.setGoodsQua(new BigDecimal("2"));
        row.setBaseGoodscount(new BigDecimal("100"));
        row.setBaseUnit("瓶");
        row.setChlShl(new BigDecimal("50"));
        when(mapper.selectUnitMismatchRows()).thenReturn(Arrays.asList(row));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(1, report.getRepairOrderCount());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        verify(mapper).freezeWarehouse("W01");
    }

    @Test
    @DisplayName("冻结态但差异已消失：没有人工确认就不解冻")
    void frozenWarehouseNeedsHumanConfirm() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.DRIFT_FROZEN));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        verify(mapper, never()).markUnfreezePending(anyString());
        verify(mapper, never()).markUnfrozen(anyString());
    }

    @Test
    @DisplayName("人工确认后进入待解冻")
    void confirmMovesToUnfreezePending() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.DRIFT_FROZEN));

        S1ReconcileReport report = service.run("W01", true);

        assertEquals(S1ReconcileReport.STATUS_UNFREEZE_PENDING, report.getStatus());
        verify(mapper).markUnfreezePending("W01");
        verify(mapper, never()).markUnfrozen(anyString());
    }

    @Test
    @DisplayName("待解冻且本次对账正常：进入校验中")
    void unfreezePendingMovesToVerifying() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.UNFREEZE_PENDING));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_UNFREEZE_VERIFYING, report.getStatus());
        verify(mapper).markUnfreezeVerifying("W01");
        verify(mapper, never()).markUnfrozen(anyString());
    }

    @Test
    @DisplayName("校验中且本次对账正常：正式解冻")
    void unfreezeVerifyingUnfreezes() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.UNFREEZE_VERIFYING));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        verify(mapper).markUnfrozen("W01");
    }

    @Test
    @DisplayName("解冻复核期间漂移回来了：重新冻结，不许继续往解冻走")
    void driftDuringUnfreezeRefreezes() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.UNFREEZE_VERIFYING));
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100", "0")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "50")));

        S1ReconcileReport report = service.run("W01", true);

        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        verify(mapper).freezeWarehouse("W01");
        verify(mapper, never()).markUnfrozen(anyString());
    }

    @Test
    @DisplayName("取数失败：状态 FAILED，不能报正常，也不能顺手冻结")
    void mapperFailureIsReportedAsFailed() {
        when(mapper.selectBusinessNetRows()).thenThrow(new IllegalStateException("视图不可用"));

        S1ReconcileReport report = service.run("W01", false);

        assertEquals(S1ReconcileReport.STATUS_FAILED, report.getStatus());
        assertTrue(report.getSummary().contains("视图不可用"));
        verify(mapper, never()).freezeWarehouse(anyString());
    }

    @Test
    @DisplayName("仓编码为空时用配置里的默认仓")
    void blankWarehouseFallsBackToProperties() {
        properties.setWarehouse("W09");

        S1ReconcileReport report = service.run("  ", false);

        assertEquals("W09", report.getWarehouseCode());
        verify(mapper).selectLedgerNetRows("W09");
    }

    @Test
    @DisplayName("对账从不写账本数量：只改对账状态")
    void reconcileNeverTouchesQuantities() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100", "0")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "50")));

        service.run("W01", false);

        // 除了冻结/解冻的状态更新之外，不允许出现任何写余额或写流水的动作
        verify(mapper, never()).markUnfreezePending(anyString());
        verify(mapper, never()).markUnfreezeVerifying(anyString());
        verify(mapper, never()).markUnfrozen(anyString());
        verify(mapper).freezeWarehouse("W01");
    }

    @Test
    @DisplayName("差异清单里必须带出客户与储位，人工才知道去哪里修")
    void driftEntryCarriesLocation() {
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(Arrays.asList(netRow("1250", "KW-A-01", "100", "0")));
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "50")));

        S1ReconcileReport report = service.run("W01", false);

        S1ReconcileDiff diff = report.getDiffs().get(0);
        assertEquals("1250", diff.getCusCode());
        assertEquals("KW-A-01", diff.getLocationCode());
        assertFalse(diff.getDetail().isEmpty());
    }

    @Test
    @DisplayName("多行同键要合并后再比，不能按行比")
    void rowsWithSameKeyAreMerged() {
        List<S1ReconcileNetRow> ledgerRows = new ArrayList<>();
        ledgerRows.add(netRow("1250", "KW-A-01", "60", "0"));
        ledgerRows.add(netRow("1250", "KW-A-01", "40", "0"));
        when(mapper.selectLedgerNetRows(anyString())).thenReturn(ledgerRows);
        when(mapper.selectBusinessNetRows()).thenReturn(Arrays.asList(qtyRow("1250", "KW-A-01", "100")));

        S1ReconcileReport report = service.run("W01", false);

        // 60 + 40 必须先合并成 100 再比；若按行比，第一行 60 与业务 100 会误判漂移
        assertEquals(0, report.getDriftCount());
        assertEquals(0, new BigDecimal("100").compareTo(report.getLedgerNetQty()));
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
    }

    @Test
    @DisplayName("冻结态的仓对账正常但仍有单位换算问题：允许人工确认解冻，修复单留在摘要里（A9）")
    void unitMismatchDoesNotBlockUnfreeze() {
        when(mapper.selectReconcileStatuses(anyString())).thenReturn(Arrays.asList(S1ReconcileStatus.DRIFT_FROZEN));
        S1ReconcileUnitRow row = new S1ReconcileUnitRow();
        row.setGoodsQua(new BigDecimal("1"));
        row.setBaseGoodscount(new BigDecimal("9"));
        row.setChlShl(BigDecimal.ONE);
        when(mapper.selectUnitMismatchRows()).thenReturn(Collections.singletonList(row));

        S1ReconcileReport report = service.run("W01", true);

        assertEquals(S1ReconcileReport.STATUS_UNFREEZE_PENDING, report.getStatus());
        assertTrue(report.getSummary().contains("单位换算不一致"));
        verify(mapper, never()).freezeWarehouse(anyString());
        verify(mapper).markUnfreezePending("W01");
    }
}
