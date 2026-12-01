package com.zeroone.star.outgoodsmanage.s1.whitelist;

import com.zeroone.star.outgoodsmanage.s1.mapper.S1OmStaWhitelistMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：出库单终态白名单判定（F-047）。
 * </p>
 *
 * <p>
 * 全部用例脱库：{@link S1OmStaWhitelistMapper} 是单方法接口，直接给 lambda 即可。
 * 真库路径由 {@code S1OmStaWhitelistMySqlIT} 覆盖。
 * </p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
class S1OmStaWhitelistResolverTest {

    private static final String WH = "WH-01";

    private static S1OmStaWhitelistRow row(String warehouse, String omSta, String effect, String qtySrc) {
        return new S1OmStaWhitelistRow(warehouse, omSta, effect, qtySrc);
    }

    private static S1OmStaWhitelistRow allow(String omSta) {
        return row("", omSta, S1OmStaWhitelistResolver.EFFECT_ALLOW, "base_goodscount");
    }

    private static S1OmStaWhitelistResolver resolverOf(List<S1OmStaWhitelistRow> rows) {
        S1OmStaWhitelistMapper mapper = warehouseCode -> rows;
        return new S1OmStaWhitelistResolver(mapper);
    }

    private static S1OmStaWhitelistResolver failingResolver() {
        S1OmStaWhitelistMapper mapper = warehouseCode -> {
            throw new IllegalStateException("Table 'zo_wms.md_om_sta_whitelist' doesn't exist");
        };
        return new S1OmStaWhitelistResolver(mapper);
    }

    // ---------------------------------------------------------------- 兜底路径

    @Test
    @DisplayName("表空：回退常量桶，复核完成放行、其它拒绝")
    void emptyTableFallsBackToConstants() {
        S1OmStaWhitelistResolver resolver = resolverOf(Collections.emptyList());
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed(WH, "已发运"));
        assertFalse(resolver.isAllowed(WH, "待复核"));
    }

    @Test
    @DisplayName("表不可读：不抛异常，回退常量桶")
    void unreadableTableFallsBackToConstants() {
        S1OmStaWhitelistResolver resolver = failingResolver();
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed(WH, "已删除"));
    }

    @Test
    @DisplayName("mapper 返回 null 等同于表空")
    void nullRowsFallsBackToConstants() {
        S1OmStaWhitelistResolver resolver = resolverOf(null);
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed(WH, "已回单"));
    }

    @Test
    @DisplayName("空/null 终态一律拒绝")
    void blankOmStaIsDenied() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(allow("复核完成")));
        assertFalse(resolver.isAllowed(WH, null));
        assertFalse(resolver.isAllowed(WH, ""));
        assertFalse(resolver.isAllowed(WH, "   "));
    }

    // ---------------------------------------------------------------- 表生效后

    @Test
    @DisplayName("表有数据：不再回退常量，未配置的终态默认拒绝")
    void tableWinsOverConstants() {
        // 表里只配了「已发运」，此时「复核完成」不能因为常量兜底而放行
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(allow("已发运")));
        assertTrue(resolver.isAllowed(WH, "已发运"));
        assertFalse(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed(WH, "待复核"));
    }

    @Test
    @DisplayName("全局 DENY 行生效")
    void globalDenyIsHonoured() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("", "已驳回", S1OmStaWhitelistResolver.EFFECT_DENY, "")));
        assertFalse(resolver.isAllowed(WH, "已驳回"));
    }

    // ---------------------------------------------------------------- 优先级

    @Test
    @DisplayName("仓库专属 DENY 覆盖全局 ALLOW")
    void specificDenyBeatsGlobalAllow() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                allow("复核完成"),
                row(WH, "复核完成", S1OmStaWhitelistResolver.EFFECT_DENY, "")));
        assertFalse(resolver.isAllowed(WH, "复核完成"));
        // 其它仓库不受专属行影响
        assertTrue(resolver.isAllowed("WH-02", "复核完成"));
    }

    @Test
    @DisplayName("仓库专属 ALLOW 覆盖全局 DENY")
    void specificAllowBeatsGlobalDeny() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("", "复核完成", S1OmStaWhitelistResolver.EFFECT_DENY, ""),
                row(WH, "复核完成", S1OmStaWhitelistResolver.EFFECT_ALLOW, "base_goodscount")));
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed("WH-02", "复核完成"));
    }

    @Test
    @DisplayName("同层级内 DENY 优先于 ALLOW（顺序无关）")
    void denyBeatsAllowWithinTier() {
        List<S1OmStaWhitelistRow> denyFirst = Arrays.asList(
                row("", "复核完成", S1OmStaWhitelistResolver.EFFECT_DENY, ""),
                allow("复核完成"));
        List<S1OmStaWhitelistRow> denyLast = Arrays.asList(
                allow("复核完成"),
                row("", "复核完成", S1OmStaWhitelistResolver.EFFECT_DENY, ""));
        assertFalse(new S1OmStaWhitelistResolver(w -> denyFirst).isAllowed(WH, "复核完成"));
        assertFalse(new S1OmStaWhitelistResolver(w -> denyLast).isAllowed(WH, "复核完成"));
    }

    @Test
    @DisplayName("其它仓库的专属行不影响本仓")
    void otherWarehouseRowsAreIgnored() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("WH-99", "复核完成", S1OmStaWhitelistResolver.EFFECT_ALLOW, "base_goodscount")));
        assertFalse(resolver.isAllowed(WH, "复核完成"));
    }

    // ---------------------------------------------------------------- 硬拒绝

    @Test
    @DisplayName("作废类即使在表里配成 ALLOW 也不扣减（D3 0 容忍）")
    void hardDenySetBeatsTable() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                allow("已删除"), allow("作废"), allow("已作废"),
                allow("取消"), allow("已取消"), allow("已驳回")));
        assertFalse(resolver.isAllowed(WH, "已删除"));
        assertFalse(resolver.isAllowed(WH, "作废"));
        assertFalse(resolver.isAllowed(WH, "已作废"));
        assertFalse(resolver.isAllowed(WH, "取消"));
        assertFalse(resolver.isAllowed(WH, "已取消"));
        assertFalse(resolver.isAllowed(WH, "已驳回"));
    }

    // ---------------------------------------------------------------- 数量口径

    @Test
    @DisplayName("ALLOW 行未声明 require_qty_src 则整行不生效")
    void allowRowWithoutQtySrcIsInert() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("", "复核完成", S1OmStaWhitelistResolver.EFFECT_ALLOW, "  ")));
        assertFalse(resolver.isAllowed(WH, "复核完成"));
    }

    @Test
    @DisplayName("ALLOW 行口径缺失时落到全局规则，不当作 DENY")
    void inertSpecificAllowFallsThroughToGlobal() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                allow("复核完成"),
                row(WH, "复核完成", S1OmStaWhitelistResolver.EFFECT_ALLOW, "")));
        assertTrue(resolver.isAllowed(WH, "复核完成"));
    }

    // ---------------------------------------------------------------- 规范化

    @Test
    @DisplayName("effect 大小写与空白、om_sta 首尾空白都被规范化")
    void normalizationIsForgiving() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("", " 复核完成 ", " deduct_allow ", " base_goodscount ")));
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertTrue(resolver.isAllowed(WH, "  复核完成  "));
    }

    @Test
    @DisplayName("未知 effect 值按 DENY 处理")
    void unknownEffectIsDenied() {
        S1OmStaWhitelistResolver resolver = resolverOf(Arrays.asList(
                row("", "复核完成", "SOMETHING_ELSE", "base_goodscount")));
        assertFalse(resolver.isAllowed(WH, "复核完成"));
    }

    // ---------------------------------------------------------------- 纯函数

    @Test
    @DisplayName("decide 收到空列表时仍走常量兜底")
    void decideWithEmptyRowsUsesFallback() {
        assertTrue(S1OmStaWhitelistResolver.decide(new ArrayList<>(), WH, "复核完成"));
        assertFalse(S1OmStaWhitelistResolver.decide(new ArrayList<>(), WH, "已发运"));
    }

    @Test
    @DisplayName("decide 对 null 行元素免疫")
    void decideToleratesNullRows() {
        List<S1OmStaWhitelistRow> rows = Arrays.asList((S1OmStaWhitelistRow) null, allow("复核完成"));
        assertTrue(S1OmStaWhitelistResolver.decide(rows, WH, "复核完成"));
    }

    @Test
    @DisplayName("isAllowedByFallback 与改造前常量桶逐项一致")
    void fallbackMatchesLegacyConstants() {
        assertTrue(S1OmStaWhitelistResolver.isAllowedByFallback("复核完成"));
        assertTrue(S1OmStaWhitelistResolver.isAllowedByFallback("  复核完成  "));
        assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback("已发运"));
        assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback("已回单"));
        assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback("待复核"));
        assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback(null));
        assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback("   "));
        for (String denied : Arrays.asList("已删除", "作废", "已作废", "取消", "已取消", "已驳回")) {
            assertFalse(S1OmStaWhitelistResolver.isAllowedByFallback(denied), denied);
        }
    }

    @Test
    @DisplayName("mapper 抛 RuntimeException 时降到兜底，不把异常漏给调用方")
    void resolverDoesNotLeakMapperExceptions() {
        S1OmStaWhitelistMapper mapper = warehouseCode -> {
            throw new RuntimeException("connection reset");
        };
        S1OmStaWhitelistResolver resolver = new S1OmStaWhitelistResolver(mapper);
        assertTrue(resolver.isAllowed(WH, "复核完成"));
        assertFalse(resolver.isAllowed(WH, "已发运"));
        // 仓库编码为 null 时按全局查，不能因此抛异常
        assertTrue(resolver.isAllowed(null, "复核完成"));
    }
}
