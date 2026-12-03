package com.zeroone.star.project.s2.reloc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 移库草稿的状态机、对账状态与入参校验（纯离线，不需要数据库）。 */
class RelocationDraftFoundationTest {

    @Test
    @DisplayName("PREPARED 是唯一可取消态，下发后不能单边撤销")
    void onlyPreparedIsCancellable() {
        assertTrue(RelocationStatus.PREPARED.canTransitionTo(RelocationStatus.CANCELLED));
        assertFalse(RelocationStatus.DISPATCHED.canTransitionTo(RelocationStatus.CANCELLED));
        assertEquals(1, RelocationStatus.cancellable().size());
    }

    @Test
    @DisplayName("下发只能走 DONE 或 PARTIAL_FAILED，PARTIAL_FAILED 可收敛到 DONE 或 FAILED_FINAL")
    void dispatchAndFinishPaths() {
        assertTrue(RelocationStatus.DISPATCHED.canTransitionTo(RelocationStatus.DONE));
        assertTrue(RelocationStatus.DISPATCHED.canTransitionTo(RelocationStatus.PARTIAL_FAILED));
        assertTrue(RelocationStatus.PARTIAL_FAILED.canTransitionTo(RelocationStatus.DONE));
        assertTrue(RelocationStatus.PARTIAL_FAILED.canTransitionTo(RelocationStatus.FAILED_FINAL));
        assertFalse(RelocationStatus.DONE.canTransitionTo(RelocationStatus.PARTIAL_FAILED));
    }

    @Test
    @DisplayName("终态一律无出边，且不允许自环")
    void terminalStatesHaveNoOutgoingEdges() {
        for (RelocationStatus status : RelocationStatus.terminal()) {
            assertTrue(status.isTerminal());
            for (RelocationStatus target : RelocationStatus.values()) {
                assertFalse(status.canTransitionTo(target), status + " -> " + target);
            }
        }
        for (RelocationStatus status : RelocationStatus.values()) {
            assertFalse(status.canTransitionTo(status), "自环: " + status);
        }
    }

    @Test
    @DisplayName("字符串回读容错：空/未知返回 null，大小写与空白被归一")
    void statusParsingIsTolerant() {
        assertNull(RelocationStatus.of(null));
        assertNull(RelocationStatus.of("  "));
        assertNull(RelocationStatus.of("NOT_A_STATUS"));
        assertEquals(RelocationStatus.PARTIAL_FAILED, RelocationStatus.of(" partial_failed "));
        assertEquals(ReconcileStatus.DRIFT_FROZEN, ReconcileStatus.of("DRIFT_FROZEN"));
    }

    @Test
    @DisplayName("对账：PENDING 可到三处，MANUAL_VERIFIED 只能到 OK，OK 与 DRIFT_FROZEN 是终态")
    void reconcileTransitions() {
        assertTrue(ReconcileStatus.PENDING.canTransitionTo(ReconcileStatus.MANUAL_VERIFIED));
        assertTrue(ReconcileStatus.MANUAL_VERIFIED.canTransitionTo(ReconcileStatus.OK));
        assertFalse(ReconcileStatus.MANUAL_VERIFIED.canTransitionTo(ReconcileStatus.DRIFT_FROZEN));
        assertTrue(ReconcileStatus.OK.isTerminal());
        assertTrue(ReconcileStatus.DRIFT_FROZEN.isTerminal());
    }

    @Test
    @DisplayName("入参缺字段与非法数量都在建草稿前被拒，不落到数据库 NOT NULL / CHECK")
    void commandValidation() {
        RelocationDraftCommand valid = command().build();
        valid.validate();
        assertEquals("W01", valid.warehouseCode());
        assertEquals("", valid.goodsBatch());

        S2RelocException missing = assertThrows(S2RelocException.class,
                () -> command().dstLocationCode("  ").build().validate());
        assertEquals(400, missing.httpStatus());
        assertEquals("RELOCATION_FIELD_MISSING", missing.errorCode());

        S2RelocException zero = assertThrows(S2RelocException.class,
                () -> command().moveQty(new BigDecimal("0.000")).build().validate());
        assertEquals("RELOCATION_QTY_INVALID", zero.errorCode());

        S2RelocException negative = assertThrows(S2RelocException.class,
                () -> command().moveQty(new BigDecimal("-1")).build().validate());
        assertEquals("RELOCATION_QTY_INVALID", negative.errorCode());
    }

    @Test
    @DisplayName("草稿 id 与 correlation 都必须显式给出，仓储不做兜底生成")
    void identifiersAreMandatory() {
        assertThrows(S2RelocException.class, () -> command().draftId("").build().validate());
        assertThrows(S2RelocException.class, () -> command().correlationId(null).build().validate());
    }

    private static RelocationDraftCommand.Builder command() {
        return RelocationDraftCommand.builder()
                .draftId("d-1")
                .correlationId("corr-1")
                .proposalId("p-1")
                .putawayTaskId("t-1")
                .srcLocationCode("A-01-01")
                .srcPalletId("PLT-1")
                .dstLocationCode("B-01-01")
                .cusCode("C01")
                .goodsId("G01")
                .moveQty(new BigDecimal("12.000"))
                .dstReservationId("r-dst")
                .waitReservationId("r-wait");
    }
}
