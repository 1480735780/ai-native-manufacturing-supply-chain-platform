package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把验收标准文本解析成确定性条件（S2-M0a 底座）。
 *
 * <p>设计边界，刻意保守：</p>
 * <ul>
 *   <li>只认两类可写成正则、且判定无歧义的条件：<b>保质期</b>（{@code ≥ 6 个月} / {@code 不少于 30 天}）
 *       与<b>温度</b>（{@code 2~8℃} / {@code ≤-18℃} / {@code 25℃以下}）；</li>
 *   <li>按 {@code ， , ; ； 、} 切段，空段跳过；任一段两套正则都匹配不上就进入 {@code unparsed}，
 *       整份结果 {@link AcceptanceCriteria#isDataMissing()} 为真；</li>
 *   <li>文本为空同样 {@code DATA_MISSING}（安全类条件缺失不得放行）；</li>
 *   <li>不做任何模糊匹配、不做 LLM 解析、不允许部分成功：要么全解析，要么整份按 B-00 处理。</li>
 * </ul>
 *
 * <p>保质期只把「月/年」折成天（口径来自 {@code s2_policy.yaml} 的 {@code shelfLife.daysPerUnit}，
 * 目前是 30/365 的日历约定，<b>待业务签署</b>）；温度一律按摄氏度原样比较。</p>
 */
public final class CriteriaParserAdapter {

    private static final Pattern TEMPERATURE_RANGE =
            Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*[~～至]\\s*(-?\\d+(?:\\.\\d+)?)\\s*℃");
    private static final Pattern TEMPERATURE_LTE =
            Pattern.compile("≤\\s*(-?\\d+(?:\\.\\d+)?)\\s*℃");
    private static final Pattern TEMPERATURE_GTE =
            Pattern.compile("≥\\s*(-?\\d+(?:\\.\\d+)?)\\s*℃");
    private static final Pattern TEMPERATURE_BELOW =
            Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*℃\\s*(?:以下|以内)");
    private static final Pattern TEMPERATURE_ABOVE =
            Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*℃\\s*以上");
    private static final Pattern SHELF_LIFE =
            Pattern.compile("(?:保质期|有效期)[^0-9]{0,8}?(≥|>=|不少于|≤|<=|不超过)[^0-9]{0,6}?"
                    + "(\\d+(?:\\.\\d+)?)\\s*(个月|月|天|日|年)");

    private static final Pattern SEGMENT_SPLIT = Pattern.compile("[，,;；、\\n]+");

    private final S2Policy policy;

    public CriteriaParserAdapter(S2Policy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    public AcceptanceCriteria parse(String text) {
        List<AcceptanceCriterion> criteria = new ArrayList<>();
        List<String> unparsed = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) {
            return new AcceptanceCriteria(policy.version(), criteria, unparsed, true);
        }
        for (String rawSegment : SEGMENT_SPLIT.split(text)) {
            String segment = rawSegment.trim();
            if (segment.isEmpty()) {
                continue;
            }
            AcceptanceCriterion criterion = parseTemperature(segment);
            if (criterion == null) {
                criterion = parseShelfLife(segment);
            }
            if (criterion == null) {
                unparsed.add(segment);
            } else {
                criteria.add(criterion);
            }
        }
        boolean blank = criteria.isEmpty() && unparsed.isEmpty();
        return new AcceptanceCriteria(policy.version(), criteria, unparsed, blank);
    }

    private AcceptanceCriterion parseTemperature(String segment) {
        Matcher range = TEMPERATURE_RANGE.matcher(segment);
        if (range.find()) {
            BigDecimal low = new BigDecimal(range.group(1));
            BigDecimal high = new BigDecimal(range.group(2));
            if (low.compareTo(high) > 0) {
                return null;
            }
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.BETWEEN, low, high, segment);
        }
        Matcher lte = TEMPERATURE_LTE.matcher(segment);
        if (lte.find()) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.LTE,
                    new BigDecimal(lte.group(1)), null, segment);
        }
        Matcher gte = TEMPERATURE_GTE.matcher(segment);
        if (gte.find()) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.GTE,
                    new BigDecimal(gte.group(1)), null, segment);
        }
        Matcher below = TEMPERATURE_BELOW.matcher(segment);
        if (below.find()) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.LTE,
                    new BigDecimal(below.group(1)), null, segment);
        }
        Matcher above = TEMPERATURE_ABOVE.matcher(segment);
        if (above.find()) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.GTE,
                    new BigDecimal(above.group(1)), null, segment);
        }
        return null;
    }

    private AcceptanceCriterion parseShelfLife(String segment) {
        Matcher matcher = SHELF_LIFE.matcher(segment);
        if (!matcher.find()) {
            return null;
        }
        String operatorText = matcher.group(1);
        BigDecimal value = new BigDecimal(matcher.group(2));
        String unit = matcher.group(3);
        Integer daysPerUnit = policy.daysPerUnit(unit);
        if (daysPerUnit == null) {
            return null;
        }
        BigDecimal days = value.multiply(BigDecimal.valueOf(daysPerUnit));
        AcceptanceCriterion.Operator operator =
                operatorText.startsWith("≤") || operatorText.startsWith("<=") || operatorText.contains("不超过")
                        ? AcceptanceCriterion.Operator.LTE
                        : AcceptanceCriterion.Operator.GTE;
        return AcceptanceCriterion.shelfLife(operator, days, segment);
    }
}
