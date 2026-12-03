package com.zeroone.star.project.s2.outbox;

import java.sql.Timestamp;

/**
 * 一次成功领取的租约：{@code fencingToken} 是本次领取的栅栏令牌。
 *
 * <p>ack / nack 必须带回这个令牌：租约过期被他人重新领取后，令牌会 +1，
 * 上一任 owner 的迟到提交会被 {@code WHERE fencing_token = ?} 直接挡下。</p>
 */
public final class OutboxLease {

    private final String eventId;
    private final String owner;
    private final long fencingToken;
    private final Timestamp claimUntil;

    public OutboxLease(String eventId, String owner, long fencingToken, Timestamp claimUntil) {
        this.eventId = eventId;
        this.owner = owner;
        this.fencingToken = fencingToken;
        this.claimUntil = claimUntil;
    }

    public String eventId() {
        return eventId;
    }

    public String owner() {
        return owner;
    }

    public long fencingToken() {
        return fencingToken;
    }

    public Timestamp claimUntil() {
        return claimUntil;
    }
}
