package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：RECON_2 单位换算旁路扫描命中的一行
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileUnitRow implements Serializable {

    private static final long serialVersionUID = 1L;

    private String locationCode;
    private String palletId;
    private String cusCode;
    private String goodsId;
    private BigDecimal goodsQua;
    private BigDecimal baseGoodscount;
    private String baseUnit;
    private BigDecimal chlShl;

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

    public String getCusCode() {
        return cusCode;
    }

    public void setCusCode(String cusCode) {
        this.cusCode = cusCode;
    }

    public String getGoodsId() {
        return goodsId;
    }

    public void setGoodsId(String goodsId) {
        this.goodsId = goodsId;
    }

    public BigDecimal getGoodsQua() {
        return goodsQua;
    }

    public void setGoodsQua(BigDecimal goodsQua) {
        this.goodsQua = goodsQua;
    }

    public BigDecimal getBaseGoodscount() {
        return baseGoodscount;
    }

    public void setBaseGoodscount(BigDecimal baseGoodscount) {
        this.baseGoodscount = baseGoodscount;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public void setBaseUnit(String baseUnit) {
        this.baseUnit = baseUnit;
    }

    public BigDecimal getChlShl() {
        return chlShl;
    }

    public void setChlShl(BigDecimal chlShl) {
        this.chlShl = chlShl;
    }

    /**
     * 按判定式推出来的应有数量：{@code goods_qua * chl_shl}。
     */
    public BigDecimal expectedQty() {
        BigDecimal qua = goodsQua == null ? BigDecimal.ZERO : goodsQua;
        BigDecimal factor = chlShl == null ? BigDecimal.ONE : chlShl;
        return qua.multiply(factor);
    }
}
