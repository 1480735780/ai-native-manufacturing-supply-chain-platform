package com.zeroone.star.project.s1.ledger;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * <p>
 * 描述：{@code s1_stock_reservation_ledger} 一行流水
 * </p>
 *
 * <p>
 * 流水**只追加**：对账发现问题时追加一条 {@code RECONCILE_FIX}，
 * 绝不 UPDATE 老流水——历史是审计对象，改历史等于毁灭证据。
 * </p>
 *
 * <p>
 * {@code biz_idem_key} 上的唯一键是跨事务幂等的最后一道闸：
 * 即使两个事务同时通过了前置查询，也只有一条能插进去，另一条会拿到唯一键冲突并被识别为重放。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1LedgerRecord {

    private Long ledgerId;
    private String bizIdemKey;
    private String executionId;
    private String orderId;

    private String warehouseCode;
    private String storageBucket;
    private String locationCode;
    private String palletId;
    private String cusCode;
    private String goodsId;
    private String goodsBatch;
    private String proData;

    private String channelCode;
    private String opType;
    private BigDecimal deltaQty;
    private String baseUnit;
    private String operatorId;
    private LocalDateTime createdAt;

    /**
     * 由命令 + 已定稿的余额行拼出一条流水（数量用命令的原始带符号值）。
     */
    public static S1LedgerRecord of(S1LedgerCommand cmd, String operatorId) {
        S1LotKey key = cmd.getKey();
        S1LedgerRecord record = new S1LedgerRecord();
        record.setBizIdemKey(cmd.getBizIdemKey());
        record.setExecutionId(cmd.getExecutionId());
        record.setOrderId(cmd.getOrderId());
        record.setWarehouseCode(key.getWarehouseCode());
        record.setStorageBucket(key.getStorageBucket());
        record.setLocationCode(key.getLocationCode());
        record.setPalletId(key.getPalletId());
        record.setCusCode(key.getCusCode());
        record.setGoodsId(key.getGoodsId());
        record.setGoodsBatch(key.getGoodsBatch());
        record.setProData(key.getProData());
        record.setChannelCode(cmd.getChannelCode());
        record.setOpType(cmd.getOp().name());
        record.setDeltaQty(cmd.getQty());
        record.setBaseUnit(cmd.getBaseUnit());
        record.setOperatorId(operatorId);
        return record;
    }

    public Long getLedgerId() {
        return ledgerId;
    }

    public void setLedgerId(Long ledgerId) {
        this.ledgerId = ledgerId;
    }

    public String getBizIdemKey() {
        return bizIdemKey;
    }

    public void setBizIdemKey(String bizIdemKey) {
        this.bizIdemKey = bizIdemKey;
    }

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getStorageBucket() {
        return storageBucket;
    }

    public void setStorageBucket(String storageBucket) {
        this.storageBucket = storageBucket;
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

    public String getChannelCode() {
        return channelCode;
    }

    public void setChannelCode(String channelCode) {
        this.channelCode = channelCode;
    }

    public String getOpType() {
        return opType;
    }

    public void setOpType(String opType) {
        this.opType = opType;
    }

    public BigDecimal getDeltaQty() {
        return deltaQty;
    }

    public void setDeltaQty(BigDecimal deltaQty) {
        this.deltaQty = deltaQty;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public void setBaseUnit(String baseUnit) {
        this.baseUnit = baseUnit;
    }

    public String getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(String operatorId) {
        this.operatorId = operatorId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
