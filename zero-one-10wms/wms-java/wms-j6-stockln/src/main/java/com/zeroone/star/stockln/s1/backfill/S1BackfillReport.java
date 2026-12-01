package com.zeroone.star.stockln.s1.backfill;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * <p>
 * 描述：S1 期初回填作业报告
 * </p>
 *
 * <p>
 * 报告是本次作业的**唯一交付物**：回填本身必须可被复核，
 * 所以行数核对、差异清单、跳过原因、逐条记账结果都在这里，不藏在日志里。
 * </p>
 *
 * <p>
 * 状态取值：
 * </p>
 * <ul>
 *     <li>{@code OK} —— 没有失败、没有金额差异、没有带数量的跳过项</li>
 *     <li>{@code REVIEW_REQUIRED} —— 记账成功，但存在差异或跳过项，需要人工确认</li>
 *     <li>{@code FAILED} —— 记账过程中出现失败（账本拒绝、并发冲突等）</li>
 *     <li>{@code BLOCKED} —— 作业根本没开始（账本未开启、仓库号缺失）</li>
 * </ul>
 *
 * <p>
 * 版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1BackfillReport implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_OK = "OK";

    public static final String STATUS_REVIEW_REQUIRED = "REVIEW_REQUIRED";

    public static final String STATUS_FAILED = "FAILED";

    public static final String STATUS_BLOCKED = "BLOCKED";

    public static final String MODE_PLAN = "PLAN";

    public static final String MODE_APPLY = "APPLY";

    private String warehouseCode;

    private String mode;

    private String status;

    private String blockedReason;

    private int physicalRows;

    private int allocatedRows;

    private int pendingRows;

    private int viewRows;

    private int inTransitRows;

    private int plannedItems;

    private int postedItems;

    private int replayedItems;

    private int failedItems;

    private int skippedItems;

    private final List<Item> items = new ArrayList<>();

    private final List<Diff> diffs = new ArrayList<>();

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public void setWarehouseCode(String warehouseCode) {
        this.warehouseCode = warehouseCode;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getBlockedReason() {
        return blockedReason;
    }

    public void setBlockedReason(String blockedReason) {
        this.blockedReason = blockedReason;
    }

    public int getPhysicalRows() {
        return physicalRows;
    }

    public void setPhysicalRows(int physicalRows) {
        this.physicalRows = physicalRows;
    }

    public int getAllocatedRows() {
        return allocatedRows;
    }

    public void setAllocatedRows(int allocatedRows) {
        this.allocatedRows = allocatedRows;
    }

    public int getPendingRows() {
        return pendingRows;
    }

    public void setPendingRows(int pendingRows) {
        this.pendingRows = pendingRows;
    }

    public int getViewRows() {
        return viewRows;
    }

    public void setViewRows(int viewRows) {
        this.viewRows = viewRows;
    }

    public int getInTransitRows() {
        return inTransitRows;
    }

    public void setInTransitRows(int inTransitRows) {
        this.inTransitRows = inTransitRows;
    }

    public int getPlannedItems() {
        return plannedItems;
    }

    public void setPlannedItems(int plannedItems) {
        this.plannedItems = plannedItems;
    }

    public int getPostedItems() {
        return postedItems;
    }

    public void setPostedItems(int postedItems) {
        this.postedItems = postedItems;
    }

    public int getReplayedItems() {
        return replayedItems;
    }

    public void setReplayedItems(int replayedItems) {
        this.replayedItems = replayedItems;
    }

    public int getFailedItems() {
        return failedItems;
    }

    public void setFailedItems(int failedItems) {
        this.failedItems = failedItems;
    }

    public int getSkippedItems() {
        return skippedItems;
    }

    public void setSkippedItems(int skippedItems) {
        this.skippedItems = skippedItems;
    }

    public List<Item> getItems() {
        return items;
    }

    public List<Diff> getDiffs() {
        return diffs;
    }

    /**
     * 一条待记账（或已记账）的期初行。
     */
    public static class Item implements Serializable {

        private static final long serialVersionUID = 1L;

        public static final String STATUS_PLANNED = "PLANNED";

        public static final String STATUS_POSTED = "POSTED";

        public static final String STATUS_REPLAYED = "REPLAYED";

        public static final String STATUS_SKIPPED = "SKIPPED";

        public static final String STATUS_FAILED = "FAILED";

        private String op;

        private String storageBucket;

        private String locationCode;

        private String palletId;

        private String cusCode;

        private String goodsId;

        private String goodsBatch;

        private String proData;

        private String baseUnit;

        private BigDecimal qty;

        private String bizIdemKey;

        private String status;

        private String reason;

        public String getOp() {
            return op;
        }

        public void setOp(String op) {
            this.op = op;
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

        public String getBaseUnit() {
            return baseUnit;
        }

        public void setBaseUnit(String baseUnit) {
            this.baseUnit = baseUnit;
        }

        public BigDecimal getQty() {
            return qty;
        }

        public void setQty(BigDecimal qty) {
            this.qty = qty;
        }

        public String getBizIdemKey() {
            return bizIdemKey;
        }

        public void setBizIdemKey(String bizIdemKey) {
            this.bizIdemKey = bizIdemKey;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getReason() {
            return reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }
    }

    /**
     * 一条差异：要么是「回填口径 vs 业务真账」对不上，要么是「这行根本没进账本」。
     */
    public static class Diff implements Serializable {

        private static final long serialVersionUID = 1L;

        /** 与业务视图 {@code wv_stock} 的净额对不上。 */
        public static final String REASON_VIEW_MISMATCH = "VIEW_MISMATCH";

        /** 业务视图里有这行，回填口径里没有。 */
        public static final String REASON_VIEW_ONLY = "VIEW_ONLY";

        /** 回填口径里有这行，业务视图里没有。 */
        public static final String REASON_BACKFILL_ONLY = "BACKFILL_ONLY";

        /** 这行库存没有批次归属，只能记到「无批次」上。 */
        public static final String REASON_NO_BATCH = "NO_BATCH";

        /** 待上架货物未上架，不进账本，是账面净差的来源之一。 */
        public static final String REASON_PENDING_NOT_SHELVED = "PENDING_NOT_SHELVED";

        /** 占用行在账本里找不到对应实物行，键对不上。 */
        public static final String REASON_ALLOCATED_WITHOUT_PHYSICAL = "ALLOCATED_WITHOUT_PHYSICAL";

        /** 读不到冻结状态（账本表尚未建），本次没做冻结拦截。 */
        public static final String REASON_FROZEN_CHECK_UNAVAILABLE = "FROZEN_CHECK_UNAVAILABLE";

        private String locationCode;

        private String palletId;

        private String cusCode;

        private String goodsId;

        private String goodsBatch;

        private String proData;

        private String reason;

        private BigDecimal expectedQty;

        private BigDecimal actualQty;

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

        public String getReason() {
            return reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }

        public BigDecimal getExpectedQty() {
            return expectedQty;
        }

        public void setExpectedQty(BigDecimal expectedQty) {
            this.expectedQty = expectedQty;
        }

        public BigDecimal getActualQty() {
            return actualQty;
        }

        public void setActualQty(BigDecimal actualQty) {
            this.actualQty = actualQty;
        }
    }
}
