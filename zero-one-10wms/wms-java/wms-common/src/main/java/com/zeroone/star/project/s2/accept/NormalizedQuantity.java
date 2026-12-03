package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;

/**
 * 单位归一的结果。
 *
 * <p>只有两种结局：{@link Outcome#OK}（严格同单位直通，数量原样带过）与
 * {@link Outcome#DATA_MISSING}（空/未知/异单位/数量非正，判定码固定 {@code B-00}）。
 * 不存在「换算成功」这一档——S2 的入库口径不接受任何单位换算。</p>
 */
public final class NormalizedQuantity {

    public enum Outcome {
        OK, DATA_MISSING
    }

    /** 场景 B 六态决策表里「数据缺失、不得放行」的固定判定码。 */
    public static final String CODE_DATA_MISSING = "B-00";

    private final Outcome outcome;
    private final BigDecimal quantity;
    private final String unit;
    private final String code;
    private final String detail;

    private NormalizedQuantity(Outcome outcome, BigDecimal quantity, String unit, String code, String detail) {
        this.outcome = outcome;
        this.quantity = quantity;
        this.unit = unit;
        this.code = code;
        this.detail = detail;
    }

    public static NormalizedQuantity ok(BigDecimal quantity, String canonicalUnit) {
        return new NormalizedQuantity(Outcome.OK, quantity, canonicalUnit, null, null);
    }

    public static NormalizedQuantity dataMissing(String detail) {
        return new NormalizedQuantity(Outcome.DATA_MISSING, null, null, CODE_DATA_MISSING, detail);
    }

    public boolean isOk() {
        return outcome == Outcome.OK;
    }

    public Outcome outcome() {
        return outcome;
    }

    /** 仅 OK 时有值。 */
    public BigDecimal quantity() {
        return quantity;
    }

    /** 仅 OK 时为规范单位写法。 */
    public String unit() {
        return unit;
    }

    /** 仅 DATA_MISSING 时为 {@code B-00}。 */
    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    @Override
    public String toString() {
        return outcome == Outcome.OK
                ? "OK(" + quantity + " " + unit + ")"
                : "DATA_MISSING(" + detail + ")";
    }
}
