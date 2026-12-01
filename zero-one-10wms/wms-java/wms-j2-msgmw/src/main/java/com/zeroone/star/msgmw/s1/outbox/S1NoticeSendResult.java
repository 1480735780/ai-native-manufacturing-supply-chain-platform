package com.zeroone.star.msgmw.s1.outbox;

import lombok.Getter;

/**
 * <p>发信结果。<b>四分类的意义是决定状态机往哪走</b>，不是"成功/失败"两档：</p>
 * <ul>
 *   <li>{@link Outcome#SENT}：provider 明确受理 → SENT；</li>
 *   <li>{@link Outcome#RETRYABLE}：<b>确定没送达</b>（连接拒绝、5xx、限流）→ 退避重试，次数耗尽转 DEAD；</li>
 *   <li>{@link Outcome#PERMANENT}：确定重试也没意义（手机号非法、模板不存在）→ 直接 DEAD；</li>
 *   <li>{@link Outcome#UNKNOWN}：超时 / 读到一半断开 → MANUAL_CHECK。<b>不许当失败重试</b>，
 *       否则一条已送达的短信会被再发一次。</li>
 * </ul>
 */
@Getter
public class S1NoticeSendResult {

    public enum Outcome {
        SENT,
        RETRYABLE,
        PERMANENT,
        UNKNOWN
    }

    private final Outcome outcome;

    /** provider 回执 ID（SENT 时有值）。 */
    private final String providerBizId;

    /** 写进 manual_evidence / DEAD 的证据串，便于人工判断。 */
    private final String detail;

    private S1NoticeSendResult(Outcome outcome, String providerBizId, String detail) {
        this.outcome = outcome;
        this.providerBizId = providerBizId;
        this.detail = detail;
    }

    public static S1NoticeSendResult sent(String providerBizId) {
        return new S1NoticeSendResult(Outcome.SENT, providerBizId, null);
    }

    public static S1NoticeSendResult retryable(String detail) {
        return new S1NoticeSendResult(Outcome.RETRYABLE, null, detail);
    }

    public static S1NoticeSendResult permanent(String detail) {
        return new S1NoticeSendResult(Outcome.PERMANENT, null, detail);
    }

    public static S1NoticeSendResult unknown(String detail) {
        return new S1NoticeSendResult(Outcome.UNKNOWN, null, detail);
    }
}
