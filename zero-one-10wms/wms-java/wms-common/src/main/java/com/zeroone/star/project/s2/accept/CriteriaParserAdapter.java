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
 *       与<b>温度</b>（{@code 2~8℃} / {@code ≤-18℃} / {@code <=-18℃} / {@code 25℃以下}）；</li>
 *   <li>按 {@code ， , ; ； 、} 切段，空段跳过；任一段两套正则都匹配不上就进入 {@code unparsed}，
 *       整份结果 {@link AcceptanceCriteria#isDataMissing()} 为真；</li>
 *   <li><b>整段判定</b>：命中片段之外只允许剩下「无实义的修饰词」（{@code 温度}、{@code 要求}、
 *       {@code 之间} 等）。若剩下任何实质文本（如 {@code 2~8℃且不可倒置} 里的 {@code 且不可倒置}），
 *       整段判为不可解析，不允许 {@code find()} 命中前半段就静默吞掉后半段；</li>
 *   <li>文本为空同样 {@code DATA_MISSING}（安全类条件缺失不得放行）；</li>
 *   <li>不做任何模糊匹配、不做 LLM 解析、不允许部分成功：要么全解析，要么整份按 B-00 处理。</li>
 * </ul>
 *
 * <p>保质期只把「月/年」折成天（口径来自 {@code s2_policy.yaml} 的 {@code shelfLife.daysPerUnit}，
 * 目前是 30/365 的日历约定，<b>待业务签署</b>）；温度一律按摄氏度原样比较。</p>
 */
public final class CriteriaParserAdapter {

    private static final String NUM = "(-?\\d+(?:\\.\\d+)?)";
    private static final String LTE = "(?:≤|<=)";
    private static final String GTE = "(?:≥|>=)";

    private static final Pattern TEMPERATURE_RANGE =
            Pattern.compile(NUM + "\\s*[~～至]\\s*" + NUM + "\\s*℃");
    private static final Pattern TEMPERATURE_LTE =
            Pattern.compile(LTE + "\\s*" + NUM + "\\s*℃");
    private static final Pattern TEMPERATURE_GTE =
            Pattern.compile(GTE + "\\s*" + NUM + "\\s*℃");
    private static final Pattern TEMPERATURE_BELOW =
            Pattern.compile(NUM + "\\s*℃\\s*(?:以下|以内)");
    private static final Pattern TEMPERATURE_ABOVE =
            Pattern.compile(NUM + "\\s*℃\\s*以上");
    private static final Pattern SHELF_LIFE =
            Pattern.compile("(?:保质期|有效期)[^0-9]{0,8}?(≥|>=|不少于|≤|<=|不超过)[^0-9]{0,6}?"
                    + NUM + "\\s*(个月|月|天|日|年)");

    private static final Pattern SEGMENT_SPLIT = Pattern.compile("[，,;；、\\n]+");

    /** 命中片段之外允许出现的无实义修饰词；除此之外的残留一律判不可解析。 */
    private static final Pattern NEUTRAL_FILLER = Pattern.compile(
            "[\\s:：。.、（）()\\[\\]【】]|温度|温控|实测|要求|需|应|保持|保存|存放|储存|贮存|条件"
                    + "|在|之间|以内|以内|内|以下|以上|左右|上下|的|为|是"
                    + "|冷藏|冷冻|常温|阴凉|干燥");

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
        Matcher range = wholeMatch(TEMPERATURE_RANGE, segment);
        if (range != null) {
            BigDecimal low = new BigDecimal(range.group(1));
            BigDecimal high = new BigDecimal(range.group(2));
            if (low.compareTo(high) > 0) {
                return null;
            }
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.BETWEEN, low, high, segment);
        }
        Matcher lte = wholeMatch(TEMPERATURE_LTE, segment);
        if (lte != null) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.LTE,
                    null, new BigDecimal(lte.group(1)), segment);
        }
        Matcher gte = wholeMatch(TEMPERATURE_GTE, segment);
        if (gte != null) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.GTE,
                    new BigDecimal(gte.group(1)), null, segment);
        }
        Matcher below = wholeMatch(TEMPERATURE_BELOW, segment);
        if (below != null) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.LTE,
                    null, new BigDecimal(below.group(1)), segment);
        }
        Matcher above = wholeMatch(TEMPERATURE_ABOVE, segment);
        if (above != null) {
            return AcceptanceCriterion.temperature(AcceptanceCriterion.Operator.GTE,
                    new BigDecimal(above.group(1)), null, segment);
        }
        return null;
    }

    private AcceptanceCriterion parseShelfLife(String segment) {
        Matcher matcher = wholeMatch(SHELF_LIFE, segment);
        if (matcher == null) {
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

    /**
     * 命中一次，且命中片段之外没有实质残留才算「整段匹配」。
     *
     * @return 命中且残留干净的 matcher；否则 null（调用方继续尝试下一套正则，最终判不可解析）
     */
    private Matcher wholeMatch(Pattern pattern, String segment) {
        Matcher matcher = pattern.matcher(segment);
        if (!matcher.find()) {
            return null;
        }
        String residue = segment.substring(0, matcher.start()) + segment.substring(matcher.end());
        String stripped = NEUTRAL_FILLER.matcher(residue).replaceAll("");
        if (!stripped.isEmpty()) {
            return null;
        }
        return matcher;
    }
}
