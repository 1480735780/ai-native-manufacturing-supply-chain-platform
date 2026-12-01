package com.zeroone.star.msgmw.s1.outbox;

/**
 * <p>发信端口：把"怎么把消息送出去"与"Outbox 状态机"解耦。</p>
 *
 * <p>当前实现只有 {@link S1NoopNoticeSender}（拒绝发送，返回 UNKNOWN）。
 * 真正的 Feign 实现要等 {@code wms-j2-message} 提供 {@code POST /message/s1/send}
 * 之后接入——在那之前把 worker 打开只会把行推成 DEAD，不会真的发出任何短信。</p>
 */
public interface S1NoticeSender {

    S1NoticeSendResult send(S1NoticeMessage message);
}
