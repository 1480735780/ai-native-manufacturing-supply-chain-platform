package com.zeroone.star.project.s2.reservation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link BinReservationCommand} 的离线校验用例。 */
class BinReservationCommandTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 10, 0);

    private static BinReservationCommand.Builder valid() {
        return BinReservationCommand.builder()
                .holderId("UP-TASK-1")
                .locationCode("K01-A-01")
                .cusCode("C001")
                .goodsId("G001")
                .reservedBy("tester")
                .qty(new BigDecimal("12"))
                .expiresAt(NOW.plusHours(2))
                .maxHoldUntil(NOW.plusHours(24));
    }

    @Test
    @DisplayName("默认值：仓默认 W01、托盘默认空串、托数默认 1")
    void defaultsFitDdl() {
        BinReservationCommand cmd = valid().build();
        assertEquals("W01", cmd.warehouseCode());
        assertEquals("", cmd.palletId());
        assertEquals(1, cmd.palletCount());
        assertEquals(BinReservationKind.PUTAWAY, cmd.kind());
        assertEquals("W01/K01-A-01/-/PUTAWAY", cmd.slot());
    }

    @Test
    @DisplayName("合法命令通过校验")
    void validPasses() {
        valid().build().validate(NOW);
    }

    @Test
    @DisplayName("缺 holder_id / location_code / cus_code / goods_id / reserved_by 一律 400")
    void requiredFields() {
        assertCode("HOLDER_REQUIRED", valid().holderId("  "));
        assertCode("LOCATION_REQUIRED", valid().locationCode(null));
        assertCode("CUS_REQUIRED", valid().cusCode(""));
        assertCode("GOODS_REQUIRED", valid().goodsId(null));
        assertCode("RESERVED_BY_REQUIRED", valid().reservedBy(" "));
    }

    @Test
    @DisplayName("qty 必须为正数（DDL 也有 chk_res_qty_pos）")
    void qtyMustBePositive() {
        assertCode("QTY_NOT_POSITIVE", valid().qty(BigDecimal.ZERO));
        assertCode("QTY_NOT_POSITIVE", valid().qty(new BigDecimal("-1")));
        assertCode("QTY_NOT_POSITIVE", valid().qty(null));
    }

    @Test
    @DisplayName("pallet_count 必须为正数")
    void palletCountMustBePositive() {
        assertCode("PALLET_COUNT_NOT_POSITIVE", valid().palletCount(0));
    }

    @Test
    @DisplayName("到期时间不得早于当前时间")
    void expiresMustNotBePast() {
        assertCode("EXPIRES_AT_IN_PAST", valid().expiresAt(NOW.minusSeconds(1)));
        assertCode("MAX_HOLD_IN_PAST", valid().maxHoldUntil(NOW.minusSeconds(1)));
    }

    @Test
    @DisplayName("隔离/移库等待类要求 expires_at 与 max_hold_until 同值")
    void holdKindRequiresSameInstant() {
        assertCode("HOLD_UNTIL_MISMATCH", valid()
                .kind(BinReservationKind.QUARANTINE_HOLD)
                .expiresAt(NOW.plusHours(5))
                .maxHoldUntil(NOW.plusHours(4)));
        assertCode("HOLD_UNTIL_MISMATCH", valid()
                .kind(BinReservationKind.RELOCATION_WAIT)
                .expiresAt(NOW.plusHours(4))
                .maxHoldUntil(NOW.plusHours(5)));
        // 同值即合法。
        valid().kind(BinReservationKind.QUARANTINE_HOLD)
                .expiresAt(NOW.plusHours(5))
                .maxHoldUntil(NOW.plusHours(5))
                .build()
                .validate(NOW);
        // 常规 kind 不适用该约束：max_hold_until 只是占位值，不参与判定。
        valid().kind(BinReservationKind.PUTAWAY)
                .expiresAt(NOW.plusHours(5))
                .maxHoldUntil(NOW.plusHours(4))
                .build()
                .validate(NOW);
    }

    @Test
    @DisplayName("错误码是 400 且异常类型是 IllegalArgumentException（控制器才接得住）")
    void errorIsBadRequestAndIllegalArgument() {
        S2BinReservationException e = assertThrows(S2BinReservationException.class,
                () -> valid().qty(BigDecimal.ZERO).build().validate(NOW));
        assertEquals(400, e.httpStatus());
        assertEquals("QTY_NOT_POSITIVE", e.errorCode());
        assertTrue(e instanceof IllegalArgumentException);
    }

    private static void assertCode(String expectedCode, BinReservationCommand.Builder builder) {
        S2BinReservationException e = assertThrows(S2BinReservationException.class,
                () -> builder.build().validate(NOW));
        assertEquals(expectedCode, e.errorCode(), "message=" + e.getMessage());
        assertEquals(400, e.httpStatus());
    }
}
