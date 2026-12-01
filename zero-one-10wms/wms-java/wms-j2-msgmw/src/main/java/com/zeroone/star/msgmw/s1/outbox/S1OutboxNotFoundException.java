package com.zeroone.star.msgmw.s1.outbox;

/**
 * <p>Outbox 行不存在（或表尚未创建），调用方应返 <b>404</b>。</p>
 */
public class S1OutboxNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1OutboxNotFoundException(String message) {
        super(message);
    }
}
