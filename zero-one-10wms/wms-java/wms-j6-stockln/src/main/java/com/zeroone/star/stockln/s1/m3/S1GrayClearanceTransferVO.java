package com.zeroone.star.stockln.s1.m3;

/** 灰区清货转移的回执。`executed` 与 `dryRun` 分开，避免把「已受理」读成「已执行」。 */
public class S1GrayClearanceTransferVO {

    private String actionCode;
    private String executionId;
    private String jti;
    private String warehouse;
    private String idempotencyKey;
    private String baseUnit;
    private java.math.BigDecimal movedQty;
    private String fromLocationCode;
    private String toLocationCode;
    private String stage;
    private String ledgerId;
    private boolean replayed;
    private boolean executed;
    private boolean dryRun;
    private String message;

    public String getActionCode() { return actionCode; }
    public void setActionCode(String actionCode) { this.actionCode = actionCode; }
    public String getExecutionId() { return executionId; }
    public void setExecutionId(String executionId) { this.executionId = executionId; }
    public String getJti() { return jti; }
    public void setJti(String jti) { this.jti = jti; }
    public String getWarehouse() { return warehouse; }
    public void setWarehouse(String warehouse) { this.warehouse = warehouse; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getBaseUnit() { return baseUnit; }
    public void setBaseUnit(String baseUnit) { this.baseUnit = baseUnit; }
    public java.math.BigDecimal getMovedQty() { return movedQty; }
    public void setMovedQty(java.math.BigDecimal movedQty) { this.movedQty = movedQty; }
    public String getFromLocationCode() { return fromLocationCode; }
    public void setFromLocationCode(String fromLocationCode) { this.fromLocationCode = fromLocationCode; }
    public String getToLocationCode() { return toLocationCode; }
    public void setToLocationCode(String toLocationCode) { this.toLocationCode = toLocationCode; }
    public String getStage() { return stage; }
    public void setStage(String stage) { this.stage = stage; }
    public String getLedgerId() { return ledgerId; }
    public void setLedgerId(String ledgerId) { this.ledgerId = ledgerId; }
    public boolean isReplayed() { return replayed; }
    public void setReplayed(boolean replayed) { this.replayed = replayed; }
    public boolean isExecuted() { return executed; }
    public void setExecuted(boolean executed) { this.executed = executed; }
    public boolean isDryRun() { return dryRun; }
    public void setDryRun(boolean dryRun) { this.dryRun = dryRun; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
}
