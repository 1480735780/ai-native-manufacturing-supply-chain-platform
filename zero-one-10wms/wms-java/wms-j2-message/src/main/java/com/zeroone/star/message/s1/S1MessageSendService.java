package com.zeroone.star.message.s1;

import com.zeroone.star.project.components.mail.MailComponent;
import com.zeroone.star.project.components.mail.MailMessage;
import com.zeroone.star.project.components.sms.aliyun.SmsComponent;
import com.zeroone.star.project.components.sms.aliyun.SmsResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Map;

/**
 * <p>S1 通知发信：把 SMS / MAIL 两个既有组件包装成 outbox 能用的同步发信语义。</p>
 *
 * <p>本类只做三件事：校验请求、按通道调用组件、把 provider 的结果翻译成
 * 成功回执或可重试失败。它<b>不做</b>幂等——发信端点的重试由 outbox 的
 * {@code fencing_token} 与 {@code provider_req_id} 承担，在这里再造一套只会
 * 让两处状态打架。</p>
 */
@Service
public class S1MessageSendService {

    public static final String CHANNEL_SMS = "SMS";
    public static final String CHANNEL_MAIL = "MAIL";

    private static final String SMS_OK = "OK";
    private static final String MAIL_OK = "ok";

    private static final Logger LOGGER = LoggerFactory.getLogger(S1MessageSendService.class);

    private final SmsComponent sms;

    private final MailComponent mail;

    private final String smsSign;

    public S1MessageSendService(SmsComponent sms,
                                MailComponent mail,
                                @Value("${s1.notice.sms-sign:}") String smsSign) {
        this.sms = sms;
        this.mail = mail;
        this.smsSign = smsSign;
    }

    public S1SendResult send(S1SendRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("发信请求不能为空");
        }
        String channel = trimToEmpty(request.getChannel()).toUpperCase();
        if (channel.isEmpty()) {
            throw new IllegalArgumentException("通道不能为空：只支持 SMS / MAIL");
        }
        String recipient = trimToEmpty(request.getRecipient());
        if (recipient.isEmpty()) {
            throw new IllegalArgumentException("接收方不能为空");
        }
        String providerReqId = trimToEmpty(request.getProviderReqId());
        if (providerReqId.isEmpty()) {
            throw new IllegalArgumentException("providerReqId 必填：对账要靠它把回执对回 outbox 行");
        }
        if (CHANNEL_SMS.equals(channel)) {
            return sendSms(request, recipient, providerReqId);
        }
        if (CHANNEL_MAIL.equals(channel)) {
            return sendMail(request, recipient, providerReqId);
        }
        throw new IllegalArgumentException("不支持的通道：" + request.getChannel());
    }

    private S1SendResult sendSms(S1SendRequest request, String recipient, String providerReqId) {
        String templateCode = trimToEmpty(request.getTemplateCode());
        if (templateCode.isEmpty()) {
            throw new IllegalArgumentException("短信通道必须给 templateCode");
        }
        String sign = trimToEmpty(smsSign);
        if (sign.isEmpty()) {
            throw new S1MessageUnavailableException("未配置短信签名（s1.notice.sms-sign），短信通道不可用");
        }
        Map<String, String> params = request.getParams() == null
                ? Collections.emptyMap()
                : request.getParams();
        SmsResult result;
        try {
            result = sms.sendSms(recipient, sign, templateCode, params);
        } catch (RuntimeException ex) {
            throw new S1MessageUnavailableException("短信组件调用异常：" + ex.getMessage(), ex);
        }
        if (result == null) {
            throw new S1MessageUnavailableException("短信组件没有返回结果");
        }
        if (!SMS_OK.equals(result.getCode())) {
            LOGGER.warn("[S1Message] 短信通道返回失败 providerReqId={} code={} message={}",
                    providerReqId, result.getCode(), result.getMessage());
            throw new S1MessageUnavailableException("短信通道返回 " + result.getCode()
                    + "：" + result.getMessage());
        }
        return new S1SendResult(providerReqId, CHANNEL_SMS, trimToEmpty(result.getBizId()));
    }

    private S1SendResult sendMail(S1SendRequest request, String recipient, String providerReqId) {
        String subject = trimToEmpty(request.getSubject());
        String text = trimToEmpty(request.getText());
        if (subject.isEmpty() || text.isEmpty()) {
            throw new IllegalArgumentException("邮件通道必须给 subject 与 text");
        }
        MailMessage message = new MailMessage();
        message.setTo(recipient);
        message.setSubject(subject);
        message.setText(text);
        MailMessage sent;
        try {
            sent = mail.sendMail(message);
        } catch (RuntimeException ex) {
            throw new S1MessageUnavailableException("邮件组件调用异常：" + ex.getMessage(), ex);
        }
        if (sent == null) {
            throw new S1MessageUnavailableException("邮件组件没有返回结果");
        }
        if (!MAIL_OK.equalsIgnoreCase(trimToEmpty(sent.getStatus()))) {
            LOGGER.warn("[S1Message] 邮件通道返回失败 providerReqId={} status={} error={}",
                    providerReqId, sent.getStatus(), sent.getError());
            throw new S1MessageUnavailableException("邮件通道返回失败：" + sent.getError());
        }
        return new S1SendResult(providerReqId, CHANNEL_MAIL, "");
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
