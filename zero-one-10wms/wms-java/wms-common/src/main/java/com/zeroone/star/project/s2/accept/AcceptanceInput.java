package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 一次到货验收的确定性输入（只放判定真正需要的字段）。
 *
 * <p>所有「缺失」都用 null 表示，不用魔法值；单位是否已归一由 {@link #unitNormalized()} 传入，
 * 未归一（空/未知/异单位）直接落 B-00，与 {@link UnitNormalizer} 的口径保持一致。</p>
 */
public final class AcceptanceInput {

    private final LocalDate proDate;
    private final LocalDate acceptanceDate;
    private final Integer shelfLifeDays;
    private final boolean goodsTempZoneConfigured;
    private final QcConclusion qcConclusion;
    private final boolean temperatureRequired;
    private final BigDecimal recDegCelsius;
    private final boolean unitNormalized;
    private final String targetMainChannel;

    private AcceptanceInput(Builder b) {
        this.proDate = b.proDate;
        this.acceptanceDate = b.acceptanceDate;
        this.shelfLifeDays = b.shelfLifeDays;
        this.goodsTempZoneConfigured = b.goodsTempZoneConfigured;
        this.qcConclusion = b.qcConclusion;
        this.temperatureRequired = b.temperatureRequired;
        this.recDegCelsius = b.recDegCelsius;
        this.unitNormalized = b.unitNormalized;
        this.targetMainChannel = b.targetMainChannel;
    }

    public static Builder builder() {
        return new Builder();
    }

    public LocalDate proDate() {
        return proDate;
    }

    public LocalDate acceptanceDate() {
        return acceptanceDate;
    }

    public Integer shelfLifeDays() {
        return shelfLifeDays;
    }

    public boolean goodsTempZoneConfigured() {
        return goodsTempZoneConfigured;
    }

    public QcConclusion qcConclusion() {
        return qcConclusion;
    }

    public boolean temperatureRequired() {
        return temperatureRequired;
    }

    public BigDecimal recDegCelsius() {
        return recDegCelsius;
    }

    public boolean unitNormalized() {
        return unitNormalized;
    }

    public String targetMainChannel() {
        return targetMainChannel;
    }

    /** 验收日与生产日的天数差；缺任一日返回 null。 */
    public Integer elapsedDays() {
        if (proDate == null || acceptanceDate == null) {
            return null;
        }
        return (int) java.time.temporal.ChronoUnit.DAYS.between(proDate, acceptanceDate);
    }

    public static final class Builder {
        private LocalDate proDate;
        private LocalDate acceptanceDate;
        private Integer shelfLifeDays;
        private boolean goodsTempZoneConfigured = true;
        private QcConclusion qcConclusion;
        private boolean temperatureRequired;
        private BigDecimal recDegCelsius;
        private boolean unitNormalized = true;
        private String targetMainChannel;

        public Builder proDate(LocalDate value) {
            this.proDate = value;
            return this;
        }

        public Builder acceptanceDate(LocalDate value) {
            this.acceptanceDate = value;
            return this;
        }

        public Builder shelfLifeDays(Integer value) {
            this.shelfLifeDays = value;
            return this;
        }

        public Builder goodsTempZoneConfigured(boolean value) {
            this.goodsTempZoneConfigured = value;
            return this;
        }

        public Builder qcConclusion(QcConclusion value) {
            this.qcConclusion = value;
            return this;
        }

        public Builder temperatureRequired(boolean value) {
            this.temperatureRequired = value;
            return this;
        }

        public Builder recDegCelsius(BigDecimal value) {
            this.recDegCelsius = value;
            return this;
        }

        public Builder unitNormalized(boolean value) {
            this.unitNormalized = value;
            return this;
        }

        public Builder targetMainChannel(String value) {
            this.targetMainChannel = value;
            return this;
        }

        public AcceptanceInput build() {
            return new AcceptanceInput(this);
        }
    }
}
