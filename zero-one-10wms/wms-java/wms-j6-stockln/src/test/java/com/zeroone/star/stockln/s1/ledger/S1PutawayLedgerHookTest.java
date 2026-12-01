package com.zeroone.star.stockln.s1.ledger;

import com.zeroone.star.stockln.entity.WmToUpGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：上架钩子的映射口径与失败语义。
 * </p>
 *
 * <p>
 * 这里只测"翻译得对不对"和"什么时候吞、什么时候抛"：
 * 开关关闭（{@link S1LedgerDisabledException}）必须静默，口径违规必须向上抛，
 * 否则要么打扰正常业务，要么把坏数据写进账本。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("上架钩子：wm_to_up_goods -> PUTAWAY")
class S1PutawayLedgerHookTest {

    @Test
    @DisplayName("映射：8 列主键/单位/数量/幂等键按口径取值")
    void mapsShelfRowToPutawayCommand() {
        WmToUpGoods up = shelfRow("UP-1");
        up.setBaseGoodscount("2.5");
        up.setGoodsQua("3");
        up.setOrderId("IM-1001");
        up.setCreateBy("tester");

        S1LedgerCommand cmd = S1PutawayLedgerHook.toCommand(up, "W01");

        assertEquals(S1LedgerOp.PUTAWAY, cmd.getOp());
        assertEquals(S1PutawayLedgerHook.BIZ_KEY_PREFIX + "UP-1", cmd.getBizIdemKey());
        assertEquals("2.5", cmd.getQty().toPlainString(), "优先取 base_goodscount（基本单位数量）");
        assertEquals("KG", cmd.getBaseUnit());
        assertEquals("IM-1001", cmd.getOrderId());
        assertEquals("tester", cmd.getOperatorId());
        assertNull(cmd.getChannelCode(), "PUTAWAY 不需要渠道");

        S1LotKey key = cmd.getKey();
        assertEquals("W01", key.getWarehouseCode(), "单仓部署取 s1.ledger.warehouse");
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND, key.getStorageBucket());
        assertEquals("A-01-01", key.getLocationCode(), "库位取 ku_wei_bian_ma");
        assertEquals("PALLET-1", key.getPalletId(), "托盘取 bin_id");
        assertEquals("C001", key.getCusCode());
        assertEquals("G001", key.getGoodsId());
        assertEquals("B-2026", key.getGoodsBatch());
        assertEquals("2026-11-30", key.getProData());
    }

    @Test
    @DisplayName("兜底：base_unit 缺失退 goods_unit，base_goodscount 缺失退 goods_qua")
    void fallsBackToGoodsUnitAndQuantity() {
        WmToUpGoods up = shelfRow("UP-2");
        up.setBaseUnit("");
        up.setGoodsUnit("箱");
        up.setBaseGoodscount(null);
        up.setGoodsQua("6");

        S1LedgerCommand cmd = S1PutawayLedgerHook.toCommand(up, "W01");

        assertEquals("箱", cmd.getBaseUnit());
        assertEquals("6", cmd.getQty().toPlainString());
    }

    @Test
    @DisplayName("缺失：数量或单位为空时拒绝记账并指明字段")
    void rejectsMissingQuantityAndUnit() {
        WmToUpGoods noQty = shelfRow("UP-3");
        noQty.setBaseGoodscount(null);
        noQty.setGoodsQua("  ");
        S1LedgerViolationException qtyEx = assertThrows(S1LedgerViolationException.class,
                () -> S1PutawayLedgerHook.toCommand(noQty, "W01"));
        assertTrue(qtyEx.getMessage().contains("数量"), qtyEx.getMessage());

        WmToUpGoods noUnit = shelfRow("UP-4");
        noUnit.setBaseUnit(null);
        noUnit.setGoodsUnit("");
        S1LedgerViolationException unitEx = assertThrows(S1LedgerViolationException.class,
                () -> S1PutawayLedgerHook.toCommand(noUnit, "W01"));
        assertTrue(unitEx.getMessage().contains("计量单位"), unitEx.getMessage());
    }

    @Test
    @DisplayName("开关关闭：钩子静默返回，不打扰上架主流程")
    void disabledLedgerIsSwallowed() {
        S1LedgerService service = mock(S1LedgerService.class);
        when(service.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerDisabledException("账本未开启"));
        S1PutawayLedgerHook hook = new S1PutawayLedgerHook(service, properties());

        assertDoesNotThrow(() -> hook.afterUpGoodsInserted(shelfRow("UP-5")));
        verify(service, times(1)).post(any(S1LedgerCommand.class));
    }

    @Test
    @DisplayName("口径违规：必须向上抛，让上架与账本一起回滚")
    void violationPropagates() {
        S1LedgerService service = mock(S1LedgerService.class);
        when(service.post(any(S1LedgerCommand.class)))
                .thenThrow(new S1LedgerViolationException("占用量超过实物量"));
        S1PutawayLedgerHook hook = new S1PutawayLedgerHook(service, properties());

        assertThrows(S1LedgerViolationException.class,
                () -> hook.afterUpGoodsInserted(shelfRow("UP-6")));
    }

    // ---------------------------------------------------------------- 辅助

    private static S1LedgerProperties properties() {
        S1LedgerProperties properties = new S1LedgerProperties();
        properties.setEnabled(true);
        properties.setWarehouse("W01");
        return properties;
    }

    private static WmToUpGoods shelfRow(String id) {
        WmToUpGoods up = new WmToUpGoods();
        up.setId(id);
        up.setKuWeiBianMa("A-01-01");
        up.setBinId("PALLET-1");
        up.setCusCode("C001");
        up.setGoodsId("G001");
        up.setGoodsBatch("B-2026");
        up.setGoodsProData("2026-11-30");
        up.setBaseUnit("KG");
        up.setGoodsUnit("KG");
        up.setBaseGoodscount("1");
        up.setGoodsQua("1");
        return up;
    }
}
