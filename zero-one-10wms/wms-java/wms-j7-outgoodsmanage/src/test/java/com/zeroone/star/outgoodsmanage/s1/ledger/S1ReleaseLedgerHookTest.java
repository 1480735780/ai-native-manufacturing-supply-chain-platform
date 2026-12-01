package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RELEASE 写点钩子的契约测试。
 *
 * <p>
 * 不启动 Spring 上下文：要证明的是「哪些行该释放」「释放口径与 ALLOCATE 同源」
 * 以及「释放不到时告警而不阻断」这三件事。真实加锁、CAS 与
 * {@code allocated_outbound_qty} 的非负不变量由 j6 的 {@code S1LedgerMySqlIT} 覆盖。
 * </p>
 *
 * <p>
 * 三条契约：
 * <ol>
 *   <li>只释放 {@code bin_sta='N'}：{@code I} 从未占用、{@code Y} 已在出库侧消耗；</li>
 *   <li>口径违规上抛，让撤销通知单的事务整体回滚（与 ALLOCATE 一致）；</li>
 *   <li>服务侧判不变量失败（释放量 > 占用）时**不抛**，记 WARN 后放行 ——
 *       历史数据里存在「占用过但账本无余额行」的任务，不能让它永久卡死撤销动作。</li>
 * </ol>
 * </p>
 */
class S1ReleaseLedgerHookTest {

    private static final String TASK_ID = "WM-OM-QM-0009";
    private static final String WAREHOUSE = "W01";
    private static final String OPERATOR = "caiwu001";

    private S1LedgerService ledgerService;
    private S1ReleaseLedgerHook hook;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        hook = new S1ReleaseLedgerHook(ledgerService, properties(true));
    }

    private static S1LedgerProperties properties(boolean enabled) {
        S1LedgerProperties properties = new S1LedgerProperties();
        properties.setEnabled(enabled);
        properties.setWarehouse(WAREHOUSE);
        return properties;
    }

    private static WmOmQmI task(String binSta) {
        WmOmQmI row = new WmOmQmI();
        row.setId(TASK_ID);
        row.setOmNoticeId("OM-2026-0001");
        row.setBinId("K-A-01-02");
        row.setTinId("PALLET-01");
        row.setCusCode("CUS-001");
        row.setGoodsId("GOODS-001");
        row.setGoodsBatch("B20261201");
        row.setProData("2026-12-01");
        row.setBaseUnit("EA");
        row.setBaseGoodscount("40");
        row.setBinSta(binSta);
        return row;
    }

    @Test
    @DisplayName("已分波次的行（bin_sta=N）撤销通知单时记 RELEASE")
    void releasesOutboundMission() {
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);

        assertTrue(hook.afterNoticeRemoved(task("N"), OPERATOR));

        verify(ledgerService, times(1)).post(captor.capture());
        S1LedgerCommand cmd = captor.getValue();
        assertEquals(S1LedgerOp.RELEASE, cmd.getOp());
        assertEquals(new BigDecimal("40"), cmd.getQty());
        assertEquals("EA", cmd.getBaseUnit());
        assertEquals("OM-2026-0001", cmd.getOrderId());
        assertEquals(OPERATOR, cmd.getOperatorId());
    }

    @Test
    @DisplayName("未分波次的行（bin_sta=I）从不占用，撤销时不记 RELEASE")
    void skipsUnwavedMission() {
        assertFalse(hook.afterNoticeRemoved(task("I"), OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("已确认下架的行（bin_sta=Y）占用已在出库侧消耗，撤销时不再释放")
    void skipsConfirmedMission() {
        assertFalse(hook.afterNoticeRemoved(task("Y"), OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("bin_sta 为空白或小写时按未占用处理")
    void skipsBlankOrLowercaseBinSta() {
        assertFalse(hook.afterNoticeRemoved(task(" "), OPERATOR));
        assertFalse(hook.afterNoticeRemoved(task("n"), OPERATOR));
        assertFalse(hook.afterNoticeRemoved(task(null), OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("空行直接跳过，不抛也不记账")
    void skipsNullRow() {
        assertFalse(hook.afterNoticeRemoved(null, OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("释放口径与 ALLOCATE 逐字段同源：8 列主键、单位、数量、幂等键")
    void mapsCommandLikeAllocate() {
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);

        hook.afterNoticeRemoved(task("N"), OPERATOR);

        verify(ledgerService).post(captor.capture());
        S1LedgerCommand cmd = captor.getValue();
        assertEquals(WAREHOUSE, cmd.getKey().getWarehouseCode());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, cmd.getKey().getStorageBucket());
        assertEquals("K-A-01-02", cmd.getKey().getLocationCode());
        assertEquals("PALLET-01", cmd.getKey().getPalletId());
        assertEquals("CUS-001", cmd.getKey().getCusCode());
        assertEquals("GOODS-001", cmd.getKey().getGoodsId());
        assertEquals("B20261201", cmd.getKey().getGoodsBatch());
        assertEquals("2026-12-01", cmd.getKey().getProData());
        assertEquals("RELEASE:wm_om_qm_i:" + TASK_ID, cmd.getBizIdemKey());
    }

    @Test
    @DisplayName("操作人为空时原样传给账本，由 default-operator 兜底")
    void keepsNullOperator() {
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);

        hook.afterNoticeRemoved(task("N"), null);

        verify(ledgerService).post(captor.capture());
        assertNull(captor.getValue().getOperatorId());
    }

    @Test
    @DisplayName("账本关闭时静默跳过，不阻断撤销通知单")
    void skipsWhenLedgerDisabled() {
        S1ReleaseLedgerHook disabled = new S1ReleaseLedgerHook(ledgerService, properties(false));
        when(ledgerService.post(any())).thenThrow(new S1LedgerDisabledException("s1.ledger.enabled=false"));

        assertFalse(disabled.afterNoticeRemoved(task("N"), OPERATOR));
    }

    @Test
    @DisplayName("缺库位等口径违规要上抛，让撤销事务整体回滚")
    void rejectsIncompleteRow() {
        WmOmQmI row = task("N");
        row.setBinId("  ");

        S1LedgerViolationException ex =
                assertThrows(S1LedgerViolationException.class, () -> hook.afterNoticeRemoved(row, OPERATOR));
        assertTrue(ex.getMessage().contains("库位"));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("数量不做兜底：非数字直接拒绝")
    void rejectsNonNumericQty() {
        WmOmQmI row = task("N");
        row.setBaseGoodscount("四十");

        S1LedgerViolationException ex =
                assertThrows(S1LedgerViolationException.class, () -> hook.afterNoticeRemoved(row, OPERATOR));
        assertTrue(ex.getMessage().contains("释放数量"));
    }

    @Test
    @DisplayName("计量单位缺失同样拒绝，不猜单位")
    void rejectsMissingUnit() {
        WmOmQmI row = task("N");
        row.setBaseUnit(null);

        assertThrows(S1LedgerViolationException.class, () -> hook.afterNoticeRemoved(row, OPERATOR));
    }

    @Test
    @DisplayName("账本判定释放量超过占用时只告警放行，不阻断撤销（历史数据未登记过占用）")
    void toleratesUncountedAllocation() {
        when(ledgerService.post(any()))
                .thenThrow(new S1LedgerViolationException("allocated_outbound_qty 不能为负：-40"));

        assertFalse(hook.afterNoticeRemoved(task("N"), OPERATOR));
        verify(ledgerService, times(1)).post(any());
    }

    @Test
    @DisplayName("toCommand 是纯映射：空行抛违规而不是 NPE")
    void toCommandRejectsNull() {
        assertThrows(S1LedgerViolationException.class,
                () -> S1ReleaseLedgerHook.toCommand(null, WAREHOUSE, OPERATOR));
    }

    @Test
    @DisplayName("释放量等于当初占用量：钩子不自行换算单位或数量")
    void doesNotScaleQty() {
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        WmOmQmI row = task("N");
        row.setOmQuat("999");
        row.setQmOkQuat("1");

        hook.afterNoticeRemoved(row, OPERATOR);

        verify(ledgerService).post(captor.capture());
        // 口径是 base_goodscount，不是 om_quat / qm_ok_quat
        assertEquals(new BigDecimal("40"), captor.getValue().getQty());
    }
}
