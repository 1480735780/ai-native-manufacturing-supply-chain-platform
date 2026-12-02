package com.zeroone.star.message.s1;

import com.zeroone.star.project.components.mail.MailComponent;
import com.zeroone.star.project.components.mail.MailMessage;
import com.zeroone.star.project.components.sms.aliyun.SmsComponent;
import com.zeroone.star.project.components.sms.aliyun.SmsResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发信服务的契约：请求错误立刻 400（不可重试），通道不可用一律走可重试异常（503）。
 */
class S1MessageSendServiceTest {

    private static final String SIGN = "S1通知";

    private final SmsComponent sms = mock(SmsComponent.class);

    private final MailComponent mail = mock(MailComponent.class);

    private final S1MessageSendService service = new S1MessageSendService(sms, mail, SIGN);

    private S1SendRequest sms(String recipient, String templateCode, Map<String, String> params) {
        S1SendRequest request = new S1SendRequest();
        request.setChannel("SMS");
        request.setRecipient(recipient);
        request.setTemplateCode(templateCode);
        request.setParams(params);
        request.setProviderReqId("O1:f1");
        request.setOutboxId("O1");
        return request;
    }

    private S1SendRequest mail(String recipient) {
        S1SendRequest request = new S1SendRequest();
        request.setChannel("MAIL");
        request.setRecipient(recipient);
        request.setSubject("S1 巡检");
        request.setText("有 3 张卡片过期");
        request.setProviderReqId("O2:f3");
        return request;
    }

    @Test
    @DisplayName("短信成功：回执带 provider 的 bizId，与本仓 providerReqId 分开")
    void smsSuccessReturnsProviderBizId() {
        SmsResult result = mock(SmsResult.class);
        when(result.getCode()).thenReturn("OK");
        when(result.getBizId()).thenReturn("95397608^0");
        when(sms.sendSms(eq("13800000000"), eq(SIGN), eq("SMS_1"), anyMap())).thenReturn(result);

        S1SendResult sent = service.send(sms("13800000000", "SMS_1", Collections.singletonMap("code", "1234")));

        assertEquals("O1:f1", sent.getProviderReqId());
        assertEquals(S1MessageSendService.CHANNEL_SMS, sent.getChannel());
        assertEquals("95397608^0", sent.getProviderBizId());
    }

    @Test
    @DisplayName("短信参数为空时按空 map 调用组件，不要把 null 传下去")
    void smsNullParamsBecomesEmptyMap() {
        SmsResult result = mock(SmsResult.class);
        when(result.getCode()).thenReturn("OK");
        when(sms.sendSms(anyString(), anyString(), anyString(), anyMap())).thenReturn(result);

        service.send(sms("13800000000", "SMS_1", null));

        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sms).sendSms(eq("13800000000"), eq(SIGN), eq("SMS_1"), captor.capture());
        assertTrue(captor.getValue().isEmpty());
    }

    @Test
    @DisplayName("短信 provider 返回非 OK：抛可重试异常，消息里带 provider 码")
    void smsProviderFailureIsUnavailable() {
        SmsResult result = mock(SmsResult.class);
        when(result.getCode()).thenReturn("isv.AMOUNT_NOT_ENOUGH");
        when(result.getMessage()).thenReturn("余额不足");
        when(sms.sendSms(anyString(), anyString(), anyString(), anyMap())).thenReturn(result);

        S1MessageUnavailableException ex = assertThrows(S1MessageUnavailableException.class,
                () -> service.send(sms("13800000000", "SMS_1", new HashMap<>())));
        assertTrue(ex.getMessage().contains("isv.AMOUNT_NOT_ENOUGH"), ex.getMessage());
    }

    @Test
    @DisplayName("未配置短信签名：仍先校验请求，再判通道不可用")
    void smsWithoutSignIsUnavailable() {
        S1MessageSendService noSign = new S1MessageSendService(sms, mail, "  ");

        assertThrows(S1MessageUnavailableException.class,
                () -> noSign.send(sms("13800000000", "SMS_1", new HashMap<>())));
        verify(sms, never()).sendSms(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    @DisplayName("短信缺模板码：请求错误，不该打 provider")
    void smsWithoutTemplateIsIllegalArgument() {
        assertThrows(IllegalArgumentException.class,
                () -> service.send(sms("13800000000", "  ", new HashMap<>())));
        verify(sms, never()).sendSms(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    @DisplayName("短信组件抛异常：包成可重试异常并保留原因")
    void smsComponentThrowsIsWrapped() {
        IllegalStateException boom = new IllegalStateException("网络不可达");
        when(sms.sendSms(anyString(), anyString(), anyString(), anyMap())).thenThrow(boom);

        S1MessageUnavailableException ex = assertThrows(S1MessageUnavailableException.class,
                () -> service.send(sms("13800000000", "SMS_1", new HashMap<>())));
        assertSame(boom, ex.getCause());
    }

    @Test
    @DisplayName("邮件成功：回执 bizId 为空串（邮件组件不返回流水号）")
    void mailSuccess() {
        MailMessage sent = new MailMessage();
        sent.setStatus("ok");
        when(mail.sendMail(any(MailMessage.class))).thenReturn(sent);

        S1SendResult result = service.send(mail("ops@example.com"));

        assertEquals(S1MessageSendService.CHANNEL_MAIL, result.getChannel());
        assertEquals("", result.getProviderBizId());
    }

    @Test
    @DisplayName("邮件组件返回非 ok：抛可重试异常并带错误")
    void mailFailureIsUnavailable() {
        MailMessage sent = new MailMessage();
        sent.setStatus("fail");
        sent.setError("550 mailbox unavailable");
        when(mail.sendMail(any(MailMessage.class))).thenReturn(sent);

        S1MessageUnavailableException ex = assertThrows(S1MessageUnavailableException.class,
                () -> service.send(mail("ops@example.com")));
        assertTrue(ex.getMessage().contains("550"), ex.getMessage());
    }

    @Test
    @DisplayName("邮件缺主题或正文：请求错误")
    void mailWithoutSubjectOrTextIsIllegalArgument() {
        S1SendRequest request = mail("ops@example.com");
        request.setSubject("  ");

        assertThrows(IllegalArgumentException.class, () -> service.send(request));
        verify(mail, never()).sendMail(any(MailMessage.class));
    }

    @Test
    @DisplayName("未知通道：请求错误")
    void unknownChannelIsIllegalArgument() {
        S1SendRequest request = sms("13800000000", "SMS_1", new HashMap<>());
        request.setChannel("WECHAT");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.send(request));
        assertTrue(ex.getMessage().contains("WECHAT"), ex.getMessage());
    }

    @Test
    @DisplayName("通道大小写不敏感")
    void channelIsCaseInsensitive() {
        SmsResult result = mock(SmsResult.class);
        when(result.getCode()).thenReturn("OK");
        when(sms.sendSms(anyString(), anyString(), anyString(), anyMap())).thenReturn(result);
        S1SendRequest request = sms("13800000000", "SMS_1", new HashMap<>());
        request.setChannel("sms");

        assertEquals(S1MessageSendService.CHANNEL_SMS, service.send(request).getChannel());
    }

    @Test
    @DisplayName("缺接收方 / 缺 providerReqId / 空请求：请求错误")
    void mandatoryFieldsAreRequired() {
        S1SendRequest noRecipient = sms("  ", "SMS_1", new HashMap<>());
        assertThrows(IllegalArgumentException.class, () -> service.send(noRecipient));

        S1SendRequest noReqId = sms("13800000000", "SMS_1", new HashMap<>());
        noReqId.setProviderReqId(" ");
        assertThrows(IllegalArgumentException.class, () -> service.send(noReqId));

        assertThrows(IllegalArgumentException.class, () -> service.send(null));
    }
}
