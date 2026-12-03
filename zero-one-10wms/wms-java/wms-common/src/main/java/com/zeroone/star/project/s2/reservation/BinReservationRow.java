package com.zeroone.star.project.s2.reservation;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 从 {@code wm_bin_reservation} 读回的一行（S2-M0b）。
 *
 * <p>只用于测试断言与排障读模型：业务写路径不回读整行，
 * 否则一次预占要多一次往返，而唯一键已经把重复挡住了。</p>
 */
public final class BinReservationRow {

    private final String id;
    private final String holderId;
    private final BinReservationKind kind;
    private final BinReservationStatus status;
    private final String warehouseCode;
    private final String locationCode;
    private final String palletId;
    private final BigDecimal qty;
    private final int palletCount;
    private final long version;
    private final LocalDateTime expiresAt;
    private final LocalDateTime maxHoldUntil;
    private final String reservedBy;
    private final LocalDateTime createdAt;

    public BinReservationRow(String id,
                             String holderId,
                             BinReservationKind kind,
                             BinReservationStatus status,
                             String warehouseCode,
                             String locationCode,
                             String palletId,
                             BigDecimal qty,
                             int palletCount,
                             long version,
                             LocalDateTime expiresAt,
                             LocalDateTime maxHoldUntil,
                             String reservedBy,
                             LocalDateTime createdAt) {
        this.id = id;
        this.holderId = holderId;
        this.kind = kind;
        this.status = status;
        this.warehouseCode = warehouseCode;
        this.locationCode = locationCode;
        this.palletId = palletId;
        this.qty = qty;
        this.palletCount = palletCount;
        this.version = version;
        this.expiresAt = expiresAt;
        this.maxHoldUntil = maxHoldUntil;
        this.reservedBy = reservedBy;
        this.createdAt = createdAt;
    }

    public String id() {
        return id;
    }

    public String holderId() {
        return holderId;
    }

    public BinReservationKind kind() {
        return kind;
    }

    public BinReservationStatus status() {
        return status;
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public String locationCode() {
        return locationCode;
    }

    public String palletId() {
        return palletId;
    }

    public BigDecimal qty() {
        return qty;
    }

    public int palletCount() {
        return palletCount;
    }

    public long version() {
        return version;
    }

    public LocalDateTime expiresAt() {
        return expiresAt;
    }

    public LocalDateTime maxHoldUntil() {
        return maxHoldUntil;
    }

    public String reservedBy() {
        return reservedBy;
    }

    public LocalDateTime createdAt() {
        return createdAt;
    }

    @Override
    public String toString() {
        return "BinReservationRow{" + id + ", " + kind + ", " + status
                + ", " + warehouseCode + "/" + locationCode + "/" + palletId
                + ", v=" + version + "}";
    }
}
