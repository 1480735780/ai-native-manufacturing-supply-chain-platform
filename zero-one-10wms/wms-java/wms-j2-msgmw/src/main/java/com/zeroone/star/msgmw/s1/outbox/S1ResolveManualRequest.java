package com.zeroone.star.msgmw.s1.outbox;

import lombok.Data;

/**
 * <p>人工裁决请求：{@code action ∈ {RETRY_ONCE, ABANDON}}，{@code manualEvidence} 必填。</p>
 *
 * <p>为什么证据必填：这两条路径都能改变一条通知的最终命运（再发一次 / 放弃），
 * 事后追责只有一个依据——谁、凭什么。没有证据的裁决就该被拒。</p>
 */
@Data
public class S1ResolveManualRequest {

    private String action;

    private String manualEvidence;

    private String operatorId;
}
