package com.zeroone.star.project.s2.reloc;

import java.math.BigDecimal;

/**
 * 建移库草稿的入参。所有业务校验集中在 {@link #validate()}，仓储只负责写。
 *
 * <p>草稿是「先占位、后下发」的两段式：下行单 {@code dst_reservation_id} 与等待单
 * {@code wait_reservation_id} 都由调用方（容量投影）先生成，所以这里要求两者都非空，
 * 以免草稿落在「已占位但没有任何预占凭据」的半截状态。</p>
 */
public final class RelocationDraftCommand {

    private final String draftId;
    private final String correlationId;
    private final String proposalId;
    private final String putawayTaskId;
    private final String warehouseCode;
    private final String srcLocationCode;
    private final String srcPalletId;
    private final String dstLocationCode;
    private final String cusCode;
    private final String goodsId;
    private final String goodsBatch;
    private final String proData;
    private final BigDecimal moveQty;
    private final String dstReservationId;
    private final String waitReservationId;

    private RelocationDraftCommand(Builder b) {
        this.draftId = trimToNull(b.draftId);
        this.correlationId = trimToNull(b.correlationId);
        this.proposalId = trimToNull(b.proposalId);
        this.putawayTaskId = trimToNull(b.putawayTaskId);
        this.warehouseCode = b.warehouseCode == null ? "W01" : b.warehouseCode.trim();
        this.srcLocationCode = trimToNull(b.srcLocationCode);
        this.srcPalletId = trimToNull(b.srcPalletId);
        this.dstLocationCode = trimToNull(b.dstLocationCode);
        this.cusCode = trimToNull(b.cusCode);
        this.goodsId = trimToNull(b.goodsId);
        this.goodsBatch = b.goodsBatch == null ? "" : b.goodsBatch.trim();
        this.proData = b.proData == null ? "" : b.proData.trim();
        this.moveQty = b.moveQty;
        this.dstReservationId = trimToNull(b.dstReservationId);
        this.waitReservationId = trimToNull(b.waitReservationId);
    }

    /** 建草稿前必须调用；任何缺失都按 400 抛出，不留给数据库违反 NOT NULL。 */
    public void validate() {
        require(draftId, "draftId");
        require(correlationId, "correlationId");
        require(proposalId, "proposalId");
        require(putawayTaskId, "putawayTaskId");
        require(warehouseCode, "warehouseCode");
        require(srcLocationCode, "srcLocationCode");
        require(srcPalletId, "srcPalletId");
        require(dstLocationCode, "dstLocationCode");
        require(cusCode, "cusCode");
        require(goodsId, "goodsId");
        require(dstReservationId, "dstReservationId");
        require(waitReservationId, "waitReservationId");
        if (moveQty == null || moveQty.signum() <= 0) {
            throw S2RelocException.badRequest("RELOCATION_QTY_INVALID",
                    "moveQty 必须为正数，实际=" + moveQty);
        }
    }

    private static void require(String value, String field) {
        if (value == null || value.isEmpty()) {
            throw S2RelocException.badRequest("RELOCATION_FIELD_MISSING", field + " 不能为空");
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public String draftId() {
        return draftId;
    }

    public String correlationId() {
        return correlationId;
    }

    public String proposalId() {
        return proposalId;
    }

    public String putawayTaskId() {
        return putawayTaskId;
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public String srcLocationCode() {
        return srcLocationCode;
    }

    public String srcPalletId() {
        return srcPalletId;
    }

    public String dstLocationCode() {
        return dstLocationCode;
    }

    public String cusCode() {
        return cusCode;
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

    public BigDecimal moveQty() {
        return moveQty;
    }

    public String dstReservationId() {
        return dstReservationId;
    }

    public String waitReservationId() {
        return waitReservationId;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String draftId;
        private String correlationId;
        private String proposalId;
        private String putawayTaskId;
        private String warehouseCode;
        private String srcLocationCode;
        private String srcPalletId;
        private String dstLocationCode;
        private String cusCode;
        private String goodsId;
        private String goodsBatch;
        private String proData;
        private BigDecimal moveQty;
        private String dstReservationId;
        private String waitReservationId;

        public Builder draftId(String value) {
            this.draftId = value;
            return this;
        }

        public Builder correlationId(String value) {
            this.correlationId = value;
            return this;
        }

        public Builder proposalId(String value) {
            this.proposalId = value;
            return this;
        }

        public Builder putawayTaskId(String value) {
            this.putawayTaskId = value;
            return this;
        }

        public Builder warehouseCode(String value) {
            this.warehouseCode = value;
            return this;
        }

        public Builder srcLocationCode(String value) {
            this.srcLocationCode = value;
            return this;
        }

        public Builder srcPalletId(String value) {
            this.srcPalletId = value;
            return this;
        }

        public Builder dstLocationCode(String value) {
            this.dstLocationCode = value;
            return this;
        }

        public Builder cusCode(String value) {
            this.cusCode = value;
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

        public Builder moveQty(BigDecimal value) {
            this.moveQty = value;
            return this;
        }

        public Builder dstReservationId(String value) {
            this.dstReservationId = value;
            return this;
        }

        public Builder waitReservationId(String value) {
            this.waitReservationId = value;
            return this;
        }

        public RelocationDraftCommand build() {
            return new RelocationDraftCommand(this);
        }
    }
}
