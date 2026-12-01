package com.zeroone.star.outgoodsmanage.s1.exec;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

/**
 * <p>
 * 描述：{@code s1_outsource_dispatch} 的一行（外包派工台账）
 * </p>
 *
 * <p>
 * 字段与表列一一对应，不做任何派生计算：{@code estimatedCost} 也落库而不是每次读时现算，
 * 因为单价会变、时长会改，事后对账必须能回答「当时按什么价算的」。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1OutsourceDispatchRow implements Serializable {

    private static final long serialVersionUID = 1L;

    private String dispatchId;

    private String executionId;

    private String warehouseCode;

    private String waveId;

    private Integer headcount;

    private BigDecimal durationHours;

    private BigDecimal unitPrice;

    private BigDecimal estimatedCost;

    private String status;

    private String createdBy;

    private Date createdAt;

    public String getDispatchId() {
        return dispatchId;
    }

    public void setDispatchId(String dispatchId) {
        this.dispatchId = dispatchId;
    }

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getWaveId() {
        return waveId;
    }

    public void setWaveId(String waveId) {
        this.waveId = waveId;
    }

    public Integer getHeadcount() {
        return headcount;
    }

    public void setHeadcount(Integer headcount) {
        this.headcount = headcount;
    }

    public BigDecimal getDurationHours() {
        return durationHours;
    }

    public void setDurationHours(BigDecimal durationHours) {
        this.durationHours = durationHours;
    }

    public BigDecimal getUnitPrice() {
        return unitPrice;
    }

    public void setUnitPrice(BigDecimal unitPrice) {
        this.unitPrice = unitPrice;
    }

    public BigDecimal getEstimatedCost() {
        return estimatedCost;
    }

    public void setEstimatedCost(BigDecimal estimatedCost) {
        this.estimatedCost = estimatedCost;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Date getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Date createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "S1OutsourceDispatchRow{dispatchId=" + dispatchId
                + ", executionId=" + executionId
                + ", warehouseCode=" + warehouseCode
                + ", waveId=" + waveId
                + ", headcount=" + headcount
                + ", durationHours=" + durationHours
                + ", unitPrice=" + unitPrice
                + ", estimatedCost=" + estimatedCost
                + ", status=" + status
                + ", createdBy=" + createdBy + '}';
    }
}
