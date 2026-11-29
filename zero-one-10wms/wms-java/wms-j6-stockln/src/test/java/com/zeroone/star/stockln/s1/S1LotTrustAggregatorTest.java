package com.zeroone.star.stockln.s1;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 底座 A 批次可信度聚合的单测。
 *
 * <p>这些用例锁死的是「保守降档」这条产品承诺：只要同批次里有一行退货/手录/未标记，
 * 整批就不得再被当成高可信——否则低可信短保会漏进高门槛渠道，正是 PRD 里点名要防的黑洞。</p>
 */
class S1LotTrustAggregatorTest {

    private static S1LotTrustAggregator.SourceRow row(String cus, String goods, String pro, String source) {
        return new S1LotTrustAggregator.SourceRow(cus, goods, pro, source);
    }

    @Test
    @DisplayName("全行扫码/质检 = 高可信")
    void allScannedIsHigh() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "123456789", "2025-12-01", "SCAN"),
                row("1250", "123456789", "2025-12-01", "QC")));

        assertEquals(1, lots.size());
        assertEquals(S1LotTrustAggregator.TRUST_HIGH, lots.get(0).getLevel());
        assertEquals(2, lots.get(0).getRowCount());
        assertEquals("QC,SCAN", lots.get(0).getSources());
    }

    @Test
    @DisplayName("同批次混入退货回仓 = 整批降为低可信")
    void returnRowDowngradesWholeLot() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "123456789", "2026-01-01", "SCAN"),
                row("1250", "123456789", "2026-01-01", "RETURN")));

        assertEquals(S1LotTrustAggregator.TRUST_LOW, lots.get(0).getLevel());
        assertEquals("RETURN,SCAN", lots.get(0).getSources());
    }

    @Test
    @DisplayName("供应商声明 = 中可信")
    void supplierIsMedium() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(
                Arrays.asList(row("1250", "RL001", "2025-06-01", "SUPPLIER")));

        assertEquals(S1LotTrustAggregator.TRUST_MEDIUM, lots.get(0).getLevel());
    }

    @Test
    @DisplayName("扫码与供应商声明混合 = 取保守较低的中可信")
    void mixedSupplierAndScanIsMedium() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "RL001", "2025-06-01", "SCAN"),
                row("1250", "RL001", "2025-06-01", "SUPPLIER")));

        assertEquals(S1LotTrustAggregator.TRUST_MEDIUM, lots.get(0).getLevel());
    }

    @Test
    @DisplayName("来源缺失 = 未知，不得当成高可信")
    void missingSourceIsUnknown() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("710500", "RL001", "2026-03-01", "SCAN"),
                row("710500", "RL001", "2026-03-01", null)));

        assertEquals(S1LotTrustAggregator.TRUST_UNKNOWN, lots.get(0).getLevel());
    }

    @Test
    @DisplayName("脏值来源 = 未知")
    void dirtySourceIsUnknown() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(
                Arrays.asList(row("1250", "RL001", "2025-06-01", "SOMETHING_ELSE")));

        assertEquals(S1LotTrustAggregator.TRUST_UNKNOWN, lots.get(0).getLevel());
    }

    @Test
    @DisplayName("低可信优先于未知：同时出现仍判低可信")
    void lowWinsOverUnknown() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "RL001", "2025-06-01", "MANUAL"),
                row("1250", "RL001", "2025-06-01", null)));

        assertEquals(S1LotTrustAggregator.TRUST_LOW, lots.get(0).getLevel());
    }

    @Test
    @DisplayName("按批次键分组，不同生产日期互不影响")
    void groupsByLotKey() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "123456789", "2025-12-01", "SCAN"),
                row("1250", "123456789", "2026-01-01", "RETURN"),
                row("710500", "RL001", "2025-11-01", "MANUAL")));

        assertEquals(3, lots.size());
        assertEquals(S1LotTrustAggregator.TRUST_HIGH, lots.get(0).getLevel());
        assertEquals(S1LotTrustAggregator.TRUST_LOW, lots.get(1).getLevel());
        assertEquals(S1LotTrustAggregator.TRUST_LOW, lots.get(2).getLevel());
    }

    @Test
    @DisplayName("来源大小写与空白归一")
    void normalizesSourceToken() {
        List<S1LotTrustAggregator.LotTrust> lots = S1LotTrustAggregator.aggregate(Arrays.asList(
                row("1250", "123456789", "2025-12-01", " scan "),
                row("1250", "123456789", "2025-12-01", "Qc")));

        assertEquals(S1LotTrustAggregator.TRUST_HIGH, lots.get(0).getLevel());
        assertEquals("QC,SCAN", lots.get(0).getSources());
    }

    @Test
    @DisplayName("空输入返回空列表，不抛异常")
    void emptyInputIsSafe() {
        assertTrue(S1LotTrustAggregator.aggregate(null).isEmpty());
        assertTrue(S1LotTrustAggregator.aggregate(new ArrayList<>()).isEmpty());
    }
}
