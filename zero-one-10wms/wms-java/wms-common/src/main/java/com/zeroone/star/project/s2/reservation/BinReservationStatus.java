package com.zeroone.star.project.s2.reservation;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 库位物理预占状态（S2-M0b）。
 *
 * <p>与 {@code wm_up_task} 的十字状态不同，这张表只描述「一个槽位被谁占着」，
 * 所以终态有四个：CONFIRMED（落位成功）、RELEASED（主动释放）、EXPIRED（超时回收）、
 * FAILED（容量判定拒绝）。</p>
 *
 * <p><b>跃迁表待业务签署</b>：本类只落了「哪些态算活跃」这一条硬约束，
 * 其余边按语义推导，签署前不得据此拒绝真实单据。</p>
 */
public enum BinReservationStatus {

    /** 已占位、等容量判定（不占容量，只占唯一槽位）。 */
    PENDING_CAPACITY,
    /** 容量判定通过，预占生效。 */
    ACTIVE,
    /** 上架/移库作业进行中。 */
    IN_PROGRESS,
    /** 落位确认，终态。 */
    CONFIRMED,
    /** 主动释放，终态。 */
    RELEASED,
    /** 超时回收，终态。 */
    EXPIRED,
    /** 容量判定拒绝或作业失败，终态。 */
    FAILED;

    private static final Set<BinReservationStatus> ACTIVE_STATES =
            Collections.unmodifiableSet(EnumSet.of(PENDING_CAPACITY, ACTIVE, IN_PROGRESS));

    private static final Set<BinReservationStatus> TERMINAL_STATES =
            Collections.unmodifiableSet(EnumSet.of(CONFIRMED, RELEASED, EXPIRED, FAILED));

    /** 活跃态：数据库生成列 {@code active_flag} 与之逐字对应，改这里必须同步改 DDL。 */
    public boolean active() {
        return ACTIVE_STATES.contains(this);
    }

    public boolean terminal() {
        return TERMINAL_STATES.contains(this);
    }

    /**
     * 能否从当前态走到 {@code target}。
     *
     * <p>三条硬规则：终态无出边、不能原地踏步、{@code PENDING_CAPACITY} 不能直达
     * {@code CONFIRMED}（容量判定与落位之间必须经过 ACTIVE/IN_PROGRESS）。</p>
     */
    public boolean canTransitionTo(BinReservationStatus target) {
        if (target == null || terminal() || target == this) {
            return false;
        }
        switch (this) {
            case PENDING_CAPACITY:
                return target == ACTIVE || target == FAILED || target == RELEASED || target == EXPIRED;
            case ACTIVE:
                return target == IN_PROGRESS || target == RELEASED || target == EXPIRED || target == FAILED;
            case IN_PROGRESS:
                return target == CONFIRMED || target == RELEASED || target == EXPIRED || target == FAILED;
            default:
                return false;
        }
    }

    /** 活跃态集合（只读）。 */
    public static Set<BinReservationStatus> activeStates() {
        return ACTIVE_STATES;
    }

    /** 终态集合（只读）。 */
    public static Set<BinReservationStatus> terminalStates() {
        return TERMINAL_STATES;
    }
}
