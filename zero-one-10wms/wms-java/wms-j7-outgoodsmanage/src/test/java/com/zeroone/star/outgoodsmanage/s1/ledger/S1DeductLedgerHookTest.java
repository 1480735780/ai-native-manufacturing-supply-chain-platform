package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
 * <p>
 * 描述：{@link S1DeductLedgerHook} 的口径与契约测试（不启动 Spring 容器）。
 * </p>
 *
 * <p>
 * 这里锁的是「复核完成 → 扣在途实物」这一段的四件事：
 * ① 映射口径（桶、库位、托盘、幂等键）不许漂移；
 * ② 数量只认 {@code base_goodscount}，绝不拿 {@code goods_quaok}；
 * ③ 白名单默认拒绝，作废类一律不扣；
 * ④ 三条开关/异常契约与 F-041/F-042/F-043 完全一致。
 * </p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
@DisplayName("M2 DEDUCT 钩子 · 口径与契约")
class S1DeductLedgerHookTest {

    private static final String DOWN_ID = "YC-DOWN-0001";
    private static final String WAREHOUSE = "W01";
    private static final String OPERATOR = "caiwu001";
    private static final String REVIEWED = "复核完成";

    private S1LedgerService ledgerService;
    private S1DeductLedgerHook hook;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        hook = new S1DeductLedgerHook(ledgerService, properties());
    }

    // ------------------------------------------------------------------ 映射口径

    @Test
    @DisplayName("桶固定 IN_TRANSIT，库位取 ku_wei_bian_ma，托盘取 bin_id_from")
    void lot_key_follows_contract() {
        hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR);

        S1LedgerCommand cmd = captured();
        assertEquals(S1LedgerOp.DEDUCT, cmd.getOp());
        assertEquals(S1LedgerPosting.BUCKET_IN_TRANSIT, cmd.getKey().getStorageBucket());
        assertEquals(WAREHOUSE, cmd.getKey().getWarehouseCode());
        assertEquals("KW-A-01", cmd.getKey().getLocationCode());
        assertEquals("BIN-A01", cmd.getKey().getPalletId());
        assertEquals("CUS-01", cmd.getKey().getCusCode());
        assertEquals("G-001", cmd.getKey().getGoodsId());
        assertEquals("BATCH-01", cmd.getKey().getGoodsBatch());
        assertEquals("2026-03-01", cmd.getKey().getProData());
    }

    @Test
    @DisplayName("幂等键固定 DEDUCT:wm_to_down_goods:<id>")
    void biz_idem_key_is_pinned() {
        hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR);
        assertEquals("DEDUCT:wm_to_down_goods:" + DOWN_ID, captured().getBizIdemKey());
    }

    @Test
    @DisplayName("数量与单位走 base_goodscount / base_unit，订单号取 order_id")
    void quantity_and_unit_follow_base_columns() {
        hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR);

        S1LedgerCommand cmd = captured();
        assertEquals(0, new BigDecimal("12.000").compareTo(cmd.getQty()));
        assertEquals("箱", cmd.getBaseUnit());
        assertEquals("ORDER-01", cmd.getOrderId());
        assertEquals(OPERATOR, cmd.getOperatorId());
    }

    @Test
    @DisplayName("绝不拿 goods_quaok（箱口径）当基本单位数量记账")
    void quantity_never_uses_goods_quaok() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setBaseGoodscount("12");
        row.setGoodsQuaok("55");

        hook.afterReviewed(row, REVIEWED, OPERATOR);

        assertEquals(0, new BigDecimal("12").compareTo(captured().getQty()));
    }

    @Test
    @DisplayName("操作人为空白时交给账本默认值，不塞空串")
    void blank_operator_is_left_to_ledger_default() {
        hook.afterReviewed(downRow(DOWN_ID), REVIEWED, "   ");
        assertNull(captured().getOperatorId());
    }

    // ------------------------------------------------------------------ 白名单

    @Test
    @DisplayName("白名单只认「复核完成」")
    void whitelist_accepts_only_reviewed() {
        assertTrue(S1DeductLedgerHook.isAllowedOmSta(REVIEWED));
        assertTrue(S1DeductLedgerHook.isAllowedOmSta("  复核完成  "));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已发运"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已回单"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("待复核"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta(null));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("   "));
    }

    @Test
    @DisplayName("作废/取消/删除类一律拒绝，且拒绝集合优先于允许集合")
    void whitelist_rejects_void_states() {
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已删除"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("作废"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已作废"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("取消"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已取消"));
        assertFalse(S1DeductLedgerHook.isAllowedOmSta("已驳回"));
    }

    @Test
    @DisplayName("终态不在白名单时不记账，也不抛异常")
    void not_whitelisted_is_silent() {
        assertFalse(hook.afterReviewed(downRow(DOWN_ID), "已发运", OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    // ------------------------------------------------------------------ 可记账性

    @Test
    @DisplayName("缺 base_goodscount 的行不记账：它当初也没进过在途桶")
    void missing_base_goodscount_is_not_deductible() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setBaseGoodscount(null);

        assertFalse(hook.afterReviewed(row, REVIEWED, OPERATOR));
        assertFalse(S1DeductLedgerHook.isDeductible(row));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("缺 base_unit 的行不记账")
    void missing_base_unit_is_not_deductible() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setBaseUnit("  ");

        assertFalse(hook.afterReviewed(row, REVIEWED, OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("0 与负数不记账：在途桶里不存在这样的余额")
    void zero_or_negative_is_not_deductible() {
        WmToDownGoods zero = downRow(DOWN_ID);
        zero.setBaseGoodscount("0");
        WmToDownGoods negative = downRow(DOWN_ID);
        negative.setBaseGoodscount("-5");

        assertFalse(hook.afterReviewed(zero, REVIEWED, OPERATOR));
        assertFalse(hook.afterReviewed(negative, REVIEWED, OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("数量不是合法数字时不记账（不猜、不按 0 记）")
    void malformed_quantity_is_not_deductible() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setBaseGoodscount("十二");

        assertFalse(hook.afterReviewed(row, REVIEWED, OPERATOR));
        assertFalse(S1DeductLedgerHook.isDeductible(row));
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("空行静默返回 false")
    void null_row_is_silent() {
        assertFalse(hook.afterReviewed(null, REVIEWED, OPERATOR));
        verify(ledgerService, never()).post(any());
    }

    // ------------------------------------------------------------------ 三条契约

    @Test
    @DisplayName("账本未开启时静默跳过，不影响复核作业")
    void disabled_ledger_is_silent() {
        when(ledgerService.post(any())).thenThrow(new S1LedgerDisabledException("未开启"));

        assertFalse(hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR));
        verify(ledgerService, times(1)).post(any());
    }

    @Test
    @DisplayName("口径违规必须上抛，让复核事务整体回滚")
    void violation_is_propagated() {
        when(ledgerService.post(any())).thenThrow(new S1LedgerViolationException("在途余额不足"));

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR));
        assertEquals("在途余额不足", ex.getMessage());
    }

    @Test
    @DisplayName("在途桶余额不足（下架没走账就复核）时上抛，不吞掉")
    void in_transit_shortage_propagates() {
        when(ledgerService.post(any())).thenThrow(
                new S1LedgerViolationException("physical_qty 不能为负：-12.000"));

        assertThrows(S1LedgerViolationException.class,
                () -> hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR));
    }

    @Test
    @DisplayName("成功路径返回 true 且只记一条流水")
    void success_path_posts_once() {
        assertTrue(hook.afterReviewed(downRow(DOWN_ID), REVIEWED, OPERATOR));
        verify(ledgerService, times(1)).post(any());
    }

    @Test
    @DisplayName("映射函数对空行抛违规异常而不是 NPE")
    void to_command_rejects_null_row() {
        assertThrows(S1LedgerViolationException.class,
                () -> S1DeductLedgerHook.toCommand(null, WAREHOUSE, OPERATOR));
    }

    @Test
    @DisplayName("映射函数缺库位时抛违规异常并带主键，便于定位")
    void to_command_rejects_missing_location() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setKuWeiBianMa(null);

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1DeductLedgerHook.toCommand(row, WAREHOUSE, OPERATOR));
        assertTrue(ex.getMessage().contains("ku_wei_bian_ma"));
        assertTrue(ex.getMessage().contains(DOWN_ID));
    }

    @Test
    @DisplayName("映射函数缺货主时抛违规异常")
    void to_command_rejects_missing_cus_code() {
        WmToDownGoods row = downRow(DOWN_ID);
        row.setCusCode("");

        assertThrows(S1LedgerViolationException.class,
                () -> S1DeductLedgerHook.toCommand(row, WAREHOUSE, OPERATOR));
    }

    @Test
    @DisplayName("isAllowedOmSta 不因空白字符误判")
    void whitelist_trims_input() {
        assertDoesNotThrow(() -> S1DeductLedgerHook.isAllowedOmSta(" 复核完成 "));
    }

    // ------------------------------------------------------------------ 辅助

    private S1LedgerProperties properties() {
        S1LedgerProperties props = new S1LedgerProperties();
        props.setEnabled(true);
        props.setWarehouse(WAREHOUSE);
        return props;
    }

    private S1LedgerCommand captured() {
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService).post(captor.capture());
        return captor.getValue();
    }

    private WmToDownGoods downRow(String id) {
        WmToDownGoods row = new WmToDownGoods();
        row.setId(id);
        row.setOrderId("ORDER-01");
        row.setCusCode("CUS-01");
        row.setGoodsId("G-001");
        row.setGoodsName("测试商品");
        row.setKuWeiBianMa("KW-A-01");
        row.setBinIdFrom("BIN-A01");
        row.setBinIdTo("BIN-B01");
        row.setGoodsBatch("BATCH-01");
        row.setGoodsProData("2026-03-01");
        row.setBaseUnit("箱");
        row.setBaseGoodscount("12");
        row.setGoodsQuaok("55");
        return row;
    }
}
