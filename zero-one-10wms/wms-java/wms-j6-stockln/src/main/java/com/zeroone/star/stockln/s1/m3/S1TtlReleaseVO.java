package com.zeroone.star.stockln.s1.m3;

/**
 * <p>
 * 描述：TTL_RELEASE 的响应体。
 * </p>
 *
 * <p>
 * {@code executed} 与 {@code dryRun} 分开：dry-run 下也能算出「本该释放多少」，
 * 但一行业务数据都没动。把「已受理」读成「已执行」是这类端点最容易被误读的地方。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1TtlReleaseVO {

    private String actionCode;
    private String executionId;
    private String jti;
    private String warehouse;
    private String idempotencyKey;
    private String baseUnit;
    private String releasedQty;
    private String stage;
    private String message;
    private long ledgerId;
    private boolean replayed;
    private boolean executed;
    private boolean dryRun;

    public String getActionCode() {
        return actionCode;
    }

    public void setActionCode(String actionCode) {
        this.actionCode = actionCode;
    }

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public String getJti() {
        return jti;
    }

    public void setJti(String jti) {
        this.jti = jti;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public void setBaseUnit(String baseUnit) {
        this.baseUnit = baseUnit;
    }

    public String getReleasedQty() {
        return releasedQty;
    }

    public void setReleasedQty(String releasedQty) {
        this.releasedQty = releasedQty;
    }

    public String getStage() {
        return stage;
    }

    public void setStage(String stage) {
        this.stage = stage;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public long getLedgerId() {
        return ledgerId;
    }

    public void setLedgerId(long ledgerId) {
        this.ledgerId = ledgerId;
    }

    public boolean isReplayed() {
        return replayed;
    }

    public void setReplayed(boolean replayed) {
        this.replayed = replayed;
    }

    public boolean isExecuted() {
        return executed;
    }

    public void setExecuted(boolean executed) {
        this.executed = executed;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }
}
