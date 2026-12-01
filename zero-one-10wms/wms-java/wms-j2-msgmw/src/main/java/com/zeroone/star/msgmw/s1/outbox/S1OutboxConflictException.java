package com.zeroone.star.msgmw.s1.outbox;

/**
 * <p>状态机冲突：行不在期望状态（例如取消一个已经在发的通知），调用方应返 <b>409</b>。</p>
 */
public class S1OutboxConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1OutboxConflictException(String message) {
        super(message);
    }
}
