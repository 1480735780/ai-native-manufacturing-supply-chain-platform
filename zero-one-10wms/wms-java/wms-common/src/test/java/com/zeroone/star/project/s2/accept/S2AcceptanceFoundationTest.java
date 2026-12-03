package com.zeroone.star.project.s2.accept;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S2-M0a 底座（策略快照 / 单位归一 / 条件解析）的离线用例。
 *
 * <p>只依赖仓库里的 {@code wms-agent/config/s2_policy.yaml}，不需要数据库与 Spring 容器。</p>
 */
class S2AcceptanceFoundationTest {

    private static S2Policy policy;
    private static UnitNormalizer unitNormalizer;
    private static CriteriaParserAdapter criteriaParser;

    @BeforeAll
    static void loadPolicy() throws Exception {
        Path file = locatePolicyFile();
        try (InputStream in = Files.newInputStream(file)) {
            policy = S2Policy.parse(in);
        }
        unitNormalizer = new UnitNormalizer(policy);
        criteriaParser = new CriteriaParserAdapter(policy);
    }

    // ---------- 策略快照 ----------

    @Test
    @DisplayName("真实策略文件可解析，版本与状态是草稿")
    void realPolicyParses() {
        assertEquals("v0.1.0-draft", policy.version());
        assertEquals("draft", policy.status());
        assertEquals("件", policy.canonicalUnit("个"));
        assertEquals("件", policy.canonicalUnit("PCS"));
        assertEquals("箱", policy.canonicalUnit("箱"));
        assertNull(policy.canonicalUnit("盒"));
        assertEquals(Integer.valueOf(30), policy.daysPerUnit("个月"));
        assertEquals(Integer.valueOf(365), policy.daysPerUnit("年"));
    }

    @Test
    @DisplayName("同义词指向未登记单位时拒绝加载")
    void synonymToUnknownUnitRejected() {
        String yaml = "version: \"v-test\"\n"
                + "units:\n"
                + "  canonical: [\"件\"]\n"
                + "  synonyms:\n"
                + "    \"个\": \"盒\"\n"
                + "shelfLife:\n"
                + "  daysPerUnit:\n"
                + "    \"天\": 1\n";
        S2PolicyException e = assertThrows(S2PolicyException.class,
                () -> S2Policy.parse(stream(yaml)));
        assertEquals("S2_POLICY_INVALID", e.errorCode());
    }

    @Test
    @DisplayName("缺 version 或结构错位一律拒绝加载")
    void malformedPolicyRejected() {
        S2PolicyException noVersion = assertThrows(S2PolicyException.class,
                () -> S2Policy.parse(stream("units:\n  canonical: [\"件\"]\n  synonyms: {}\n"
                        + "shelfLife:\n  daysPerUnit:\n    \"天\": 1\n")));
        assertEquals("S2_POLICY_INVALID", noVersion.errorCode());

        S2PolicyException noUnits = assertThrows(S2PolicyException.class,
                () -> S2Policy.parse(stream("version: \"v-test\"\nshelfLife:\n  daysPerUnit: {}\n")));
        assertEquals("S2_POLICY_INVALID", noUnits.errorCode());
    }

    // ---------- 单位归一 ----------

    @Test
    @DisplayName("严格同单位直通：规范写法与同义词都通过")
    void sameUnitPassesThrough() {
        NormalizedQuantity a = unitNormalizer.normalize("件", new BigDecimal("10"), "件");
        assertTrue(a.isOk());
        assertEquals("件", a.unit());
        assertEquals(0, new BigDecimal("10").compareTo(a.quantity()));

        NormalizedQuantity b = unitNormalizer.normalize("PCS", new BigDecimal("3.500"), "件");
        assertTrue(b.isOk());
        assertEquals("件", b.unit());
    }

    @Test
    @DisplayName("异单位不允许换算：件 与 箱 不同")
    void differentUnitIsDataMissing() {
        NormalizedQuantity r = unitNormalizer.normalize("个", new BigDecimal("1"), "箱");
        assertFalse(r.isOk());
        assertEquals(NormalizedQuantity.CODE_DATA_MISSING, r.code());
        assertTrue(r.detail().contains("异单位"), r.detail());
    }

    @Test
    @DisplayName("未知单位一律 B-00，即使两侧写法一样")
    void unknownUnitIsDataMissing() {
        NormalizedQuantity r = unitNormalizer.normalize("盒", new BigDecimal("1"), "盒");
        assertFalse(r.isOk());
        assertEquals("B-00", r.code());
        assertTrue(r.detail().contains("未知单位"), r.detail());
    }

    @Test
    @DisplayName("数量为空或非正、单位为空：全部 B-00")
    void quantityAndUnitGapsAreDataMissing() {
        assertFalse(unitNormalizer.normalize("件", null, "件").isOk());
        assertFalse(unitNormalizer.normalize("件", BigDecimal.ZERO, "件").isOk());
        assertFalse(unitNormalizer.normalize("件", new BigDecimal("-1"), "件").isOk());
        assertFalse(unitNormalizer.normalize("  ", new BigDecimal("1"), "件").isOk());
        assertFalse(unitNormalizer.normalize("件", new BigDecimal("1"), null).isOk());
    }

    // ---------- 条件解析 ----------

    @Test
    @DisplayName("温度区间与单向阈值")
    void temperatureParsed() {
        AcceptanceCriteria range = criteriaParser.parse("2~8℃");
        assertFalse(range.isDataMissing());
        assertEquals(1, range.criteria().size());
        AcceptanceCriterion c = range.criteria().get(0);
        assertEquals(AcceptanceCriterion.Kind.TEMPERATURE, c.kind());
        assertEquals(AcceptanceCriterion.Operator.BETWEEN, c.operator());
        assertEquals(0, new BigDecimal("2").compareTo(c.lower()));
        assertEquals(0, new BigDecimal("8").compareTo(c.upper()));

        AcceptanceCriterion lte = criteriaParser.parse("≤-18℃").criteria().get(0);
        assertEquals(AcceptanceCriterion.Operator.LTE, lte.operator());
        assertEquals(0, new BigDecimal("-18").compareTo(lte.upper()));

        AcceptanceCriterion below = criteriaParser.parse("25℃以下").criteria().get(0);
        assertEquals(AcceptanceCriterion.Operator.LTE, below.operator());

        AcceptanceCriterion above = criteriaParser.parse("-18℃以上").criteria().get(0);
        assertEquals(AcceptanceCriterion.Operator.GTE, above.operator());
    }

    @Test
    @DisplayName("保质期折天：≥6 个月 = ≥180 天，且上下界方向正确")
    void shelfLifeParsed() {
        AcceptanceCriterion sixMonths = criteriaParser.parse("保质期≥6个月").criteria().get(0);
        assertEquals(AcceptanceCriterion.Operator.GTE, sixMonths.operator());
        assertEquals(0, new BigDecimal("180").compareTo(sixMonths.lower()));
        assertEquals("天", sixMonths.unit());

        AcceptanceCriterion thirtyDays = criteriaParser.parse("有效期不少于30天").criteria().get(0);
        assertEquals(0, new BigDecimal("30").compareTo(thirtyDays.lower()));

        AcceptanceCriterion atMost = criteriaParser.parse("保质期不超过12个月").criteria().get(0);
        assertEquals(AcceptanceCriterion.Operator.LTE, atMost.operator());
        assertEquals(0, new BigDecimal("360").compareTo(atMost.lower()));
    }

    @Test
    @DisplayName("空文本按数据缺失处理")
    void blankCriteriaIsDataMissing() {
        AcceptanceCriteria blank = criteriaParser.parse("   ");
        assertTrue(blank.blank());
        assertTrue(blank.isDataMissing());
        assertTrue(criteriaParser.parse(null).isDataMissing());
    }

    @Test
    @DisplayName("任何一段解析不了，整份判缺失（不允许部分成功）")
    void unparsedSegmentMakesWholeCriteriaMissing() {
        AcceptanceCriteria mixed = criteriaParser.parse("保质期≥6个月，包装完好");
        assertEquals(1, mixed.criteria().size());
        assertEquals(1, mixed.unparsed().size());
        assertTrue(mixed.isDataMissing());

        AcceptanceCriteria reversed = criteriaParser.parse("8~2℃");
        assertTrue(reversed.isDataMissing());
        assertEquals(1, reversed.unparsed().size());
    }

    @Test
    @DisplayName("ASCII 比较符与无实义修饰词都能整段解析")
    void asciiOperatorsAndNeutralFillersParse() {
        AcceptanceCriteria ascii = criteriaParser.parse("温度<=-18℃");
        assertEquals(1, ascii.criteria().size());
        assertEquals(AcceptanceCriterion.Operator.LTE, ascii.criteria().get(0).operator());
        assertEquals(0, new BigDecimal("-18").compareTo(ascii.criteria().get(0).upper()));

        AcceptanceCriteria gte = criteriaParser.parse("要求 >= 2℃");
        assertEquals(AcceptanceCriterion.Operator.GTE, gte.criteria().get(0).operator());
        assertEquals(0, new BigDecimal("2").compareTo(gte.criteria().get(0).lower()));

        AcceptanceCriteria neutral = criteriaParser.parse("2~8℃冷藏");
        assertFalse(neutral.isDataMissing());
        assertEquals(1, neutral.criteria().size());
    }

    @Test
    @DisplayName("命中片段之外还有实质文本时整段判不可解析（不允许 find 静默吞掉后半段）")
    void trailingTextOutsideMatchIsRejected() {
        AcceptanceCriteria mixedTemp = criteriaParser.parse("2~8℃且不可倒置");
        assertTrue(mixedTemp.isDataMissing());
        assertEquals(1, mixedTemp.unparsed().size());
        assertEquals(0, mixedTemp.criteria().size());

        AcceptanceCriteria mixedShelf = criteriaParser.parse("保质期≥6个月并附合格证");
        assertTrue(mixedShelf.isDataMissing());

        AcceptanceCriteria twoRanges = criteriaParser.parse("2~8℃至-18℃");
        assertTrue(twoRanges.isDataMissing());
    }

    @Test
    @DisplayName("解析结果带上策略版本，便于留痕")
    void criteriaCarriesPolicyVersion() {
        assertEquals(policy.version(), criteriaParser.parse("2~8℃").policyVersion());
    }

    // ---------- 工具 ----------

    private static InputStream stream(String yaml) {
        return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    }

    /** 从模块目录逐级上溯到仓库根，定位 {@code wms-agent/config/s2_policy.yaml}。 */
    private static Path locatePolicyFile() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve("wms-agent").resolve("config").resolve("s2_policy.yaml");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 wms-agent/config/s2_policy.yaml");
    }
}
