package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 场景 B 六态确定性决策引擎（PRD v1.1 §7.1–§7.2，MECE 8 格、按编号顺序首个命中生效）。
 *
 * <p>硬约束：</p>
 * <ol>
 *   <li>安全类缺失（生产日期 / 保质期 / 温层 / 质检 / 必需实测温度 / 单位）一律 B-00，
 *       先于任何效期计算；</li>
 *   <li>质检与温度属于食品安全合规，B-01 / B-02 / B-03 永远优先于效期阈值，
 *       任何情况下不交给 Agent 做特采权衡；</li>
 *   <li>只有 B-06 唤起 Agent（{@link AcceptanceDecision#agentInvoked()} 为真）；</li>
 *   <li>阈值、周转天数、安全边际全部来自 {@link AcceptancePolicy}，本类不写死任何业务数值。</li>
 * </ol>
 *
 * <p>净剩余效期比例按渠道分别计算：
 * {@code r_net(c) = (剩余保质天数 - 周转天数(c)) / 总保质天数}。</p>
 */
public final class AcceptanceDecisionEngine {

    /** 计算比例统一保留 4 位，与 DDL 的 {@code DECIMAL(7,4)} 对齐。 */
    private static final int RATIO_SCALE = 4;

    public AcceptanceDecision evaluate(AcceptanceInput input, AcceptancePolicy policy) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(policy, "policy");

        List<String> missing = collectMissing(input);
        if (policy.temperatureRule() == null) {
            // 品类温层配置缺失属 B-00。策略装载层已 fail-fast，这里是最后一道防守：
            // 不判就会在拿实测温度求值时 NPE，等于把「缺配置」变成 500。
            missing.add("goods_temp_zone");
        }
        if (!missing.isEmpty()) {
            return decision("B-00", AcceptanceDecision.ZoneResult.DATA_MISSING, false, null, null, missing);
        }

        if (input.qcConclusion() == QcConclusion.FAILED) {
            return decision("B-01", AcceptanceDecision.ZoneResult.RED_REJECT, false, null, null, missing);
        }

        TemperatureRule.Verdict tempVerdict = null;
        if (input.recDegCelsius() != null) {
            tempVerdict = policy.temperatureRule().verdict(input.recDegCelsius());
        }
        if (tempVerdict == TemperatureRule.Verdict.OVER_IRREVERSIBLE) {
            return decision("B-02", AcceptanceDecision.ZoneResult.RED_REJECT, false, null, null, missing);
        }
        if (input.qcConclusion() == QcConclusion.PENDING
                || tempVerdict == TemperatureRule.Verdict.OVER_STANDARD) {
            return decision("B-03", AcceptanceDecision.ZoneResult.HOLD_RE_TEST, false, null, null, missing);
        }

        // 目标主渠道按入参（去空白后）解析：策略里必须有这一条且配置完整，否则 B-04。
        // 不能只看 policy.mainChannel()，否则传入未登记渠道时会在下面 main.turnoverDays() 处 NPE。
        String mainCode = input.targetMainChannel() == null ? null : input.targetMainChannel().trim();
        String missingConfig = policy.firstMissingConfig();
        if (mainCode == null || mainCode.isEmpty()) {
            missingConfig = "target_main_channel";
        } else {
            ChannelRule targetMain = policy.channel(mainCode);
            if (targetMain == null || !targetMain.configured()) {
                missingConfig = "main_channel_rule:" + mainCode;
            }
        }
        if (missingConfig != null) {
            missing.add(missingConfig);
            return decision("B-04", AcceptanceDecision.ZoneResult.POLICY_MISSING_MANUAL, false, null, null, missing);
        }

        int shelfLifeDays = input.shelfLifeDays();
        int remainingDays = shelfLifeDays - input.elapsedDays();
        Map<String, BigDecimal> ratios = new LinkedHashMap<String, BigDecimal>();
        for (ChannelRule rule : policy.sellableChannels()) {
            ratios.put(rule.code(), netRatio(remainingDays, rule.turnoverDays(), shelfLifeDays));
        }
        ChannelRule main = policy.channel(mainCode);
        BigDecimal mainRatio = netRatio(remainingDays, main.turnoverDays(), shelfLifeDays);
        ratios.put(mainCode, mainRatio);

        BigDecimal mainBarrier = main.threshold().add(policy.safetyMargin());
        if (mainRatio.compareTo(mainBarrier) >= 0) {
            return decision("B-05", AcceptanceDecision.ZoneResult.GREEN, false, mainRatio, ratios, missing);
        }
        for (Map.Entry<String, BigDecimal> entry : ratios.entrySet()) {
            ChannelRule rule = policy.channel(entry.getKey());
            if (rule != null && rule.sellable() && entry.getValue().compareTo(rule.threshold()) >= 0) {
                return decision("B-06", AcceptanceDecision.ZoneResult.HOLD_GRAY, true, mainRatio, ratios, missing);
            }
        }
        return decision("B-07", AcceptanceDecision.ZoneResult.RED_REJECT, false, mainRatio, ratios, missing);
    }

    /** {@code r_net(c) = (剩余保质天数 - 周转天数) / 总保质天数}，4 位小数。 */
    static BigDecimal netRatio(int remainingDays, Integer turnoverDays, int shelfLifeDays) {
        return BigDecimal.valueOf((long) remainingDays - turnoverDays)
                .divide(BigDecimal.valueOf(shelfLifeDays), RATIO_SCALE, RoundingMode.HALF_UP);
    }

    private List<String> collectMissing(AcceptanceInput input) {
        List<String> missing = new ArrayList<String>();
        if (input.proDate() == null) {
            missing.add("pro_data");
        }
        if (input.shelfLifeDays() == null || input.shelfLifeDays() <= 0) {
            missing.add("shelf_life_days");
        }
        // 验收日缺失会让 elapsedDays() 返回 null，后面拆箱即 NPE；它也是「生产日期 ≤ 验收日期」的前提。
        if (input.acceptanceDate() == null) {
            missing.add("acceptance_date");
        }
        if (!input.goodsTempZoneConfigured()) {
            missing.add("goods_temp_zone");
        }
        if (input.qcConclusion() == null) {
            missing.add("qc_conclusion");
        }
        if (input.temperatureRequired() && input.recDegCelsius() == null) {
            missing.add("rec_deg_celsius");
        }
        if (!input.unitNormalized()) {
            missing.add("unit");
        }
        if (input.proDate() != null && input.acceptanceDate() != null
                && input.proDate().isAfter(input.acceptanceDate())) {
            missing.add("pro_data_order");
        }
        return missing;
    }

    private AcceptanceDecision decision(String cell, AcceptanceDecision.ZoneResult zone, boolean agent,
                                        BigDecimal mainRatio, Map<String, BigDecimal> ratios,
                                        List<String> missing) {
        Map<String, BigDecimal> safeRatios = ratios == null
                ? new LinkedHashMap<String, BigDecimal>() : new LinkedHashMap<String, BigDecimal>(ratios);
        return new AcceptanceDecision(cell, zone, agent, mainRatio, safeRatios,
                new ArrayList<String>(missing));
    }
}
