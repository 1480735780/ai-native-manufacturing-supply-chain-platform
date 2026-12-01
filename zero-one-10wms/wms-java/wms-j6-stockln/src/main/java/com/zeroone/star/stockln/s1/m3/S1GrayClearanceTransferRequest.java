package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 灰区清货转移请求（GRAY_CLEARANCE_TRANSFER）。
 *
 * <p>转移在账本上是两笔：源库位 {@code TRANSFER_OUT}（实物减少、占用同时吃掉），
 * 目标库位 {@code TRANSFER_IN}（实物增加）。两笔必须同事务，否则会出现
 * 「货已经从灰区出来、却没落到清货区」的悬空数量。
 */
public class S1GrayClearanceTransferRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope, Serializable {

    private static final long serialVersionUID = 1L;

    private String warehouse;
    private String executionId;
    private Integer stepSeq;
    private String fromLocationCode;
    private String toLocationCode;
    private String palletId;
    private String cusCode;
    private String goodsId;
    private String goodsBatch;
    private String proData;
    private BigDecimal qty;
    private String baseUnit;
    private String reason;

    public String getWarehouse() { return warehouse; }
    public void setWarehouse(String warehouse) { this.warehouse = warehouse; }
    public String getExecutionId() { return executionId; }
    public void setExecutionId(String executionId) { this.executionId = executionId; }
    public Integer getStepSeq() { return stepSeq; }
    public void setStepSeq(Integer stepSeq) { this.stepSeq = stepSeq; }
    public String getFromLocationCode() { return fromLocationCode; }
    public void setFromLocationCode(String fromLocationCode) { this.fromLocationCode = fromLocationCode; }
    public String getToLocationCode() { return toLocationCode; }
    public void setToLocationCode(String toLocationCode) { this.toLocationCode = toLocationCode; }
    public String getPalletId() { return palletId; }
    public void setPalletId(String palletId) { this.palletId = palletId; }
    public String getCusCode() { return cusCode; }
    public void setCusCode(String cusCode) { this.cusCode = cusCode; }
    public String getGoodsId() { return goodsId; }
    public void setGoodsId(String goodsId) { this.goodsId = goodsId; }
    public String getGoodsBatch() { return goodsBatch; }
    public void setGoodsBatch(String goodsBatch) { this.goodsBatch = goodsBatch; }
    public String getProData() { return proData; }
    public void setProData(String proData) { this.proData = proData; }
    public BigDecimal getQty() { return qty; }
    public void setQty(BigDecimal qty) { this.qty = qty; }
    public String getBaseUnit() { return baseUnit; }
    public void setBaseUnit(String baseUnit) { this.baseUnit = baseUnit; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    @Override
    public List<String> getCusCodes() {
        return cusCode == null ? Collections.emptyList() : Collections.singletonList(cusCode);
    }

    @Override
    public List<String> getEntityIds() {
        return executionId == null ? Collections.emptyList() : Collections.singletonList(executionId);
    }

    @Override
    public int idempotencyStepSeq() {
        if (stepSeq == null) {
            throw new IllegalArgumentException("GRAY_CLEARANCE_TRANSFER 缺少 stepSeq：幂等键需要请求体显式给出");
        }
        return stepSeq;
    }

    @Override
    public Map<String, Object> idempotencyScope() {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("warehouse", warehouse);
        scope.put("fromLocationCode", fromLocationCode);
        scope.put("toLocationCode", toLocationCode);
        scope.put("palletId", palletId);
        scope.put("cusCode", cusCode);
        scope.put("goodsId", goodsId);
        scope.put("goodsBatch", goodsBatch);
        scope.put("proData", proData);
        scope.put("qty", qty);
        return scope;
    }
}
