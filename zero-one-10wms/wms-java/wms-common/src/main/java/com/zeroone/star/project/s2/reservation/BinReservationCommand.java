package com.zeroone.star.project.s2.reservation;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 一次预占请求（S2-M0b）。不可变，构造即校验。
 *
 * <p>默认值刻意贴合 DDL：{@code warehouse_code} 默认 W01、{@code pallet_id} 默认空串
 * （空串表示整位占用，与「一托一位」不冲突）、{@code pallet_count} 默认 1。</p>
 */
public final class BinReservationCommand {

    private final String holderId;
    private final BinReservationKind kind;
    private final String warehouseCode;
    private final String locationCode;
    private final String cusCode;
    private final String palletId;
    private final String goodsId;
    private final String goodsBatch;
    private final String proData;
    private final BigDecimal qty;
    private final int palletCount;
    private final BigDecimal volumeCm3;
    private final BigDecimal weightKg;
    private final String reservedBy;
    private final LocalDateTime expiresAt;
    private final LocalDateTime maxHoldUntil;

    private BinReservationCommand(Builder builder) {
        this.holderId = trim(builder.holderId);
        this.kind = builder.kind == null ? BinReservationKind.PUTAWAY : builder.kind;
        this.warehouseCode = defaultIfBlank(builder.warehouseCode, "W01");
        this.locationCode = trim(builder.locationCode);
        this.cusCode = trim(builder.cusCode);
        this.palletId = builder.palletId == null ? "" : builder.palletId.trim();
        this.goodsId = trim(builder.goodsId);
        this.goodsBatch = builder.goodsBatch == null ? "" : builder.goodsBatch.trim();
        this.proData = builder.proData == null ? "" : builder.proData.trim();
        this.qty = builder.qty;
        this.palletCount = builder.palletCount;
        this.volumeCm3 = builder.volumeCm3 == null ? BigDecimal.ZERO : builder.volumeCm3;
        this.weightKg = builder.weightKg == null ? BigDecimal.ZERO : builder.weightKg;
        this.reservedBy = trim(builder.reservedBy);
        this.expiresAt = builder.expiresAt;
        this.maxHoldUntil = builder.maxHoldUntil;
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    /** 构造后必调：把「缺字段」「数量非正」「到期早于现在」挡在入库之前。 */
    public void validate(LocalDateTime now) {
        require(holderId, "HOLDER_REQUIRED", "holder_id 不能为空");
        require(locationCode, "LOCATION_REQUIRED", "location_code 不能为空");
        require(cusCode, "CUS_REQUIRED", "cus_code 不能为空");
        require(goodsId, "GOODS_REQUIRED", "goods_id 不能为空");
        require(reservedBy, "RESERVED_BY_REQUIRED", "reserved_by 不能为空");
        if (qty == null || qty.signum() <= 0) {
            throw S2BinReservationException.badRequest("QTY_NOT_POSITIVE", "qty 必须为正数");
        }
        if (palletCount <= 0) {
            throw S2BinReservationException.badRequest("PALLET_COUNT_NOT_POSITIVE", "pallet_count 必须为正数");
        }
        if (expiresAt == null) {
            throw S2BinReservationException.badRequest("EXPIRES_AT_REQUIRED", "expires_at 不能为空");
        }
        if (maxHoldUntil == null) {
            // DDL 里 max_hold_until 是 NOT NULL；常规 kind 也得写值，只是不参与判定。
            throw S2BinReservationException.badRequest("MAX_HOLD_UNTIL_REQUIRED", "max_hold_until 不能为空");
        }
        if (now != null && expiresAt.isBefore(now)) {
            throw S2BinReservationException.badRequest("EXPIRES_AT_IN_PAST", "expires_at 早于当前时间");
        }
        if (now != null && maxHoldUntil.isBefore(now)) {
            throw S2BinReservationException.badRequest("MAX_HOLD_IN_PAST", "max_hold_until 早于当前时间");
        }
        if (kind.holdUntilOnly() && !maxHoldUntil.equals(expiresAt)) {
            // 隔离/移库等待类只认 max_hold_until，两列必须同值，否则同一行有两个「到期时间」。
            throw S2BinReservationException.badRequest("HOLD_UNTIL_MISMATCH",
                    "隔离/移库等待类的 expires_at 必须等于 max_hold_until");
        }
    }

    private static void require(String value, String code, String message) {
        if (value == null || value.isEmpty()) {
            throw S2BinReservationException.badRequest(code, message);
        }
    }

    public String holderId() {
        return holderId;
    }

    public BinReservationKind kind() {
        return kind;
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public String locationCode() {
        return locationCode;
    }

    public String cusCode() {
        return cusCode;
    }

    public String palletId() {
        return palletId;
    }

    public String goodsId() {
        return goodsId;
    }

    public String goodsBatch() {
        return goodsBatch;
    }

    public String proData() {
        return proData;
    }

    public BigDecimal qty() {
        return qty;
    }

    public int palletCount() {
        return palletCount;
    }

    public BigDecimal volumeCm3() {
        return volumeCm3;
    }

    public BigDecimal weightKg() {
        return weightKg;
    }

    public String reservedBy() {
        return reservedBy;
    }

    public LocalDateTime expiresAt() {
        return expiresAt;
    }

    public LocalDateTime maxHoldUntil() {
        return maxHoldUntil;
    }

    /** 槽位指纹：日志与冲突信息用，不含敏感字段。 */
    public String slot() {
        return warehouseCode + "/" + locationCode + "/" + (palletId.isEmpty() ? "-" : palletId)
                + "/" + kind.name();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 最小 builder：字段多且大多有默认值，用构造器参数会排不清。 */
    public static final class Builder {
        private String holderId;
        private BinReservationKind kind = BinReservationKind.PUTAWAY;
        private String warehouseCode = "W01";
        private String locationCode;
        private String cusCode;
        private String palletId = "";
        private String goodsId;
        private String goodsBatch = "";
        private String proData = "";
        private BigDecimal qty;
        private int palletCount = 1;
        private BigDecimal volumeCm3 = BigDecimal.ZERO;
        private BigDecimal weightKg = BigDecimal.ZERO;
        private String reservedBy;
        private LocalDateTime expiresAt;
        private LocalDateTime maxHoldUntil;

        public Builder holderId(String value) {
            this.holderId = value;
            return this;
        }

        public Builder kind(BinReservationKind value) {
            this.kind = value;
            return this;
        }

        public Builder warehouseCode(String value) {
            this.warehouseCode = value;
            return this;
        }

        public Builder locationCode(String value) {
            this.locationCode = value;
            return this;
        }

        public Builder cusCode(String value) {
            this.cusCode = value;
            return this;
        }

        public Builder palletId(String value) {
            this.palletId = value;
            return this;
        }

        public Builder goodsId(String value) {
            this.goodsId = value;
            return this;
        }

        public Builder goodsBatch(String value) {
            this.goodsBatch = value;
            return this;
        }

        public Builder proData(String value) {
            this.proData = value;
            return this;
        }

        public Builder qty(BigDecimal value) {
            this.qty = value;
            return this;
        }

        public Builder palletCount(int value) {
            this.palletCount = value;
            return this;
        }

        public Builder volumeCm3(BigDecimal value) {
            this.volumeCm3 = value;
            return this;
        }

        public Builder weightKg(BigDecimal value) {
            this.weightKg = value;
            return this;
        }

        public Builder reservedBy(String value) {
            this.reservedBy = value;
            return this;
        }

        public Builder expiresAt(LocalDateTime value) {
            this.expiresAt = value;
            return this;
        }

        public Builder maxHoldUntil(LocalDateTime value) {
            this.maxHoldUntil = value;
            return this;
        }

        public BinReservationCommand build() {
            return new BinReservationCommand(this);
        }
    }
}
