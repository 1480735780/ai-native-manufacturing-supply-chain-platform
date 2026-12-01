package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
 * TRANSFER_OUT + TRANSFER_IN 写点钩子的契约测试。
 *
 * <p>
 * 不启动 Spring 上下文：这里要证明的是「映射口径」「成对搬运」「三条契约」本身，
 * 不是容器装配。真实加锁、CAS、守恒校验与双边原子性由
 * {@code S1TransferLedgerMySqlIT} 覆盖。
 * </p>
 *
 * <p>
 * 与 PUTAWAY / ALLOCATE 钩子对齐的三条契约，外加一条本钩子独有的：
 * <ol>
 *   <li>开关关闭时静默跳过，不抛异常、不阻断下架作业；</li>
 *   <li>口径违规上抛，让调用方的下架事务整体回滚；</li>
 *   <li>幂等键成对固定为 {@code TRANSFER_OUT:wm_to_down_goods:<id>} /
 *       {@code TRANSFER_IN:wm_to_down_goods:<id>}，重放由账本按流水表识别；</li>
 *   <li><b>先 OUT 后 IN</b>——加锁顺序固定为 {@code ON_HAND} → {@code IN_TRANSIT}。</li>
 * </ol>
 * </p>
 */
class S1TransferLedgerHookTest {

    private static final String DOWN_ID = "YC-DOWN-0001";
    private static final String WAREHOUSE = "W01";
    private static final String OPERATOR = "caiwu001";

    private S1LedgerService ledgerService;
    private S1TransferLedgerHook hook;

    @BeforeEach
    void setUp() {
        ledgerService = mock(S1LedgerService.class);
        hook = new S1TransferLedgerHook(ledgerService, properties(true));
    }

    private static S1LedgerProperties properties(boolean enabled) {
        S1LedgerProperties properties = new S1LedgerProperties();
        properties.setEnabled(enabled);
        properties.setWarehouse(WAREHOUSE);
        return properties;
    }

    /** 一行下架明细，字段取值贴近真库（dev 4 行齐全样本）。 */
    private static WmToDownGoods downRow(String id) {
        WmToDownGoods row = new WmToDownGoods();
        row.setId(id);
        row.setOrderId("OM-2026-0001");
        row.setCusCode("RL001");
        row.setGoodsId("123456789");
        row.setKuWeiBianMa("KW-A-01");
        row.setBinIdFrom("BIN-A01");
        row.setBinIdTo("BIN-B01");
        row.setGoodsBatch("BATCH-01");
        row.setGoodsProData("2026-03-01");
        row.setBaseUnit("箱");
        row.setGoodsUnit("箱");
        row.setBaseGoodscount("60");
        row.setGoodsQua("60");
        row.setGoodsQuaok("55");
        row.setGoodsName("测试商品");
        row.setImCusCode("IM-CUS-01");
        return row;
    }

    // ------------------------------------------------------------------
    // 映射口径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("映射口径：库位取 ku_wei_bian_ma、托盘取 bin_id_from，与 ALLOCATE 的 tin_id 不同")
    void lot_key_follows_contract_2_4() {
        S1LotKey key = S1TransferLedgerHook.lotKey(
                downRow(DOWN_ID), S1LedgerPosting.BUCKET_ON_HAND, WAREHOUSE);

        assertEquals(WAREHOUSE, key.getWarehouseCode());
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, key.getStorageBucket());
        assertEquals("KW-A-01", key.getLocationCode(), "location_code ← wm_to_down_goods.ku_wei_bian_ma");
        assertEquals("BIN-A01", key.getPalletId(), "pallet_id ← wm_to_down_goods.bin_id_from（不是 bin_id_to）");
        assertEquals("RL001", key.getCusCode());
        assertEquals("123456789", key.getGoodsId());
        assertEquals("BATCH-01", key.getGoodsBatch());
        assertEquals("2026-03-01", key.getProData());
    }

    @Test
    @DisplayName("ON_HAND 与 IN_TRANSIT 两侧只有 storage_bucket 不同，其余 7 列必须完全一致")
    void both_buckets_share_the_other_seven_columns() {
        WmToDownGoods row = downRow(DOWN_ID);
        S1LotKey onHand = S1TransferLedgerHook.lotKey(row, S1LedgerPosting.BUCKET_ON_HAND, WAREHOUSE);
        S1LotKey inTransit = S1TransferLedgerHook.lotKey(row, S1LedgerPosting.BUCKET_IN_TRANSIT, WAREHOUSE);

        assertNotEquals(onHand.toHumanKey(), inTransit.toHumanKey(), "两桶必须是不同的余额行");
        assertEquals(onHand.getWarehouseCode(), inTransit.getWarehouseCode());
        assertEquals(onHand.getLocationCode(), inTransit.getLocationCode());
        assertEquals(onHand.getPalletId(), inTransit.getPalletId());
        assertEquals(onHand.getCusCode(), inTransit.getCusCode());
        assertEquals(onHand.getGoodsId(), inTransit.getGoodsId());
        assertEquals(onHand.getGoodsBatch(), inTransit.getGoodsBatch());
        assertEquals(onHand.getProData(), inTransit.getProData());
    }

    @Test
    @DisplayName("幂等键成对固定为 TRANSFER_OUT/IN:wm_to_down_goods:<id>")
    void biz_idem_keys_are_pinned_and_paired() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"));

        hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        List<S1LedgerCommand> posted = captor.getAllValues();
        assertEquals("TRANSFER_OUT:wm_to_down_goods:" + DOWN_ID, posted.get(0).getBizIdemKey());
        assertEquals("TRANSFER_IN:wm_to_down_goods:" + DOWN_ID, posted.get(1).getBizIdemKey());
        assertNotEquals(posted.get(0).getBizIdemKey(), posted.get(1).getBizIdemKey(),
                "两条流水必须各自幂等，共用一键会让第二条被当成重放而丢失");
    }

    // ------------------------------------------------------------------
    // 成对搬运与加锁顺序
    // ------------------------------------------------------------------

    @Test
    @DisplayName("先 OUT 后 IN：加锁顺序固定为 ON_HAND → IN_TRANSIT")
    void out_is_posted_before_in() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"));

        assertTrue(hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR));

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        List<S1LedgerCommand> posted = captor.getAllValues();

        assertEquals(S1LedgerOp.TRANSFER_OUT, posted.get(0).getOp(), "第一条必须是 OUT（先锁在库行）");
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, posted.get(0).getKey().getStorageBucket());
        assertEquals(S1LedgerOp.TRANSFER_IN, posted.get(1).getOp(), "第二条必须是 IN（后锁在途行）");
        assertEquals(S1LedgerPosting.BUCKET_IN_TRANSIT, posted.get(1).getKey().getStorageBucket());
    }

    @Test
    @DisplayName("两条流水数量与单位完全一致，账本总量守恒靠这个前提")
    void both_sides_carry_the_same_qty_and_unit() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"));

        hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        List<S1LedgerCommand> posted = captor.getAllValues();

        assertEquals(0, new BigDecimal("60").compareTo(posted.get(0).getQty()));
        assertEquals(0, new BigDecimal("60").compareTo(posted.get(1).getQty()));
        assertEquals(posted.get(0).getQty(), posted.get(1).getQty(), "两侧数量必须相等，否则总量不守恒");
        assertEquals("箱", posted.get(0).getBaseUnit(), "单位取 base_unit，账本不换算");
        assertEquals(posted.get(0).getBaseUnit(), posted.get(1).getBaseUnit());
        assertEquals("OM-2026-0001", posted.get(0).getOrderId());
    }

    @Test
    @DisplayName("数量只认 base_goodscount，绝不拿 goods_quaok（那是 goods_unit 口径）")
    void quantity_never_uses_goods_quaok() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"));

        hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR);

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        assertEquals(0, new BigDecimal("60").compareTo(captor.getAllValues().get(0).getQty()),
                "goods_quaok 是 55，若拿它记账说明口径串了");
    }

    // ------------------------------------------------------------------
    // 契约一：开关关闭静默
    // ------------------------------------------------------------------

    @Test
    @DisplayName("账本未开启时静默跳过：不记账、不抛异常、下架作业照常完成")
    void disabled_ledger_is_silent() {
        S1LedgerService disabled = mock(S1LedgerService.class);
        when(disabled.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerDisabledException(
                        "账本未开启（s1.ledger.enabled=false），本次不记账：TRANSFER_OUT"));
        S1TransferLedgerHook silentHook = new S1TransferLedgerHook(disabled, properties(false));

        assertFalse(silentHook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR));
        verify(disabled, times(1)).post(any(S1LedgerCommand.class));
    }

    // ------------------------------------------------------------------
    // 契约二：口径违规上抛
    // ------------------------------------------------------------------

    @Test
    @DisplayName("口径违规必须上抛，让下架事务整体回滚")
    void violation_is_propagated() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException(
                        "占用量超过实物量：physical=10 / 占用合计=12（h+m+l+a），主键 K"));

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR));
        assertTrue(thrown.getMessage().contains("占用量超过实物量"));
    }

    @Test
    @DisplayName("第二条（IN）抛异常时异常必须穿透，不允许吞掉留下半对流水")
    void second_leg_failure_is_not_swallowed() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"))
                .thenThrow(new S1LedgerViolationException("在途桶写入失败"));

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR));
        assertTrue(thrown.getMessage().contains("在途桶写入失败"));
        verify(ledgerService, times(2)).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("缺必需字段时在进账本之前就拒绝，且不带出半条命令")
    void missing_required_field_is_rejected() {
        WmToDownGoods noLocation = downRow(DOWN_ID);
        noLocation.setKuWeiBianMa("  ");

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(noLocation, "60", OPERATOR));
        assertTrue(thrown.getMessage().contains("ku_wei_bian_ma"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(DOWN_ID), "报错必须带业务主键，否则真库上无法定位");
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("缺计量单位时拒绝——账本所有数量必须带单位")
    void missing_base_unit_is_rejected() {
        WmToDownGoods noUnit = downRow(DOWN_ID);
        noUnit.setBaseUnit(null);

        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(noUnit, "60", OPERATOR));
        assertTrue(thrown.getMessage().contains("base_unit"), thrown.getMessage());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("数量不是合法数字时拒绝，不静默按 0 记账")
    void malformed_quantity_is_rejected() {
        S1LedgerViolationException thrown = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(downRow(DOWN_ID), "60箱", OPERATOR));
        assertTrue(thrown.getMessage().contains("不是合法数字"), thrown.getMessage());
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    // ------------------------------------------------------------------
    // 纯状态跃迁不搬运
    // ------------------------------------------------------------------

    @Test
    @DisplayName("只改 down_sta、数量未提交时不动账本（纯状态跃迁不是库存搬运）")
    void status_only_transition_does_not_move_stock() {
        assertFalse(hook.afterDownPick(downRow(DOWN_ID), null, OPERATOR));
        assertFalse(hook.afterDownPick(downRow(DOWN_ID), "   ", OPERATOR));
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("数量为 0 或负数时不动账本")
    void zero_or_negative_quantity_does_not_move_stock() {
        assertFalse(hook.afterDownPick(downRow(DOWN_ID), "0", OPERATOR));
        assertFalse(hook.afterDownPick(downRow(DOWN_ID), "0.000", OPERATOR));
        assertFalse(hook.afterDownPick(downRow(DOWN_ID), "-5", OPERATOR));
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("行对象为 null 时静默返回 false，不抛 NPE")
    void null_row_is_silent() {
        assertFalse(hook.afterDownPick(null, "60", OPERATOR));
        verify(ledgerService, never()).post(any(S1LedgerCommand.class));
    }

    // ------------------------------------------------------------------
    // 成功路径与兜底
    // ------------------------------------------------------------------

    @Test
    @DisplayName("搬运成功返回 true")
    void success_path_returns_true() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(9001L, "x"));

        assertTrue(hook.afterDownPick(downRow(DOWN_ID), "60", OPERATOR));
        verify(ledgerService, times(2)).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("operator 为空时留空交给账本兜底，不写空串")
    void blank_operator_is_left_to_ledger_default() {
        when(ledgerService.post(any(S1LedgerCommand.class)))
                .thenReturn(S1LedgerResult.posted(1L, "x"));

        hook.afterDownPick(downRow(DOWN_ID), "60", "  ");

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        assertNull(captor.getAllValues().get(0).getOperatorId(),
                "钩子不替账本决定默认值，留空由 S1LedgerService.resolveOperator 兜底");
    }
}
