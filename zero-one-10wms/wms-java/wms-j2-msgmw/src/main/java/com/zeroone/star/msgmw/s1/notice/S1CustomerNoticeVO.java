package com.zeroone.star.msgmw.s1.notice;

/**
 * <p>
 * 描述：CUSTOMER_NOTICE 的响应体。
 * </p>
 *
 * <p>
 * 三个布尔字段刻意分开：{@code executed} 表示「这次真的落了一行」，
 * {@code dryRun} 表示「开关关着、只算了会落成什么」，{@code deduped} 表示
 * 「24 小时窗口里已经有同一客户的同一波次通知，本次没有新增」。
 * 把 deduped 读成 executed 会让运维以为「又发了一次」，反过来更糟。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1CustomerNoticeVO {

    private String actionCode;
    private String executionId;
    private String jti;
    private String warehouse;
    private String cusCode;
    private String outboxId;
    private String status;
    private String dedupeWindowKey;
    private String idempotencyKey;
    private String stage;
    private boolean deduped;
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

    public String getCusCode() {
        return cusCode;
    }

    public void setCusCode(String cusCode) {
        this.cusCode = cusCode;
    }

    public String getOutboxId() {
        return outboxId;
    }

    public void setOutboxId(String outboxId) {
        this.outboxId = outboxId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getDedupeWindowKey() {
        return dedupeWindowKey;
    }

    public void setDedupeWindowKey(String dedupeWindowKey) {
        this.dedupeWindowKey = dedupeWindowKey;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getStage() {
        return stage;
    }

    public void setStage(String stage) {
        this.stage = stage;
    }

    public boolean isDeduped() {
        return deduped;
    }

    public void setDeduped(boolean deduped) {
        this.deduped = deduped;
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
