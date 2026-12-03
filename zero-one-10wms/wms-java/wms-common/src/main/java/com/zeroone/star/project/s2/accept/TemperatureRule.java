package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 温度判定规则（阈值来自 {@code SAFETY_HARD} 配置，不在代码里写死数值）。
 *
 * <p>三条边界：{@code [standardMin, standardMax]} 为标准温层；超出标准但仍在
 * {@code [irreversibleMin, irreversibleMax]} 内属「超标未达不可逆红线」；再超出即不可逆红线。
 * 不可逆区间必须包含标准区间，构造时校验。</p>
 */
public final class TemperatureRule {

    /** 单次实测温度相对标准的落点。 */
    public enum Verdict {
        IN_STANDARD, OVER_STANDARD, OVER_IRREVERSIBLE
    }

    private final BigDecimal standardMin;
    private final BigDecimal standardMax;
    private final BigDecimal irreversibleMin;
    private final BigDecimal irreversibleMax;

    public TemperatureRule(BigDecimal standardMin, BigDecimal standardMax,
                           BigDecimal irreversibleMin, BigDecimal irreversibleMax) {
        this.standardMin = Objects.requireNonNull(standardMin, "standardMin");
        this.standardMax = Objects.requireNonNull(standardMax, "standardMax");
        this.irreversibleMin = Objects.requireNonNull(irreversibleMin, "irreversibleMin");
        this.irreversibleMax = Objects.requireNonNull(irreversibleMax, "irreversibleMax");
        if (standardMin.compareTo(standardMax) > 0) {
            throw new IllegalArgumentException("标准温层下限大于上限");
        }
        if (irreversibleMin.compareTo(standardMin) > 0 || irreversibleMax.compareTo(standardMax) < 0) {
            throw new IllegalArgumentException("不可逆区间必须包含标准区间");
        }
    }

    public BigDecimal standardMin() {
        return standardMin;
    }

    public BigDecimal standardMax() {
        return standardMax;
    }

    /** 判定实测温度；{@code measured} 为 null 由调用方先按 B-00 处理。 */
    public Verdict verdict(BigDecimal measured) {
        Objects.requireNonNull(measured, "measured");
        if (measured.compareTo(irreversibleMin) < 0 || measured.compareTo(irreversibleMax) > 0) {
            return Verdict.OVER_IRREVERSIBLE;
        }
        if (measured.compareTo(standardMin) < 0 || measured.compareTo(standardMax) > 0) {
            return Verdict.OVER_STANDARD;
        }
        return Verdict.IN_STANDARD;
    }
}
