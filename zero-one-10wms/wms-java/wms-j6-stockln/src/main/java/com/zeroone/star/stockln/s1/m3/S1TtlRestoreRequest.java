package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * 描述：TTL_RESTORE（归还促销锁）的请求体。
 * </p>
 *
 * <p>
 * 与 {@link S1TtlPromoLockRequest} 字段相同但**是另一个类**：两者的幂等键、动作码、终点
 * 全部不同，共用一个类会让「我到底在锁还是在还」只能靠日志区分。字段相同是巧合，不是关系。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1TtlRestoreRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope {

    private String warehouse;

    private String executionId;

    private Integer stepSeq;

    private String locationCode;

    private String palletId;

    private String cusCode;

    private String goodsId;

    private String goodsBatch;

    private String proData;

    private BigDecimal qty;

    private String baseUnit;

    private String reason;

    @Override
    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public Integer getStepSeq() {
        return stepSeq;
    }

    public void setStepSeq(Integer stepSeq) {
        this.stepSeq = stepSeq;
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

    public BigDecimal getQty() {
        return qty;
    }

    public void setQty(BigDecimal qty) {
        this.qty = qty;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public void setBaseUnit(String baseUnit) {
        this.baseUnit = baseUnit;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    @Override
    public List<String> getCusCodes() {
        return cusCode == null ? Collections.<String>emptyList() : Collections.singletonList(cusCode);
    }

    @Override
    public List<String> getEntityIds() {
        return executionId == null ? Collections.<String>emptyList() : Collections.singletonList(executionId);
    }

    @Override
    public int idempotencyStepSeq() {
        if (stepSeq == null) {
            throw new IllegalArgumentException("TTL_RESTORE 缺少 stepSeq：幂等键 {execution_id}:{step_seq} 需要请求体显式给出");
        }
        return stepSeq;
    }

    @Override
    public Map<String, Object> idempotencyScope() {
        Map<String, Object> scope = new LinkedHashMap<String, Object>();
        scope.put("warehouse", warehouse);
        scope.put("executionId", executionId);
        scope.put("locationCode", locationCode);
        scope.put("palletId", palletId);
        scope.put("cusCode", cusCode);
        scope.put("goodsId", goodsId);
        scope.put("goodsBatch", goodsBatch);
        scope.put("proData", proData);
        scope.put("qty", qty == null ? null : qty.stripTrailingZeros().toPlainString());
        scope.put("baseUnit", baseUnit);
        return scope;
    }
}
