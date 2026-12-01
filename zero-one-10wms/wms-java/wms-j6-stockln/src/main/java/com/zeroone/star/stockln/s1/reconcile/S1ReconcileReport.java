package com.zeroone.star.stockln.s1.reconcile;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * <p>
 * 描述：一次三方对账的结果报告
 * </p>
 *
 * <p>
 * 报告本身也是「人工修复单」的载体：{@code repairOrders} 里每一条都指向一个
 * 具体的 (储位, 商品) 组合与应有/实际数量，供人工按单修复。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1ReconcileReport implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 对账正常。
     */
    public static final String STATUS_OK = "OK";

    /**
     * 发现漂移，该仓余额行已冻结，账本停止写入。
     */
    public static final String STATUS_DRIFT_FROZEN = "DRIFT_FROZEN";

    /**
     * 人工已确认，等待下一次对账复核。
     */
    public static final String STATUS_UNFREEZE_PENDING = "UNFREEZE_PENDING";

    /**
     * 第一次复核正常，等待第二次复核。
     */
    public static final String STATUS_UNFREEZE_VERIFYING = "UNFREEZE_VERIFYING";

    /**
     * 对账作业自身执行失败（读不到业务真账等），不能报「正常」。
     */
    public static final String STATUS_FAILED = "FAILED";

    private String warehouseCode;
    private String status;
    private boolean confirmed;
    private String executedAt;
    private String summary;
    private BigDecimal ledgerNetQty = BigDecimal.ZERO;
    private BigDecimal businessNetQty = BigDecimal.ZERO;
    private BigDecimal diffQty = BigDecimal.ZERO;
    private int driftCount;
    private int inTransitDriftCount;
    private int conservationViolationCount;
    private int repairOrderCount;
    private int balanceRowCount;
    private List<S1ReconcileDiff> diffs = new ArrayList<>();
    private List<S1ReconcileDiff> inTransitDiffs = new ArrayList<>();
    private List<S1ReconcileDiff> repairOrders = new ArrayList<>();

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public boolean isConfirmed() {
        return confirmed;
    }

    public void setConfirmed(boolean confirmed) {
        this.confirmed = confirmed;
    }

    public String getExecutedAt() {
        return executedAt;
    }

    public void setExecutedAt(String executedAt) {
        this.executedAt = executedAt;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public BigDecimal getLedgerNetQty() {
        return ledgerNetQty;
    }

    public void setLedgerNetQty(BigDecimal ledgerNetQty) {
        this.ledgerNetQty = ledgerNetQty;
    }

    public BigDecimal getBusinessNetQty() {
        return businessNetQty;
    }

    public void setBusinessNetQty(BigDecimal businessNetQty) {
        this.businessNetQty = businessNetQty;
    }

    public BigDecimal getDiffQty() {
        return diffQty;
    }

    public void setDiffQty(BigDecimal diffQty) {
        this.diffQty = diffQty;
    }

    public int getDriftCount() {
        return driftCount;
    }

    public void setDriftCount(int driftCount) {
        this.driftCount = driftCount;
    }

    public int getInTransitDriftCount() {
        return inTransitDriftCount;
    }

    public void setInTransitDriftCount(int inTransitDriftCount) {
        this.inTransitDriftCount = inTransitDriftCount;
    }

    public int getConservationViolationCount() {
        return conservationViolationCount;
    }

    public void setConservationViolationCount(int conservationViolationCount) {
        this.conservationViolationCount = conservationViolationCount;
    }

    public int getRepairOrderCount() {
        return repairOrderCount;
    }

    public void setRepairOrderCount(int repairOrderCount) {
        this.repairOrderCount = repairOrderCount;
    }

    public int getBalanceRowCount() {
        return balanceRowCount;
    }

    public void setBalanceRowCount(int balanceRowCount) {
        this.balanceRowCount = balanceRowCount;
    }

    public List<S1ReconcileDiff> getDiffs() {
        return diffs;
    }

    public void setDiffs(List<S1ReconcileDiff> diffs) {
        this.diffs = diffs;
    }

    public List<S1ReconcileDiff> getInTransitDiffs() {
        return inTransitDiffs;
    }

    public void setInTransitDiffs(List<S1ReconcileDiff> inTransitDiffs) {
        this.inTransitDiffs = inTransitDiffs;
    }

    public List<S1ReconcileDiff> getRepairOrders() {
        return repairOrders;
    }

    public void setRepairOrders(List<S1ReconcileDiff> repairOrders) {
        this.repairOrders = repairOrders;
    }
}
