package com.zeroone.star.msgmw.s1.outbox;

import java.time.LocalDateTime;

import lombok.Data;

/**
 * <p>Outbox 行的对外视图（不含 payload_json 全文，避免把客户手机号/模板参数整段吐到前端）。</p>
 */
@Data
public class S1OutboxVO {

    private String outboxId;

    private String idempotencyKey;

    private String dedupeWindowKey;

    private String executionId;

    private String cusCode;

    private String channel;

    private String templateCode;

    private String status;

    private String leaseOwner;

    private LocalDateTime leaseUntil;

    private Long fencingToken;

    private String providerReqId;

    private String providerBizId;

    private String manualEvidence;

    private Integer retryCount;

    private LocalDateTime nextRetryAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 当前状态下允许的人工动作（给前端画按钮用，不给就会有人对 PENDING 点"裁决"）。 */
    private boolean cancellable;

    private boolean resolvable;

    public static S1OutboxVO from(S1OutboxEntry row) {
        S1OutboxVO vo = new S1OutboxVO();
        vo.setOutboxId(row.getOutboxId());
        vo.setIdempotencyKey(row.getIdempotencyKey());
        vo.setDedupeWindowKey(row.getDedupeWindowKey());
        vo.setExecutionId(row.getExecutionId());
        vo.setCusCode(row.getCusCode());
        vo.setChannel(row.getChannel());
        vo.setTemplateCode(row.getTemplateCode());
        vo.setStatus(row.getStatus());
        vo.setLeaseOwner(row.getLeaseOwner());
        vo.setLeaseUntil(row.getLeaseUntil());
        vo.setFencingToken(row.getFencingToken());
        vo.setProviderReqId(row.getProviderReqId());
        vo.setProviderBizId(row.getProviderBizId());
        vo.setManualEvidence(row.getManualEvidence());
        vo.setRetryCount(row.getRetryCount());
        vo.setNextRetryAt(row.getNextRetryAt());
        vo.setCreatedAt(row.getCreatedAt());
        vo.setUpdatedAt(row.getUpdatedAt());
        vo.setCancellable(S1OutboxStatus.PENDING.equals(row.getStatus()));
        vo.setResolvable(S1OutboxStatus.MANUAL_CHECK.equals(row.getStatus()));
        return vo;
    }
}
