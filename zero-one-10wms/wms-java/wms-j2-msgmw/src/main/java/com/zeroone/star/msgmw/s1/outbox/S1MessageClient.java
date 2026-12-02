package com.zeroone.star.msgmw.s1.outbox;

import java.util.Collections;
import java.util.Map;

/**
 * <p>与 {@code wms-j2-message} 的发信契约（对端：{@code POST /message/s1/send}）。</p>
 *
 * <p>为什么这里另立一组 DTO 而不是依赖 {@code wms-j2-message} 的类：j2-msgmw 与 j2-message
 * 之间没有模块依赖，为了两个 DTO 引一个模块依赖，会把"发信通道"和"消息中心"焊死在一起。
 * 线格式由端点契约保证（字段名逐一对应），这里只做<b>失败分类</b>——分类错了，状态机会把
 * "已送达"重发一遍，或者把"参数错"一直重试到死。</p>
 */
public interface S1MessageClient {

    /**
     * @throws Rejected   对端明确拒绝（4xx）：重试无意义
     * @throws Unavailable 对端暂时不可用（5xx、连接拒绝、限流）：退避重试
     * @throws Undetermined 读超时、连接中断在响应中间：不知道发没发出去，只能人工裁决
     */
    Receipt send(Envelope envelope);

    /** 发一次请求所需的一切。 */
    class Envelope {

        private final String channel;

        private final String recipient;

        private final String templateCode;

        private final String subject;

        private final String text;

        private final Map<String, String> params;

        private final String providerReqId;

        private final String outboxId;

        public Envelope(String channel, String recipient, String templateCode, String subject, String text,
                        Map<String, String> params, String providerReqId, String outboxId) {
            this.channel = channel;
            this.recipient = recipient;
            this.templateCode = templateCode;
            this.subject = subject;
            this.text = text;
            this.params = params == null ? Collections.emptyMap() : params;
            this.providerReqId = providerReqId;
            this.outboxId = outboxId;
        }

        public String getChannel() {
            return channel;
        }

        public String getRecipient() {
            return recipient;
        }

        public String getTemplateCode() {
            return templateCode;
        }

        public String getSubject() {
            return subject;
        }

        public String getText() {
            return text;
        }

        public Map<String, String> getParams() {
            return params;
        }

        public String getProviderReqId() {
            return providerReqId;
        }

        public String getOutboxId() {
            return outboxId;
        }
    }

    /** provider 受理回执。 */
    class Receipt {

        private final String providerReqId;

        private final String providerBizId;

        public Receipt(String providerReqId, String providerBizId) {
            this.providerReqId = providerReqId;
            this.providerBizId = providerBizId;
        }

        public String getProviderReqId() {
            return providerReqId;
        }

        public String getProviderBizId() {
            return providerBizId;
        }
    }

    /** 对端明确拒绝，重试无意义。 */
    class Rejected extends RuntimeException {

        public Rejected(String message) {
            super(message);
        }
    }

    /** 对端暂时不可用。 */
    class Unavailable extends RuntimeException {

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 不知道有没有送达。 */
    class Undetermined extends RuntimeException {

        public Undetermined(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
