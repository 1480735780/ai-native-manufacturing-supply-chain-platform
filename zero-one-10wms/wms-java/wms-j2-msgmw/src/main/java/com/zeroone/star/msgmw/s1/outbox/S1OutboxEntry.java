package com.zeroone.star.msgmw.s1.outbox;

import java.time.LocalDateTime;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * <p>{@code s1_notice_outbox} 的一行（列名用 AS 对齐到驼峰，不依赖 map-underscore-to-camel-case）。</p>
 *
 * <p>{@code leaseUntil}/{@code nextRetryAt} 是 DATETIME(3)，用 {@link LocalDateTime} 接；
 * 判断"是否过期"一律交给 SQL 里的 {@code NOW(3)}，Java 侧不参与时间比较，避免时钟漂移
 * 让两个 worker 对同一行做出相反判断。</p>
 */
@Data
@NoArgsConstructor
public class S1OutboxEntry {

    private String outboxId;

    private String idempotencyKey;

    private String dedupeWindowKey;

    private String executionId;

    private String cusCode;

    private String channel;

    private String templateCode;

    private String payloadJson;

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

    public long tokenValue() {
        return fencingToken == null ? 0L : fencingToken;
    }

    public int retryValue() {
        return retryCount == null ? 0 : retryCount;
    }
}
