package com.zeroone.star.message.s1;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * <p>一次发信的回执。</p>
 *
 * <p>{@code providerBizId} 是 provider 自己给的流水号（短信的 {@code bizId}），
 * 与 {@code providerReqId} 不同：前者由阿里云等外部系统生成，后者是本仓的关联号。
 * 两者都要写回 outbox，否则出问题时既找不到本次尝试，也对不上外部账单。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class S1SendResult {

    private String providerReqId;

    private String channel;

    private String providerBizId;
}
