package com.zeroone.star.project.s2.accept;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PRD v1.1 §7.1–§7.2 的 MECE 8 格与边界值（纯离线，不连库）。
 *
 * <p>用例的用意：把「顺序首命中」与「只有 B-06 唤起 Agent」这两条最容易写错的语义钉死。</p>
 */
class AcceptanceDecisionEngineTest {

    private static final LocalDate ACCEPT_DATE = LocalDate.of(2026, 12, 3);
    private static final TemperatureRule COLD =
            new TemperatureRule(new BigDecimal("-20"), new BigDecimal("-18"),
                    new BigDecimal("-25"), new BigDecimal("-15"));

    private final AcceptanceDecisionEngine engine = new AcceptanceDecisionEngine();

    // ---------- B-00 ----------

    @Test
    @DisplayName("B-00：保质期缺失，哪怕质检合格也不能进入效期判定")
    void b00WhenShelfLifeMissing() {
        AcceptanceDecision d = engine.evaluate(base().shelfLifeDays(null).build(), policy());
        assertEquals("B-00", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.DATA_MISSING, d.zoneResult());
        assertTrue(d.missingFields().contains("shelf_life_days"));
        assertFalse(d.agentInvoked());
    }

    @Test
    @DisplayName("B-00：生产日期晚于验收日期")
    void b00WhenProDateAfterAcceptance() {
        AcceptanceDecision d = engine.evaluate(base().proDate(ACCEPT_DATE.plusDays(1)).build(), policy());
        assertEquals("B-00", d.ruleCell());
        assertTrue(d.missingFields().contains("pro_data_order"));
    }

    @Test
    @DisplayName("B-00：温控品缺实测温度；单位未归一同样落 B-00")
    void b00WhenTemperatureOrUnitMissing() {
        AcceptanceDecision noTemp = engine.evaluate(base().recDegCelsius(null).build(), policy());
        assertEquals("B-00", noTemp.ruleCell());
        assertTrue(noTemp.missingFields().contains("rec_deg_celsius"));

        AcceptanceDecision badUnit = engine.evaluate(base().unitNormalized(false).build(), policy());
        assertEquals("B-00", badUnit.ruleCell());
        assertTrue(badUnit.missingFields().contains("unit"));
    }

    // ---------- B-01 / B-02 / B-03：安全优先于效期 ----------

    @Test
    @DisplayName("B-01：质检不合格优先于任何效期结论")
    void b01BeatsExpiry() {
        AcceptanceDecision d = engine.evaluate(base().qcConclusion(QcConclusion.FAILED)
                .shelfLifeDays(3650).build(), policy());
        assertEquals("B-01", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.RED_REJECT, d.zoneResult());
        assertFalse(d.agentInvoked());
    }

    @Test
    @DisplayName("B-02：超不可逆红线，即使质检合格也拒收")
    void b02Irreversible() {
        AcceptanceDecision d = engine.evaluate(base().recDegCelsius(new BigDecimal("-30")).build(), policy());
        assertEquals("B-02", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.RED_REJECT, d.zoneResult());
        assertFalse(d.agentInvoked());
    }

    @Test
    @DisplayName("B-03：待复检 / 超标未达红线，都进隔离复测")
    void b03Retest() {
        AcceptanceDecision pending = engine.evaluate(base().qcConclusion(QcConclusion.PENDING).build(), policy());
        assertEquals("B-03", pending.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.HOLD_RE_TEST, pending.zoneResult());

        AcceptanceDecision overTemp = engine.evaluate(base().recDegCelsius(new BigDecimal("-22")).build(), policy());
        assertEquals("B-03", overTemp.ruleCell());
        assertFalse(overTemp.agentInvoked());
    }

    // ---------- B-04 ----------

    @Test
    @DisplayName("B-04：主渠道配置缺失进人工证据卡，不猜默认值")
    void b04PolicyMissing() {
        AcceptancePolicy noMain = new AcceptancePolicy(null, new BigDecimal("0.05"), COLD,
                Arrays.asList(new ChannelRule("JD", 20, new BigDecimal("0.6"), true)), true);
        AcceptanceDecision d = engine.evaluate(base().build(), noMain);
        assertEquals("B-04", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.POLICY_MISSING_MANUAL, d.zoneResult());

        AcceptancePolicy noTurnover = new AcceptancePolicy("MAIN", new BigDecimal("0.05"), COLD,
                Arrays.asList(new ChannelRule("MAIN", null, new BigDecimal("0.6"), true)), true);
        assertEquals("B-04", engine.evaluate(base().build(), noTurnover).ruleCell());
    }

    // ---------- B-05 / B-06 / B-07 ----------

    @Test
    @DisplayName("B-05：主渠道净剩余效期达到 P_main + m 时直通")
    void b05Green() {
        AcceptanceDecision d = engine.evaluate(base().build(), policy());
        assertEquals("B-05", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.GREEN, d.zoneResult());
        assertEquals(0, new BigDecimal("0.7000").compareTo(d.netRatioMain()));
        assertFalse(d.agentInvoked());
    }

    @Test
    @DisplayName("B-05 边界：净比例恰好等于 P_main + m 也算达标")
    void b05ExactlyAtBarrier() {
        AcceptancePolicy policy = new AcceptancePolicy("MAIN", new BigDecimal("0.05"), COLD,
                Arrays.asList(new ChannelRule("MAIN", 25, new BigDecimal("0.6"), true)), true);
        AcceptanceDecision d = engine.evaluate(base().build(), policy);
        assertEquals("B-05", d.ruleCell());
        assertEquals(0, new BigDecimal("0.6500").compareTo(d.netRatioMain()));
    }

    @Test
    @DisplayName("B-06：主渠道不达标但存在可售渠道达标，唯一唤起 Agent 的一格")
    void b06GrayInvokesAgent() {
        AcceptanceDecision d = engine.evaluate(base().build(), policyWithMainTurnover(40));
        assertEquals("B-06", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.HOLD_GRAY, d.zoneResult());
        assertTrue(d.agentInvoked());
        assertEquals(0, new BigDecimal("0.5000").compareTo(d.netRatioMain()));
        assertEquals(0, new BigDecimal("0.8000").compareTo(d.channelNetRatios().get("JD")));
    }

    @Test
    @DisplayName("B-07：所有可售渠道都不达标即拒收；不可售渠道不参与救场")
    void b07RedWhenNoChannelQualifies() {
        AcceptancePolicy policy = new AcceptancePolicy("MAIN", new BigDecimal("0.05"), COLD,
                Arrays.asList(
                        new ChannelRule("MAIN", 40, new BigDecimal("0.6"), true),
                        new ChannelRule("JD", 30, new BigDecimal("0.6667"), true),
                        new ChannelRule("OFFLINE", 0, new BigDecimal("0.1"), false)), true);
        AcceptanceDecision d = engine.evaluate(base().build(), policy);
        assertEquals("B-07", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.RED_REJECT, d.zoneResult());
        assertFalse(d.agentInvoked());
        assertFalse(d.channelNetRatios().containsKey("OFFLINE"));
    }

    @Test
    @DisplayName("效期公式：r_net = (剩余天数 - 周转天数) / 总保质天数，负值也要算出来")
    void netRatioFormula() {
        assertEquals(0, new BigDecimal("-0.0500").compareTo(
                AcceptanceDecisionEngine.netRatio(90, 95, 100)));
        assertEquals(0, new BigDecimal("0.9000").compareTo(
                AcceptanceDecisionEngine.netRatio(90, 0, 100)));
    }

    @Test
    @DisplayName("B-00：验收日缺失（此前会在 elapsedDays() 处 NPE）")
    void b00WhenAcceptanceDateMissing() {
        AcceptanceDecision d = engine.evaluate(base().acceptanceDate(null).build(), policy());
        assertEquals("B-00", d.ruleCell());
        assertTrue(d.missingFields().contains("acceptance_date"));
        assertFalse(d.agentInvoked());
    }

    @Test
    @DisplayName("B-04：目标主渠道未登记在策略里（此前会在 main.turnoverDays() 处 NPE）")
    void b04WhenTargetMainChannelUnknown() {
        AcceptanceDecision d = engine.evaluate(base().targetMainChannel("PDD").build(), policy());
        assertEquals("B-04", d.ruleCell());
        assertEquals(AcceptanceDecision.ZoneResult.POLICY_MISSING_MANUAL, d.zoneResult());
        assertTrue(d.missingFields().contains("main_channel_rule:PDD"));
    }

    @Test
    @DisplayName("B-04：目标主渠道带空白时按去空白后解析，同样不 NPE")
    void b04WhenTargetMainChannelHasPadding() {
        AcceptanceDecision d = engine.evaluate(base().targetMainChannel("  PDD  ").build(), policy());
        assertEquals("B-04", d.ruleCell());
        assertTrue(d.missingFields().contains("main_channel_rule:PDD"));
    }

    @Test
    @DisplayName("B-04：主渠道已登记但缺阈值，不得按 0 参与计算")
    void b04WhenMainRuleLacksThreshold() {
        AcceptancePolicy broken = new AcceptancePolicy("MAIN", new BigDecimal("0.05"), COLD,
                Arrays.asList(new ChannelRule("MAIN", 40, null, true)), true);
        AcceptanceDecision d = engine.evaluate(base().build(), broken);
        assertEquals("B-04", d.ruleCell());
        assertTrue(d.missingFields().contains("main_channel_rule:MAIN"));
    }

    @Test
    @DisplayName("温层规则为 null 在策略装载时就 fail-fast，而不是留到判定时 NPE")
    void policyRejectsNullTemperatureRule() {
        assertThrows(NullPointerException.class,
                () -> new AcceptancePolicy("MAIN", new BigDecimal("0.05"), null,
                        Arrays.asList(new ChannelRule("MAIN", 40, new BigDecimal("0.6"), true)), true));
    }

    // ---------- 夹具 ----------

    private AcceptanceInput.Builder base() {
        return AcceptanceInput.builder()
                .proDate(LocalDate.of(2026, 11, 23))
                .acceptanceDate(ACCEPT_DATE)
                .shelfLifeDays(100)
                .goodsTempZoneConfigured(true)
                .qcConclusion(QcConclusion.GOOD)
                .temperatureRequired(true)
                .recDegCelsius(new BigDecimal("-19"))
                .unitNormalized(true)
                .targetMainChannel("MAIN");
    }

    private AcceptancePolicy policy() {
        return policyWithMainTurnover(20);
    }

    private AcceptancePolicy policyWithMainTurnover(int mainTurnover) {
        return new AcceptancePolicy("MAIN", new BigDecimal("0.05"), COLD,
                Arrays.asList(
                        new ChannelRule("MAIN", mainTurnover, new BigDecimal("0.6"), true),
                        new ChannelRule("JD", 10, new BigDecimal("0.6667"), true)), true);
    }
}
