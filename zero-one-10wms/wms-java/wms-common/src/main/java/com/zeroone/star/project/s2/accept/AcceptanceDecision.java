package com.zeroone.star.project.s2.accept;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 场景 B 的一次判定结果（对应 {@code wm_s2_acceptance_record} 的关键列）。
 *
 * <p>{@code ruleCell} 是 PRD v1.1 §7.2 的 B-00 ~ B-07；{@code zoneResult} 是落库的六态之一。
 * {@code agentInvoked} 只有 B-06 为真——其余七格都在确定性代码里出结论，不交给 Agent。</p>
 */
public final class AcceptanceDecision {

    /** 落库六态（与 DDL 的 {@code zone_result} 注释逐字一致）。 */
    public enum ZoneResult {
        DATA_MISSING, RED_REJECT, HOLD_RE_TEST, POLICY_MISSING_MANUAL, GREEN, HOLD_GRAY
    }

    private final String ruleCell;
    private final ZoneResult zoneResult;
    private final boolean agentInvoked;
    private final BigDecimal netRatioMain;
    private final Map<String, BigDecimal> channelNetRatios;
    private final List<String> missingFields;

    public AcceptanceDecision(String ruleCell, ZoneResult zoneResult, boolean agentInvoked,
                              BigDecimal netRatioMain, Map<String, BigDecimal> channelNetRatios,
                              List<String> missingFields) {
        this.ruleCell = ruleCell;
        this.zoneResult = zoneResult;
        this.agentInvoked = agentInvoked;
        this.netRatioMain = netRatioMain;
        this.channelNetRatios = Collections.unmodifiableMap(channelNetRatios);
        this.missingFields = Collections.unmodifiableList(missingFields);
    }

    public String ruleCell() {
        return ruleCell;
    }

    public ZoneResult zoneResult() {
        return zoneResult;
    }

    public boolean agentInvoked() {
        return agentInvoked;
    }

    /** 主渠道净剩余效期比例，B-04/B-05/B-06/B-07 才有值。 */
    public BigDecimal netRatioMain() {
        return netRatioMain;
    }

    public Map<String, BigDecimal> channelNetRatios() {
        return channelNetRatios;
    }

    public List<String> missingFields() {
        return missingFields;
    }

    @Override
    public String toString() {
        return ruleCell + "/" + zoneResult + (agentInvoked ? "(agent)" : "");
    }
}
