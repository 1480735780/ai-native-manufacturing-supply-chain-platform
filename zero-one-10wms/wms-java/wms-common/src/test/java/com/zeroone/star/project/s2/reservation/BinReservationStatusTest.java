package com.zeroone.star.project.s2.reservation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 预占状态与跃迁表的离线用例（S2-M0b 预研）。 */
class BinReservationStatusTest {

    @Test
    @DisplayName("活跃态与 DDL 生成列逐字一致")
    void activeStatesMatchDdlGeneratedColumn() {
        // DDL: CASE WHEN status IN ('PENDING_CAPACITY','ACTIVE','IN_PROGRESS') THEN 1 ELSE NULL END
        assertEquals(Set.of(BinReservationStatus.PENDING_CAPACITY,
                        BinReservationStatus.ACTIVE,
                        BinReservationStatus.IN_PROGRESS),
                BinReservationStatus.activeStates());
        assertTrue(BinReservationStatus.ACTIVE.active());
        assertFalse(BinReservationStatus.RELEASED.active());
    }

    @Test
    @DisplayName("终态四选一，且活跃集合与终态集合不重叠")
    void terminalStatesAreDisjoint() {
        assertEquals(4, BinReservationStatus.terminalStates().size());
        for (BinReservationStatus s : BinReservationStatus.values()) {
            assertFalse(s.active() && s.terminal(), "活跃与终态不得同时成立: " + s);
        }
        // 既非活跃也非终态的情况不存在：7 个状态被两边穷尽。
        assertEquals(BinReservationStatus.values().length,
                BinReservationStatus.activeStates().size() + BinReservationStatus.terminalStates().size());
    }

    @Test
    @DisplayName("终态没有出边")
    void terminalHasNoOutgoingEdge() {
        for (BinReservationStatus s : BinReservationStatus.terminalStates()) {
            for (BinReservationStatus t : BinReservationStatus.values()) {
                assertFalse(s.canTransitionTo(t), s + " -> " + t + " 不应被允许");
            }
        }
    }

    @Test
    @DisplayName("不允许原地踏步")
    void noSelfTransition() {
        for (BinReservationStatus s : BinReservationStatus.values()) {
            assertFalse(s.canTransitionTo(s), s + " 不应能走到自己");
        }
    }

    @Test
    @DisplayName("PENDING_CAPACITY 不能直达 CONFIRMED：容量判定与落位之间必须经过 ACTIVE/IN_PROGRESS")
    void pendingCannotConfirmDirectly() {
        assertFalse(BinReservationStatus.PENDING_CAPACITY.canTransitionTo(BinReservationStatus.CONFIRMED));
        assertTrue(BinReservationStatus.PENDING_CAPACITY.canTransitionTo(BinReservationStatus.ACTIVE));
    }

    @Test
    @DisplayName("正常路径 PENDING_CAPACITY -> ACTIVE -> IN_PROGRESS -> CONFIRMED 可达")
    void happyPath() {
        assertTrue(BinReservationStatus.PENDING_CAPACITY.canTransitionTo(BinReservationStatus.ACTIVE));
        assertTrue(BinReservationStatus.ACTIVE.canTransitionTo(BinReservationStatus.IN_PROGRESS));
        assertTrue(BinReservationStatus.IN_PROGRESS.canTransitionTo(BinReservationStatus.CONFIRMED));
    }

    @Test
    @DisplayName("null 目标态不抛异常，直接判否")
    void nullTargetIsRejected() {
        assertFalse(BinReservationStatus.ACTIVE.canTransitionTo(null));
    }

    @Test
    @DisplayName("隔离类 kind 只认 max_hold_until，常规 kind 认 expires_at")
    void kindDeterminesExpiryColumn() {
        assertTrue(BinReservationKind.QUARANTINE_HOLD.holdUntilOnly());
        assertTrue(BinReservationKind.RELOCATION_WAIT.holdUntilOnly());
        assertFalse(BinReservationKind.PUTAWAY.holdUntilOnly());
        assertFalse(BinReservationKind.CROSS_DOCK_BUFFER.holdUntilOnly());
        assertFalse(BinReservationKind.RELOCATION_DEST.holdUntilOnly());
    }
}
