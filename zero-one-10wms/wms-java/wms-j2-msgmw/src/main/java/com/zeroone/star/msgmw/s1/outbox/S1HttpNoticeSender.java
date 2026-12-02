package com.zeroone.star.msgmw.s1.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>真正的发信实现：把 outbox 行翻译成一次 {@link S1MessageClient} 调用。</p>
 *
 * <p>只在 {@code s1.notice.sender.mode=http} 时生效，默认仍是
 * {@link S1NoopNoticeSender}（不发送、转人工）。</p>
 *
 * <p><b>本类要守住的一条线</b>：拿不到收件人时返回 PERMANENT 而不是 RETRYABLE。
 * 重试一百次也不会从 payload 里长出一个手机号，重试只会把一条注定失败的通知推迟到
 * 几天后才进 DEAD，中间还占着 worker 的批次。</p>
 */
@Slf4j
@Component
@Primary
@ConditionalOnProperty(prefix = "s1.notice.sender", name = "mode", havingValue = "http")
public class S1HttpNoticeSender implements S1NoticeSender {

    static final String CHANNEL_SMS = "SMS";

    static final String CHANNEL_MAIL = "MAIL";

    private static final String KEY_SUBJECT = "subject";

    private static final String KEY_TEXT = "text";

    private static final String KEY_BODY = "body";

    private final S1MessageClient client;

    private final S1NoticeSenderProperties properties;

    private final ObjectMapper objectMapper;

    public S1HttpNoticeSender(S1MessageClient client, S1NoticeSenderProperties properties,
                              ObjectMapper objectMapper) {
        this.client = client;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public S1NoticeSendResult send(S1NoticeMessage message) {
        String channel = message.getChannel() == null ? "" : message.getChannel().trim().toUpperCase();
        if (!CHANNEL_SMS.equals(channel) && !CHANNEL_MAIL.equals(channel)) {
            return S1NoticeSendResult.permanent("UNKNOWN_CHANNEL: 发信通道未接入：" + message.getChannel());
        }
        Map<String, Object> payload;
        try {
            payload = parsePayload(message.getPayloadJson());
        } catch (RuntimeException ex) {
            log.warn("S1 通知载荷无法解析，转永久失败：outboxId={}", message.getOutboxId(), ex);
            return S1NoticeSendResult.permanent("PAYLOAD_UNREADABLE: " + ex.getMessage());
        }
        List<String> fields = CHANNEL_SMS.equals(channel)
                ? properties.getSmsRecipientFields()
                : properties.getMailRecipientFields();
        String recipientKey = firstPresentKey(payload, fields);
        if (recipientKey == null) {
            return S1NoticeSendResult.permanent("RECIPIENT_MISSING: payload 里没有 "
                    + String.join("/", fields == null ? Collections.<String>emptyList() : fields) + " 之一");
        }
        String recipient = String.valueOf(payload.get(recipientKey)).trim();

        S1MessageClient.Envelope envelope = new S1MessageClient.Envelope(
                channel,
                recipient,
                message.getTemplateCode(),
                CHANNEL_MAIL.equals(channel) ? text(payload.get(KEY_SUBJECT), message.getTemplateCode()) : null,
                CHANNEL_MAIL.equals(channel) ? text(payload.get(KEY_TEXT), text(payload.get(KEY_BODY), "")) : null,
                params(payload, recipientKey),
                message.getProviderReqId(),
                message.getOutboxId());
        try {
            S1MessageClient.Receipt receipt = client.send(envelope);
            return S1NoticeSendResult.sent(receipt == null ? null : receipt.getProviderBizId());
        } catch (S1MessageClient.Rejected ex) {
            return S1NoticeSendResult.permanent("PROVIDER_REJECTED: " + ex.getMessage());
        } catch (S1MessageClient.Unavailable ex) {
            return S1NoticeSendResult.retryable("PROVIDER_UNAVAILABLE: " + ex.getMessage());
        } catch (S1MessageClient.Undetermined ex) {
            return S1NoticeSendResult.unknown("PROVIDER_UNDETERMINED: " + ex.getMessage());
        } catch (RuntimeException ex) {
            // 代码缺陷或未预期的运行时异常：不能说"没发出去"，也不能当成成功。
            log.error("S1 通知发送出现未预期异常，转人工裁决：outboxId={}", message.getOutboxId(), ex);
            return S1NoticeSendResult.unknown("UNEXPECTED: " + ex.getClass().getSimpleName());
        }
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> parsePayload(String payloadJson) {
        if (payloadJson == null || payloadJson.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            if (node == null || !node.isObject()) {
                return Collections.emptyMap();
            }
            return objectMapper.convertValue(node, Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    static String firstPresentKey(Map<String, Object> payload, List<String> fields) {
        if (payload == null || fields == null) {
            return null;
        }
        for (String field : fields) {
            if (field == null || field.trim().isEmpty()) {
                continue;
            }
            Object value = payload.get(field);
            if (value != null && !String.valueOf(value).trim().isEmpty()) {
                return field;
            }
        }
        return null;
    }

    static Map<String, String> params(Map<String, Object> payload, String recipientKey) {
        Map<String, String> result = new LinkedHashMap<>();
        if (payload == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.equals(recipientKey)) {
                continue;
            }
            if (KEY_SUBJECT.equals(key) || KEY_TEXT.equals(key) || KEY_BODY.equals(key)) {
                continue;
            }
            Object value = entry.getValue();
            result.put(key, value == null ? "" : String.valueOf(value));
        }
        return result;
    }

    private static String text(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value);
        return text.trim().isEmpty() ? fallback : text;
    }

    /** 供测试与运维脚本列出发送通道的候选键。 */
    List<String> recipientFieldsFor(String channel) {
        List<String> fields = CHANNEL_SMS.equals(channel)
                ? properties.getSmsRecipientFields()
                : properties.getMailRecipientFields();
        return fields == null ? new ArrayList<String>() : fields;
    }
}
