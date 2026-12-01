package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：守恒自检命中的一行（占用超过实物，或在途桶出现占用）
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileConservationRow implements Serializable {

    private static final long serialVersionUID = 1L;

    private String cusCode;
    private String locationCode;
    private String palletId;
    private String goodsId;
    private String goodsBatch;
    private String proData;
    private String storageBucket;
    private BigDecimal physicalQty;
    private BigDecimal occupiedQty;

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

    public String getGoodsBatch() {
        return goodsBatch;
    }

    public void setGoodsBatch(String goodsBatch) {
        this.goodsBatch = goodsBatch;
    }

    public String getProData() {
        return proData;
    }

    public void setProData(String proData) {
        this.proData = proData;
    }

    public String getStorageBucket() {
        return storageBucket;
    }

    public void setStorageBucket(String storageBucket) {
        this.storageBucket = storageBucket;
    }

    public BigDecimal getPhysicalQty() {
        return physicalQty;
    }

    public void setPhysicalQty(BigDecimal physicalQty) {
        this.physicalQty = physicalQty;
    }

    public BigDecimal getOccupiedQty() {
        return occupiedQty;
    }

    public void setOccupiedQty(BigDecimal occupiedQty) {
        this.occupiedQty = occupiedQty;
    }
}
