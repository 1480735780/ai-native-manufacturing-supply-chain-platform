package com.zeroone.star.message.s1;

import lombok.Data;

import java.util.Map;

/**
 * <p>S1 通知发信请求（{@code POST /message/s1/send} 的入参）。</p>
 *
 * <p>字段刻意与 j2-msgmw 侧 {@code S1NoticeMessage} 对齐：发信端点只负责
 * 「把一次已经决定要发的通知真的发出去」，重试、租约、状态推进仍留在
 * outbox 那一侧。</p>
 *
 * <p>{@code providerReqId} 必填：它是 outbox 行与外部 provider 之间唯一的
 * 关联号（{@code {outbox_id}:f{fencing_token}}），没有它对账时无法回答
 * 「这条回执属于哪次尝试」。</p>
 */
@Data
public class S1SendRequest {

    /** 通道：{@code SMS} 或 {@code MAIL}（大小写不敏感）。 */
    private String channel;

    /** 接收方：短信填手机号，邮件填邮箱。 */
    private String recipient;

    /** 短信模板码（SMS 通道必填）。 */
    private String templateCode;

    /** 邮件主题（MAIL 通道必填）。 */
    private String subject;

    /** 邮件正文（MAIL 通道必填）。 */
    private String text;

    /** 短信模板变量（SMS 通道可空，空当空 map 处理）。 */
    private Map<String, String> params;

    /** outbox 行与 provider 之间的关联号，落库后用于对账。 */
    private String providerReqId;

    /** 来源 outbox 行，仅用于日志排查，不参与判定。 */
    private String outboxId;
}
