package com.zeroone.star.project.s2.anomaly;

import java.math.BigDecimal;

/** {@code wm_s2_legacy_up_anomaly} 的一行回读结果（只读，给测试与人工裁定台用）。 */
public final class AnomalyRow {

    private final String inQmIId;
    private final String anomalyType;
    private final String rawBaseGoodscount;
    private final int upRowCount;
    private final BigDecimal sumUpBaseQty;
    private final String binSta;
    private final boolean resolved;

    public AnomalyRow(String inQmIId, String anomalyType, String rawBaseGoodscount,
                      int upRowCount, BigDecimal sumUpBaseQty, String binSta, boolean resolved) {
        this.inQmIId = inQmIId;
        this.anomalyType = anomalyType;
        this.rawBaseGoodscount = rawBaseGoodscount;
        this.upRowCount = upRowCount;
        this.sumUpBaseQty = sumUpBaseQty;
        this.binSta = binSta;
        this.resolved = resolved;
    }

    public String inQmIId() {
        return inQmIId;
    }

    public String anomalyType() {
        return anomalyType;
    }

    public String rawBaseGoodscount() {
        return rawBaseGoodscount;
    }

    public int upRowCount() {
        return upRowCount;
    }

    public BigDecimal sumUpBaseQty() {
        return sumUpBaseQty;
    }

    public String binSta() {
        return binSta;
    }

    public boolean resolved() {
        return resolved;
    }

    @Override
    public String toString() {
        return "AnomalyRow{" + inQmIId + ", " + anomalyType + ", raw=" + rawBaseGoodscount
                + ", upRows=" + upRowCount + ", sumUp=" + sumUpBaseQty
                + ", binSta=" + binSta + ", resolved=" + resolved + '}';
    }
}
