package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;

/**
 * 一条已解析的验收硬条件。
 *
 * <p>只覆盖两类可确定性解析、且属于「安全类缺失即不放行」的条件：保质期与温度。
 * 其他条件（包装、供应商声明等）在签署前一律按未解析处理，不做猜测。</p>
 */
public final class AcceptanceCriterion {

    public enum Kind {
        SHELF_LIFE, TEMPERATURE
    }

    public enum Operator {
        GTE, LTE, BETWEEN
    }

    private final Kind kind;
    private final Operator operator;
    private final BigDecimal lower;
    private final BigDecimal upper;
    private final String unit;
    private final String raw;

    private AcceptanceCriterion(Kind kind, Operator operator, BigDecimal lower, BigDecimal upper,
                                String unit, String raw) {
        this.kind = kind;
        this.operator = operator;
        this.lower = lower;
        this.upper = upper;
        this.unit = unit;
        this.raw = raw;
    }

    public static AcceptanceCriterion shelfLife(Operator operator, BigDecimal days, String raw) {
        return new AcceptanceCriterion(Kind.SHELF_LIFE, operator, days, null, "天", raw);
    }

    public static AcceptanceCriterion temperature(Operator operator, BigDecimal lower, BigDecimal upper, String raw) {
        return new AcceptanceCriterion(Kind.TEMPERATURE, operator, lower, upper, "℃", raw);
    }

    public Kind kind() {
        return kind;
    }

    public Operator operator() {
        return operator;
    }

    public BigDecimal lower() {
        return lower;
    }

    /** 仅 {@link Operator#BETWEEN} 时有值。 */
    public BigDecimal upper() {
        return upper;
    }

    public String unit() {
        return unit;
    }

    /** 原文片段，留痕用。 */
    public String raw() {
        return raw;
    }

    @Override
    public String toString() {
        if (operator == Operator.BETWEEN) {
            return kind + " BETWEEN " + lower + "~" + upper + unit;
        }
        return kind + " " + operator + " " + lower + unit;
    }
}
