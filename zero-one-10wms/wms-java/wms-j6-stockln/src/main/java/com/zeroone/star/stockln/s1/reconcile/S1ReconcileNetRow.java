package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：账本侧按 (客户, 储位) 聚合的数量行
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileNetRow implements Serializable {

    private static final long serialVersionUID = 1L;

    private String cusCode;
    private String locationCode;
    private BigDecimal physicalQty;
    private BigDecimal allocatedQty;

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

    public BigDecimal getPhysicalQty() {
        return physicalQty;
    }

    public void setPhysicalQty(BigDecimal physicalQty) {
        this.physicalQty = physicalQty;
    }

    public BigDecimal getAllocatedQty() {
        return allocatedQty;
    }

    public void setAllocatedQty(BigDecimal allocatedQty) {
        this.allocatedQty = allocatedQty;
    }

    /**
     * 净可用量 = 实物量 - 占用量。
     */
    public BigDecimal netQty() {
        BigDecimal physical = physicalQty == null ? BigDecimal.ZERO : physicalQty;
        BigDecimal allocated = allocatedQty == null ? BigDecimal.ZERO : allocatedQty;
        return physical.subtract(allocated);
    }
}
