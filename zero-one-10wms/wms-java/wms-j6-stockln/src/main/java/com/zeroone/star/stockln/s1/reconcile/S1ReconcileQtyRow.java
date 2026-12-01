package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：对账两侧按 (客户, 储位) 聚合的单值数量行
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileQtyRow implements Serializable {

    private static final long serialVersionUID = 1L;

    private String cusCode;
    private String locationCode;
    private BigDecimal qty;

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

    public BigDecimal getQty() {
        return qty;
    }

    public void setQty(BigDecimal qty) {
        this.qty = qty;
    }
}
