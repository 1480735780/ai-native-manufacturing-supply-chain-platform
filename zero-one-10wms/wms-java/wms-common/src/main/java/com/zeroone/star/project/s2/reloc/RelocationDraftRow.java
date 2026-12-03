package com.zeroone.star.project.s2.reloc;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** {@code wm_s2_relocation_draft} 的回读行（22 列，与迁移件逐列对应）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RelocationDraftRow {

    private String draftId;
    private String correlationId;
    private String proposalId;
    private String putawayTaskId;
    private String warehouseCode;
    private String srcLocationCode;
    private String srcPalletId;
    private String dstLocationCode;
    private String cusCode;
    private String goodsId;
    private String goodsBatch;
    private String proData;
    private BigDecimal moveQty;
    private String dstReservationId;
    private String waitReservationId;
    private String wmMoveGoodsId;
    private String status;
    private String reconcileStatus;
    private String dataOrigin;
    private Integer version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public RelocationStatus relocationStatus() {
        return RelocationStatus.of(status);
    }

    public ReconcileStatus reconcile() {
        return ReconcileStatus.of(reconcileStatus);
    }
}
