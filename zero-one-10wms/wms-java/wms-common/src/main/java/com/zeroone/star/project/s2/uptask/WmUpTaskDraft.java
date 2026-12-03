package com.zeroone.star.project.s2.uptask;

import java.math.BigDecimal;

/**
 * <p>
 * 创建上架作业任务（{@code wm_up_task}）的入参草稿。
 * </p>
 *
 * <p>
 * 七个必填项（幂等键、通知单、验收明细、客户、商品、基本单位、总数量）走
 * {@link #required} 一次性给全，其余列按 §2.4 的 DDL 默认值兜底；可选项用
 * 同名的 {@code withXxx} 覆盖。校验集中在 {@link #validate()}，由仓储在写库前调用，
 * 这样校验失败能在不开事务、不碰数据库的情况下测到。
 * </p>
 *
 * <p>
 * {@code total_qty} 一旦创建就不可下调（DDL 注释与 {@code chk_up_task_qty} 都依赖它），
 * 因此这里只给「> 0」的入口校验，冲销必须走取消/重建。
 * </p>
 *
 * @author S2-M0a
 */
public class WmUpTaskDraft {

    private String idempotencyKey;
    private String imNoticeId;
    private String wmInQmIId;
    private String cusCode;
    private String goodsId;
    private String baseUnit;
    private BigDecimal totalQty;

    private String warehouseCode = "W01";
    private String orderTypeCode = "01";
    private String acceptanceRecordId;
    private String goodsBatch = "";
    private String proData = "";
    private boolean specialAcceptFlag;
    private String palletId = "";
    private BigDecimal shelvedQty = BigDecimal.ZERO;
    private int palletCount = 1;
    private boolean softCriteriaMissing;
    private String targetLocationCode;
    private String recommendPlanJson;
    private String proposalId;
    private String dataOrigin = "REAL";

    /** 全参构造留给反序列化/测试；业务代码用 {@link #required} 起手。 */
    public WmUpTaskDraft() {
    }

    public static WmUpTaskDraft required(String idempotencyKey, String imNoticeId, String wmInQmIId,
                                         String cusCode, String goodsId, String baseUnit, BigDecimal totalQty) {
        WmUpTaskDraft draft = new WmUpTaskDraft();
        draft.idempotencyKey = idempotencyKey;
        draft.imNoticeId = imNoticeId;
        draft.wmInQmIId = wmInQmIId;
        draft.cusCode = cusCode;
        draft.goodsId = goodsId;
        draft.baseUnit = baseUnit;
        draft.totalQty = totalQty;
        return draft;
    }

    /**
     * 写库前校验。全部失败都是 400，错误码按字段区分，便于前端定位。
     */
    public void validate() {
        requireText(idempotencyKey, "idempotencyKey", "UP_TASK_IDEM_KEY_BLANK");
        requireText(imNoticeId, "imNoticeId", "UP_TASK_NOTICE_BLANK");
        requireText(wmInQmIId, "wmInQmIId", "UP_TASK_QMI_BLANK");
        requireText(cusCode, "cusCode", "UP_TASK_CUS_BLANK");
        requireText(goodsId, "goodsId", "UP_TASK_GOODS_BLANK");
        requireText(baseUnit, "baseUnit", "UP_TASK_UNIT_BLANK");
        requireText(warehouseCode, "warehouseCode", "UP_TASK_WAREHOUSE_BLANK");
        if (idempotencyKey != null && idempotencyKey.trim().length() > 128) {
            throw UpTaskException.badRequest("UP_TASK_IDEM_KEY_TOO_LONG", "幂等键超过 128 字符");
        }
        if (totalQty == null) {
            throw UpTaskException.badRequest("UP_TASK_QTY_BLANK", "任务总数量为空");
        }
        if (totalQty.signum() <= 0) {
            throw UpTaskException.badRequest("UP_TASK_QTY_NOT_POSITIVE", "任务总数量必须大于 0: " + totalQty);
        }
        if (totalQty.scale() > 3) {
            throw UpTaskException.badRequest("UP_TASK_QTY_SCALE", "任务总数量最多 3 位小数: " + totalQty);
        }
        if (shelvedQty == null) {
            throw UpTaskException.badRequest("UP_TASK_SHELVED_BLANK", "已上架数量为空");
        }
        if (shelvedQty.signum() < 0 || shelvedQty.compareTo(totalQty) > 0) {
            throw UpTaskException.badRequest("UP_TASK_SHELVED_RANGE",
                    "已上架数量须在 [0, total_qty] 之间: " + shelvedQty + " / " + totalQty);
        }
        if (palletCount <= 0) {
            throw UpTaskException.badRequest("UP_TASK_PALLET_COUNT", "托盘数必须大于 0: " + palletCount);
        }
    }

    private static void requireText(String value, String field, String errorCode) {
        if (value == null || value.trim().isEmpty()) {
            throw UpTaskException.badRequest(errorCode, "字段不能为空: " + field);
        }
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getImNoticeId() {
        return imNoticeId;
    }

    public String getWmInQmIId() {
        return wmInQmIId;
    }

    public String getCusCode() {
        return cusCode;
    }

    public String getGoodsId() {
        return goodsId;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public BigDecimal getTotalQty() {
        return totalQty;
    }

    public String getWarehouseCode() {
        return warehouseCode;
    }

    public String getOrderTypeCode() {
        return orderTypeCode;
    }

    public String getAcceptanceRecordId() {
        return acceptanceRecordId;
    }

    public String getGoodsBatch() {
        return goodsBatch;
    }

    public String getProData() {
        return proData;
    }

    public boolean isSpecialAcceptFlag() {
        return specialAcceptFlag;
    }

    public String getPalletId() {
        return palletId;
    }

    public BigDecimal getShelvedQty() {
        return shelvedQty;
    }

    public int getPalletCount() {
        return palletCount;
    }

    public boolean isSoftCriteriaMissing() {
        return softCriteriaMissing;
    }

    public String getTargetLocationCode() {
        return targetLocationCode;
    }

    public String getRecommendPlanJson() {
        return recommendPlanJson;
    }

    public String getProposalId() {
        return proposalId;
    }

    public String getDataOrigin() {
        return dataOrigin;
    }

    public WmUpTaskDraft withWarehouseCode(String value) {
        this.warehouseCode = value;
        return this;
    }

    public WmUpTaskDraft withOrderTypeCode(String value) {
        this.orderTypeCode = value;
        return this;
    }

    public WmUpTaskDraft withAcceptanceRecordId(String value) {
        this.acceptanceRecordId = value;
        return this;
    }

    public WmUpTaskDraft withGoodsBatch(String value) {
        this.goodsBatch = value;
        return this;
    }

    public WmUpTaskDraft withProData(String value) {
        this.proData = value;
        return this;
    }

    public WmUpTaskDraft withSpecialAcceptFlag(boolean value) {
        this.specialAcceptFlag = value;
        return this;
    }

    public WmUpTaskDraft withPalletId(String value) {
        this.palletId = value;
        return this;
    }

    public WmUpTaskDraft withShelvedQty(BigDecimal value) {
        this.shelvedQty = value;
        return this;
    }

    public WmUpTaskDraft withPalletCount(int value) {
        this.palletCount = value;
        return this;
    }

    public WmUpTaskDraft withSoftCriteriaMissing(boolean value) {
        this.softCriteriaMissing = value;
        return this;
    }

    public WmUpTaskDraft withTargetLocationCode(String value) {
        this.targetLocationCode = value;
        return this;
    }

    public WmUpTaskDraft withRecommendPlanJson(String value) {
        this.recommendPlanJson = value;
        return this;
    }

    public WmUpTaskDraft withProposalId(String value) {
        this.proposalId = value;
        return this;
    }

    public WmUpTaskDraft withDataOrigin(String value) {
        this.dataOrigin = value;
        return this;
    }
}
