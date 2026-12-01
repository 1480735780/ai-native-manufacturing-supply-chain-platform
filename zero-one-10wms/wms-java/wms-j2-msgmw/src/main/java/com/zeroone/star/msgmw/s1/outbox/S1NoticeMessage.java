package com.zeroone.star.msgmw.s1.outbox;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * <p>一次要发出去的通知（发信端口 {@link S1NoticeSender} 的入参）。</p>
 *
 * <p>刻意不带 outbox 行的可变状态：发信实现只该看到"发什么给谁"，
 * 重试/租约/状态推进全部留在 {@link S1OutboxWorker} 与 {@link S1OutboxService}。</p>
 */
@Data
@AllArgsConstructor
public class S1NoticeMessage {

    private String outboxId;

    private String executionId;

    private String cusCode;

    private String channel;

    private String templateCode;

    private String payloadJson;

    private String dedupeWindowKey;

    /** 内部关联号 {@code {outbox_id}:f{fencing_token}}，仅用于对账，不对外部 provider 宣称幂等。 */
    private String providerReqId;

    private long fencingToken;

    static S1NoticeMessage from(S1OutboxEntry entry) {
        return new S1NoticeMessage(entry.getOutboxId(), entry.getExecutionId(), entry.getCusCode(),
                entry.getChannel(), entry.getTemplateCode(), entry.getPayloadJson(),
                entry.getDedupeWindowKey(), entry.getProviderReqId(), entry.tokenValue());
    }
}
