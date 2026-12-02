package com.zeroone.star.msgmw.s1.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>发信端口的翻译与失败分类：这一层的错都会变成状态机上的错——
 * 把"没号码"判成可重试，会把注定失败的通知反复推迟；把"读超时"判成可重试，
 * 会给客户重复发一条已经送达的短信。</p>
 */
class S1HttpNoticeSenderTest {

    private RecordingClient client;

    private S1NoticeSenderProperties properties;

    private S1HttpNoticeSender sender;

    @BeforeEach
    void setUp() {
        client = new RecordingClient();
        properties = new S1NoticeSenderProperties();
        properties.setMode("http");
        sender = new S1HttpNoticeSender(client, properties, new ObjectMapper());
    }

    @Test
    @DisplayName("短信：从 payload.phone 取收件人，模板参数不含收件人键")
    void smsUsesPhoneAndDropsRecipientFromParams() {
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"13800000000\",\"code\":\"A1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.SENT, result.getOutcome());
        assertEquals("BIZ-1", result.getProviderBizId());
        S1MessageClient.Envelope envelope = client.only();
        assertEquals("13800000000", envelope.getRecipient());
        assertEquals("TPL-SMS", envelope.getTemplateCode());
        assertEquals("O1:f7", envelope.getProviderReqId());
        assertEquals("A1", envelope.getParams().get("code"));
        assertFalse(envelope.getParams().containsKey("phone"));
        assertNull(envelope.getSubject(), "短信不该带主题");
    }

    @Test
    @DisplayName("邮件：从 payload.email 取收件人，主题/正文可从 payload 覆盖")
    void mailUsesEmailAndPayloadSubject() {
        S1NoticeSendResult result = sender.send(message("MAIL",
                "{\"email\":\"a@b.com\",\"subject\":\"盘点差异\",\"text\":\"请复核\"}"));

        assertEquals(S1NoticeSendResult.Outcome.SENT, result.getOutcome());
        S1MessageClient.Envelope envelope = client.only();
        assertEquals("a@b.com", envelope.getRecipient());
        assertEquals("盘点差异", envelope.getSubject());
        assertEquals("请复核", envelope.getText());
        assertTrue(envelope.getParams().isEmpty(), "主题与正文不该进模板参数");
    }

    @Test
    @DisplayName("邮件没有主题时用模板码兜底")
    void mailFallsBackToTemplateCodeAsSubject() {
        sender.send(message("MAIL", "{\"email\":\"a@b.com\",\"body\":\"正文\"}"));

        S1MessageClient.Envelope envelope = client.only();
        assertEquals("TPL-SMS", envelope.getSubject());
        assertEquals("正文", envelope.getText());
    }

    @Test
    @DisplayName("取不到收件人是永久失败，不是可重试")
    void missingRecipientIsPermanent() {
        S1NoticeSendResult result = sender.send(message("SMS", "{\"code\":\"A1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("RECIPIENT_MISSING"));
        assertEquals(0, client.calls.size(), "没有收件人就不该打对端");
    }

    @Test
    @DisplayName("收件人键按配置顺序取第一个非空值")
    void recipientKeyOrderIsHonored() {
        properties.setSmsRecipientFields(Arrays.asList("mobile", "phone"));
        sender.send(message("SMS", "{\"phone\":\"111\",\"mobile\":\"222\"}"));

        assertEquals("222", client.only().getRecipient());
    }

    @Test
    @DisplayName("空字符串收件人按缺失处理")
    void blankRecipientIsMissing() {
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"   \"}"));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("RECIPIENT_MISSING"));
    }

    @Test
    @DisplayName("未接入的通道是永久失败")
    void unknownChannelIsPermanent() {
        S1NoticeSendResult result = sender.send(message("WECHAT", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("UNKNOWN_CHANNEL"));
        assertEquals(0, client.calls.size());
    }

    @Test
    @DisplayName("对端 4xx 拒绝是永久失败")
    void rejectedIsPermanent() {
        client.failure = new S1MessageClient.Rejected("400 手机号非法");
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("PROVIDER_REJECTED"));
    }

    @Test
    @DisplayName("对端 5xx/连接失败是可重试")
    void unavailableIsRetryable() {
        client.failure = new S1MessageClient.Unavailable("503", null);
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.RETRYABLE, result.getOutcome());
        assertTrue(result.getDetail().startsWith("PROVIDER_UNAVAILABLE"));
    }

    @Test
    @DisplayName("读超时是不可判定，不能当失败重试")
    void undeterminedIsUnknown() {
        client.failure = new S1MessageClient.Undetermined("read timeout", null);
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.UNKNOWN, result.getOutcome());
        assertTrue(result.getDetail().startsWith("PROVIDER_UNDETERMINED"));
    }

    @Test
    @DisplayName("载荷不是合法 JSON 是永久失败")
    void unreadablePayloadIsPermanent() {
        S1NoticeSendResult result = sender.send(message("SMS", "{不是JSON"));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("PAYLOAD_UNREADABLE"));
    }

    @Test
    @DisplayName("空载荷按空 map 处理，仍然算收件人缺失")
    void blankPayloadIsTreatedAsEmpty() {
        S1NoticeSendResult result = sender.send(message("SMS", " "));

        assertEquals(S1NoticeSendResult.Outcome.PERMANENT, result.getOutcome());
        assertTrue(result.getDetail().startsWith("RECIPIENT_MISSING"));
    }

    @Test
    @DisplayName("未预期运行时异常转人工裁决，不谎报成功也不当失败重试")
    void unexpectedFailureIsUnknown() {
        client.failure = new IllegalStateException("boom");
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.UNKNOWN, result.getOutcome());
        assertTrue(result.getDetail().startsWith("UNEXPECTED"));
    }

    @Test
    @DisplayName("回执缺 providerBizId 时仍算已发，业务号为空")
    void missingBizIdStillCountsAsSent() {
        client.receipt = new S1MessageClient.Receipt("O1:f7", null);
        S1NoticeSendResult result = sender.send(message("SMS", "{\"phone\":\"1\"}"));

        assertEquals(S1NoticeSendResult.Outcome.SENT, result.getOutcome());
        assertNull(result.getProviderBizId());
    }

    private static S1NoticeMessage message(String channel, String payloadJson) {
        return new S1NoticeMessage("O1", "EX1", "C001", channel, "TPL-SMS", payloadJson,
                "DEDUPE-1", "O1:f7", 7L);
    }

    private static class RecordingClient implements S1MessageClient {

        private final List<Envelope> calls = new ArrayList<>();

        private Receipt receipt = new Receipt("O1:f7", "BIZ-1");

        private RuntimeException failure;

        @Override
        public Receipt send(Envelope envelope) {
            calls.add(envelope);
            if (failure != null) {
                throw failure;
            }
            assertNotNull(envelope.getOutboxId());
            return receipt;
        }

        Envelope only() {
            assertEquals(1, calls.size());
            return calls.get(0);
        }
    }
}
