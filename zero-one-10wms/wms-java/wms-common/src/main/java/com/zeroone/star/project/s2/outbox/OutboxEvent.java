package com.zeroone.star.project.s2.outbox;

import java.sql.Timestamp;

/**
 * {@code s2_conflict_outbox} 的一行（只读投影，供测试与运维排查）。
 */
public final class OutboxEvent {

    private final String eventId;
    private final String idempotencyKey;
    private final String sceneType;
    private final String subjectId;
    private final OutboxStatus status;
    private final String claimOwner;
    private final Timestamp claimUntil;
    private final long fencingToken;
    private final int retryCount;
    private final Timestamp nextRetryAt;
    private final String lastError;

    public OutboxEvent(String eventId, String idempotencyKey, String sceneType, String subjectId,
                       OutboxStatus status, String claimOwner, Timestamp claimUntil,
                       long fencingToken, int retryCount, Timestamp nextRetryAt, String lastError) {
        this.eventId = eventId;
        this.idempotencyKey = idempotencyKey;
        this.sceneType = sceneType;
        this.subjectId = subjectId;
        this.status = status;
        this.claimOwner = claimOwner;
        this.claimUntil = claimUntil;
        this.fencingToken = fencingToken;
        this.retryCount = retryCount;
        this.nextRetryAt = nextRetryAt;
        this.lastError = lastError;
    }

    public String eventId() {
        return eventId;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String sceneType() {
        return sceneType;
    }

    public String subjectId() {
        return subjectId;
    }

    public OutboxStatus status() {
        return status;
    }

    public String claimOwner() {
        return claimOwner;
    }

    public Timestamp claimUntil() {
        return claimUntil;
    }

    public long fencingToken() {
        return fencingToken;
    }

    public int retryCount() {
        return retryCount;
    }

    public Timestamp nextRetryAt() {
        return nextRetryAt;
    }

    public String lastError() {
        return lastError;
    }
}
