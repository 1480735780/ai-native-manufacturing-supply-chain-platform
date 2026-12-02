package com.zeroone.star.msgmw.s1.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
 * <p>装配规则：{@code s1.notice.sender.mode} 为 {@code noop} 或未配置时注册本实现；
 * 为 {@code http} 时注册 {@link S1HttpNoticeSender}。<b>这里不能用 {@code @ConditionalOnMissingBean}</b> ——
 * 它在组件扫描和手工注册两种情况下都不可靠：本类曾经标成"缺发信实现时才注册"，
 * 实测在 noop 与 http 两种模式下都不注册，于是默认配置下根本没有发信实现，
 * worker 一启动就因注入失败而起不来（F-104 取证）。</p>
 *
 * <p>mode 写成其它值时两个实现都不注册、启动期即失败。这比静默回落到"什么都不发"更容易被发现。</p>
 */
@Component
@ConditionalOnProperty(prefix = "s1.notice.sender", name = "mode",
        havingValue = "noop", matchIfMissing = true)
public class S1NoopNoticeSender implements S1NoticeSender {

    private static final Logger log = LoggerFactory.getLogger(S1NoopNoticeSender.class);

    @Override
    public S1NoticeSendResult send(S1NoticeMessage message) {
        log.warn("S1 通知通道尚未接入，本次不发送，转人工核查：outboxId={}, channel={}, template={}, providerReqId={}",
                message.getOutboxId(), message.getChannel(), message.getTemplateCode(), message.getProviderReqId());
        return S1NoticeSendResult.unknown("NO_CHANNEL_CONFIGURED: 通知通道未接入，未发送");
    }
}
