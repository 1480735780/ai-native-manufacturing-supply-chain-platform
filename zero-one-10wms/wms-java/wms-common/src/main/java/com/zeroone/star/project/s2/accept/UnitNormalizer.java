package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 入库验收的确定性单位归一器（S2-M0a 底座）。
 *
 * <p>口径（S2-Pre-1，已定稿、不随策略签署变化）：<b>严格同单位直通</b>。
 *
 * <ul>
 *   <li>数量为 {@code null} 或 {@code <= 0} → {@code B-00 DATA_MISSING}；</li>
 *   <li>单据单位或期望单位为空 → {@code B-00}；</li>
 *   <li>任一侧不在 {@code s2_policy.yaml} 的规范单位/别名表里 → {@code B-00}（未知单位）；</li>
 *   <li>归一后不是同一个规范单位 → {@code B-00}（异单位），<b>绝不换算</b>；</li>
 *   <li>归一后相同 → {@code OK}，数量原样返回（精度由调用方按 {@code DECIMAL(18,3)} 落库）。</li>
 * </ul>
 *
 * <p>同义词（{@code 个}→{@code 件}）只是写法归一，不是换算；{@code 件} 与 {@code 箱} 永远不相等。</p>
 */
public final class UnitNormalizer {

    private final S2Policy policy;

    public UnitNormalizer(S2Policy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /**
     * @param rawUnit      单据上的单位写法（可为空）
     * @param quantity     数量（可为空）
     * @param expectedUnit 期望单位写法（来自主数据/采购口径，可为空）
     */
    public NormalizedQuantity normalize(String rawUnit, BigDecimal quantity, String expectedUnit) {
        if (quantity == null) {
            return NormalizedQuantity.dataMissing("数量缺失");
        }
        if (quantity.signum() <= 0) {
            return NormalizedQuantity.dataMissing("数量非正: " + quantity.toPlainString());
        }
        String raw = trimToNull(rawUnit);
        String expected = trimToNull(expectedUnit);
        if (raw == null) {
            return NormalizedQuantity.dataMissing("单位缺失");
        }
        if (expected == null) {
            return NormalizedQuantity.dataMissing("期望单位缺失");
        }
        String rawCanonical = policy.canonicalUnit(raw);
        if (rawCanonical == null) {
            return NormalizedQuantity.dataMissing("未知单位: " + raw);
        }
        String expectedCanonical = policy.canonicalUnit(expected);
        if (expectedCanonical == null) {
            return NormalizedQuantity.dataMissing("未知期望单位: " + expected);
        }
        if (!rawCanonical.equals(expectedCanonical)) {
            return NormalizedQuantity.dataMissing("异单位不允许换算: " + raw + "/" + expected);
        }
        return NormalizedQuantity.ok(quantity, rawCanonical);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
