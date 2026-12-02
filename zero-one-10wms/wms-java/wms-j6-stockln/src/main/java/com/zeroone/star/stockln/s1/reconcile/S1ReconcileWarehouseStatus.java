package com.zeroone.star.stockln.s1.reconcile;

/**
 * <p>
 * 描述：单个仓库（+ 对账状态）的余额行概况，用于只读查询
 * </p>
 *
 * <p>
 * 冻结是按仓整体生效的（{@code S1ReconcileMapper.freezeWarehouse} 一次性更新该仓所有余额行），
 * 所以这里按 (仓库, 对账状态) 分组统计行数与最后更新时间，让运维一眼看出
 * 「哪个仓被冻结了、冻结覆盖了多少行、最后一次对账是什么时候」。
 * </p>
 *
 * <p>
 * {@code frozen} 是派生字段，由 {@link S1ReconcileService} 依 {@link #reconcileStatus} 计算，
 * 不落库——避免同一事实在库和接口各存一份。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileWarehouseStatus {

    /** 仓库编码 */
    private String warehouseCode;

    /** 对账状态：OK / DRIFT_FROZEN / UNFREEZE_PENDING / UNFREEZE_VERIFYING / ... */
    private String reconcileStatus;

    /** 该状态下覆盖的余额行数 */
    private int balanceRows;

    /** 该组余额行最后更新时间（yyyy-MM-dd HH:mm:ss），可能为空 */
    private String lastUpdatedAt;

    /** 是否处于「拒绝记账」的冻结态（仅 {@code DRIFT_FROZEN}；解冻中间态见 {@link #reconcileStatus}） */
    private boolean frozen;

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getReconcileStatus() {
        return reconcileStatus;
    }

    public void setReconcileStatus(String reconcileStatus) {
        this.reconcileStatus = reconcileStatus;
    }

    public int getBalanceRows() {
        return balanceRows;
    }

    public void setBalanceRows(int balanceRows) {
        this.balanceRows = balanceRows;
    }

    public String getLastUpdatedAt() {
        return lastUpdatedAt;
    }

    public void setLastUpdatedAt(String lastUpdatedAt) {
        this.lastUpdatedAt = lastUpdatedAt;
    }

    public boolean isFrozen() {
        return frozen;
    }

    public void setFrozen(boolean frozen) {
        this.frozen = frozen;
    }
}
