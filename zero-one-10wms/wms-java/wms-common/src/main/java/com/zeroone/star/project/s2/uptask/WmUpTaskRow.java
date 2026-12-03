package com.zeroone.star.project.s2.uptask;

import java.math.BigDecimal;
import java.sql.Timestamp;

/**
 * <p>
 * {@code wm_up_task} 的只读快照（仓储读出来的最小列集）。
 * </p>
 *
 * <p>
 * 只放「读口和状态机真正要用」的列：任务标识、归属、状态与数量三件套、乐观锁版本。
 * 完整 26 列留给后续上架流程接入时再扩，避免现在为了补字段造一堆用不到的 getter。
 * </p>
 *
 * @author S2-M0a
 */
public final class WmUpTaskRow {

    private final String taskId;
    private final String idempotencyKey;
    private final String warehouseCode;
    private final String wmInQmIId;
    private final UpTaskStatus status;
    private final BigDecimal totalQty;
    private final BigDecimal shelvedQty;
    private final int version;
    private final Timestamp updatedAt;

    public WmUpTaskRow(String taskId, String idempotencyKey, String warehouseCode, String wmInQmIId,
                       UpTaskStatus status, BigDecimal totalQty, BigDecimal shelvedQty, int version,
                       Timestamp updatedAt) {
        this.taskId = taskId;
        this.idempotencyKey = idempotencyKey;
        this.warehouseCode = warehouseCode;
        this.wmInQmIId = wmInQmIId;
        this.status = status;
        this.totalQty = totalQty;
        this.shelvedQty = shelvedQty;
        this.version = version;
        this.updatedAt = updatedAt;
    }

    public String taskId() {
        return taskId;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public String wmInQmIId() {
        return wmInQmIId;
    }

    public UpTaskStatus status() {
        return status;
    }

    public BigDecimal totalQty() {
        return totalQty;
    }

    public BigDecimal shelvedQty() {
        return shelvedQty;
    }

    public int version() {
        return version;
    }

    public Timestamp updatedAt() {
        return updatedAt;
    }

    @Override
    public String toString() {
        return "WmUpTaskRow{taskId=" + taskId + ", status=" + status + ", totalQty=" + totalQty
                + ", shelvedQty=" + shelvedQty + ", version=" + version + '}';
    }
}
