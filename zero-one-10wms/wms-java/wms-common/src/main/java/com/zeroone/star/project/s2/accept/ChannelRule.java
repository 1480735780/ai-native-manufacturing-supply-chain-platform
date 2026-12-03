package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 单个渠道的允收配置（PRD v1.1 §7.1 的 {@code 周转天数(c)} 与门限 {@code P_c}）。
 *
 * <p>{@code turnoverDays} 与 {@code threshold} 允许为 null，表示「渠道存在但配置缺失」——
 * 这是 B-04 的触发条件，绝不能被当成 0 或 0% 参与计算。</p>
 */
public final class ChannelRule {

    private final String code;
    private final Integer turnoverDays;
    private final BigDecimal threshold;
    private final boolean sellable;

    public ChannelRule(String code, Integer turnoverDays, BigDecimal threshold, boolean sellable) {
        this.code = Objects.requireNonNull(code, "code");
        this.turnoverDays = turnoverDays;
        this.threshold = threshold;
        this.sellable = sellable;
    }

    public String code() {
        return code;
    }

    /** 在途 + 上架 + 渠道周转预估天数；null 表示配置缺失。 */
    public Integer turnoverDays() {
        return turnoverDays;
    }

    /** 允收门槛（比例，如 0.6667）；null 表示配置缺失。 */
    public BigDecimal threshold() {
        return threshold;
    }

    /** 是否属于「可售渠道」；不可售渠道不参与 B-06 的候选判定。 */
    public boolean sellable() {
        return sellable;
    }

    /** 配置是否完整。 */
    public boolean configured() {
        return turnoverDays != null && threshold != null;
    }
}
