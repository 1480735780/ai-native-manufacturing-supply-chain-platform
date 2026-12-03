package com.zeroone.star.project.s2.reservation;

/**
 * 预占用途（S2-M0b）。
 *
 * <p>这张表同时承载「上架占位」和「异常隔离占位」两类语义，两者的到期规则不同：
 * 常规预占到 {@code expires_at} 就回收；隔离类（{@code QUARANTINE_HOLD}）与
 * 移库等待类（{@code RELOCATION_WAIT}）必须先到 {@code max_hold_until} 才算过期，
 * 否则会把还在处置中的货当成可上架。</p>
 *
 * <p>文档原话：「扫描必须按 reservation_kind 选列，严禁只扫 expires_at」。</p>
 */
public enum BinReservationKind {

    /** 上架预占：入库任务拿到库位后占位。 */
    PUTAWAY(false),
    /** 越库缓冲位：到货即走，暂存月台或缓冲位。 */
    CROSS_DOCK_BUFFER(false),
    /** 隔离保留：质检/异常货占用，到期只认 max_hold_until。 */
    QUARANTINE_HOLD(true),
    /** 移库目标位预占。 */
    RELOCATION_DEST(false),
    /** 移库等待（在途占位），到期只认 max_hold_until。 */
    RELOCATION_WAIT(true);

    private final boolean holdUntilOnly;

    BinReservationKind(boolean holdUntilOnly) {
        this.holdUntilOnly = holdUntilOnly;
    }

    /**
     * 到期判定是否只看 {@code max_hold_until}。
     *
     * <p>{@code true} 的 kind 在扫描时忽略 {@code expires_at}；{@code false} 的 kind
     * 以 {@code expires_at} 为准。DDL 里 {@code max_hold_until} 是 NOT NULL，
     * 常规 kind 也写值，但那个值不参与判定。</p>
     */
    public boolean holdUntilOnly() {
        return holdUntilOnly;
    }
}
