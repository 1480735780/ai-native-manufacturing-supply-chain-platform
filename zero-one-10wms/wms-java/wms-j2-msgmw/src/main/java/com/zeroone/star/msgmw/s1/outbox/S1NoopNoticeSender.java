package com.zeroone.star.msgmw.s1.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * <p>兜底发信实现：<b>不发送</b>，返回 UNKNOWN。</p>
 *
 * <p>为什么不是"发成功"也不是"发失败"：</p>
 * <ul>
 *   <li>返回 SENT 会把一条根本没发的通知记成已发，客户没收到、系统以为发了；</li>
 *   <li>返回 PERMANENT/EXHAUSTED 会把行推进 DEAD，如果之后接入真实通道，这些行再也不会被尝试；</li>
 *   <li>返回 UNKNOWN 让行停在 MANUAL_CHECK，人工能看见、能裁决，符合"宁可卡住也不谎报"。</li>
 * </ul>
 *
 * <p>只有配置了真实通道（Feign 实现出现）时，本 Bean 才会被替换掉。</p>
 */
@Component
@ConditionalOnMissingBean(S1NoticeSender.class)
public class S1NoopNoticeSender implements S1NoticeSender {

    private static final Logger log = LoggerFactory.getLogger(S1NoopNoticeSender.class);

    @Override
    public S1NoticeSendResult send(S1NoticeMessage message) {
        log.warn("S1 通知通道尚未接入，本次不发送，转人工核查：outboxId={}, channel={}, template={}, providerReqId={}",
                message.getOutboxId(), message.getChannel(), message.getTemplateCode(), message.getProviderReqId());
        return S1NoticeSendResult.unknown("NO_CHANNEL_CONFIGURED: 通知通道未接入，未发送");
    }
}
