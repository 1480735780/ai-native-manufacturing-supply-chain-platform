package com.zeroone.star.project.s2.accept;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * {@code wm_s2_acceptance_record} 的一行（只含本片写入/断言用到的列）。
 *
 * <p>刻意不覆盖全部 47 列：门闩类列（{@code vetoed_flag} / {@code decision_status} 等）
 * 属后续 M1 执行流，等真正的 {@code doAccept} 接入时再补，避免现在造出无人维护的字段。</p>
 */
@Data
@Builder
public class AcceptanceRecordRow {

    private String recordId;
    private String idempotencyKey;
    private String warehouseCode;
    private String imNoticeId;
    private String imNoticeItemId;
    private String cusCode;
    private String supCode;
    private String goodsId;
    private String goodsBatch;
    private String proDataRaw;
    private LocalDate proDataNorm;
    private String proSource;
    private String palletId;
    private String qcConclusion;
    private String recDegRaw;
    private BigDecimal recDegCelsius;
    private String goodsUnit;
    private String baseUnit;
    private BigDecimal acceptQty;
    private BigDecimal baseAcceptQty;
    private String targetMainChannel;
    private BigDecimal netRatioMain;
    private String channelEvalJson;
    private String missingFieldsJson;
    private String ruleCellCode;
    private String zoneResult;
    private String configHash;
    private String operatorId;
    private LocalDateTime createdAt;
}
