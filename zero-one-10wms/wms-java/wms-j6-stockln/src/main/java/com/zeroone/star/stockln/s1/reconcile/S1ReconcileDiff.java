package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：对账差异条目（差异清单 / 人工修复单共用同一结构）
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileDiff implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * RECON_1：账本与业务真账在同一 (客户, 储位) 上的数量对不上。
     */
    public static final String REASON_ON_HAND_DRIFT = "RECON1_ON_HAND_DRIFT";

    /**
     * RECON_3：账本在途与业务在途对不上。
     */
    public static final String REASON_IN_TRANSIT_DRIFT = "RECON3_IN_TRANSIT_DRIFT";

    /**
     * 守恒自检：占用超过实物，或在途桶出现占用。
     */
    public static final String REASON_CONSERVATION = "RECON4_CONSERVATION";

    /**
     * RECON_2：单位换算旁路命中，需要人工修复单。
     */
    public static final String REASON_UNIT_MISMATCH = "RECON2_UNIT_MISMATCH";

    private String reason;
    private String cusCode;
    private String locationCode;
    private String palletId;
    private String goodsId;
    private BigDecimal ledgerQty;
    private BigDecimal businessQty;
    private BigDecimal diffQty;
    private String detail;

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getCusCode() {
        return cusCode;
    }

    public void setCusCode(String cusCode) {
        this.cusCode = cusCode;
    }

    public String getLocationCode() {
        return locationCode;
    }

    public void setLocationCode(String locationCode) {
        this.locationCode = locationCode;
    }

    public String getPalletId() {
        return palletId;
    }

    public void setPalletId(String palletId) {
        this.palletId = palletId;
    }

    public String getGoodsId() {
        return goodsId;
    }

    public void setGoodsId(String goodsId) {
        this.goodsId = goodsId;
    }

    public BigDecimal getLedgerQty() {
        return ledgerQty;
    }

    public void setLedgerQty(BigDecimal ledgerQty) {
        this.ledgerQty = ledgerQty;
    }

    public BigDecimal getBusinessQty() {
        return businessQty;
    }

    public void setBusinessQty(BigDecimal businessQty) {
        this.businessQty = businessQty;
    }

    public BigDecimal getDiffQty() {
        return diffQty;
    }

    public void setDiffQty(BigDecimal diffQty) {
        this.diffQty = diffQty;
    }

    public String getDetail() {
        return detail;
    }

    public void setDetail(String detail) {
        this.detail = detail;
    }
}
