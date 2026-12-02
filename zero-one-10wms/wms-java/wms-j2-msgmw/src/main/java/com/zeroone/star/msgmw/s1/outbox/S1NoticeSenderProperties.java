package com.zeroone.star.msgmw.s1.outbox;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * <p>发信端口的配置。默认 {@code mode=noop}：不配置就等于"没接通道"，行为与
 * {@link S1NoopNoticeSender} 完全一致。</p>
 *
 * <p>为什么收件人键名要可配：{@link S1NoticeMessage} 只带 {@code payloadJson}，
 * 里面有没有手机号、叫 {@code phone} 还是 {@code mobile}，取决于调用方（Python 侧）怎么写 payload。
 * 把它做成配置而不是写死一个键名，是因为<b>猜错键名的后果是把所有通知静默判成 PERMANENT</b>——
 * 宁可让部署方显式声明，也不要让代码替业务拍板。</p>
 */
@Data
@Component
@ConfigurationProperties("s1.notice.sender")
public class S1NoticeSenderProperties {

    /** noop | http。noop 时 {@link S1NoopNoticeSender} 生效。 */
    private String mode = "noop";

    /** wms-j2-message 的基址，例如 http://127.0.0.1:8082。 */
    private String baseUrl = "";

    /** 短信通道从 payload 里取收件人的候选键，按顺序取第一个非空值。 */
    private List<String> smsRecipientFields = Arrays.asList("phone", "mobile", "tel");

    /** 邮件通道从 payload 里取收件人的候选键，按顺序取第一个非空值。 */
    private List<String> mailRecipientFields = Arrays.asList("email", "mail", "to");

    /** 调用 wms-j2-message 时带的服务令牌；为空表示不带（对方会按未登录拒绝）。 */
    private String serviceToken = "";

    private int connectTimeoutMs = 2000;

    private int readTimeoutMs = 5000;
}
