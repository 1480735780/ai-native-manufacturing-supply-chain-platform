package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * 描述：TTL_RELEASE（有效期到期释放高门槛预留）的请求体。
 * </p>
 *
 * <p>
 * 同时实现两份范围契约：{@code S1ExecGrantRequestScope} 供切面比对票据的
 * warehouse / cus_codes / entity_ids，{@code S1IdempotencyRequestScope} 供幂等门闩
 * 计算请求指纹。指纹里**不放** reason 与时间戳——叙述不是身份，时间戳会让每次重试都变成新请求。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1TtlReleaseRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope {

    /** 仓库编码，必填。 */
    private String warehouse;

    /** 执行 ID，必填：幂等键与流水号都要落在一次具体执行上。 */
    private String executionId;

    /** 步骤序号，必填：幂等键 {execution_id}:{step_seq}。 */
    private Integer stepSeq;

    /** 库位编码，必填。 */
    private String locationCode;

    /** 托盘码，可空（空串表示无托盘）。 */
    private String palletId;

    /** 货主编码，必填。 */
    private String cusCode;

    /** 商品编码，必填。 */
    private String goodsId;

    /** 商品批次，可空。 */
    private String goodsBatch;

    /** 生产日期，可空。 */
    private String proData;

    /** 释放数量，必填且大于 0。 */
    private BigDecimal qty;

    /** 计量单位，必填：账本不允许同一主键下出现两种单位。 */
    private String baseUnit;

    /** 释放原因，业务可读，不参与指纹。 */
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
            throw new IllegalArgumentException("TTL_RELEASE 缺少 stepSeq：幂等键 {execution_id}:{step_seq} 需要请求体显式给出");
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

    /** 单货主单实体：给测试与日志用的可读形状。 */
    @Override
    public String toString() {
        return "S1TtlReleaseRequest{warehouse='" + warehouse + "', executionId='" + executionId
                + "', lot=" + Arrays.asList(locationCode, palletId, cusCode, goodsId, goodsBatch, proData)
                + ", qty=" + qty + ", baseUnit='" + baseUnit + "'}";
    }
}
