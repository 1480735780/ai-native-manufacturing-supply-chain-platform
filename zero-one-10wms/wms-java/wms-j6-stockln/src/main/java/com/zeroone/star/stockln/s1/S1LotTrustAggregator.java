package com.zeroone.star.stockln.s1;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 底座 A 批次效期可信度聚合（纯函数，无框架依赖，便于单测）。
 *
 * <p>口径（PRD v1.0 §5.5.1 底座 A + 设计文档 §4.2 TBD-4 第一步）：
 * 先按 {@code (cus_code, goods_id, pro_data)} 把收货行归成批次，再取**保守最低**档：</p>
 * <ul>
 *   <li>任一行 {@code MANUAL/RETURN/LEGACY} → 整批 {@code LOW}；</li>
 *   <li>任一行来源缺失或不在白名单（脏数据） → 整批 {@code UNKNOWN}（不能因为「没人标」就当成高可信）；</li>
 *   <li>任一行 {@code SUPPLIER} → 整批 {@code MEDIUM}；</li>
 *   <li>全部 {@code SCAN/QC} → 整批 {@code HIGH}。</li>
 * </ul>
 *
 * <p>顺序上先判低可信、再判未知、再判中可信，是因为「保守」意味着宁可降档不可升档。</p>
 */
public final class S1LotTrustAggregator {

    public static final String TRUST_HIGH = "HIGH";
    public static final String TRUST_MEDIUM = "MEDIUM";
    public static final String TRUST_LOW = "LOW";
    public static final String TRUST_UNKNOWN = "UNKNOWN";

    // 用 Java 8 可编译的写法：init.sh 门禁的 mvn 默认跑 JDK 8，
    // Set.of/list.of 会让整条门禁在编译期失败（已踩过一次）。
    private static final Set<String> HIGH_SOURCES =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("SCAN", "QC")));
    private static final Set<String> MEDIUM_SOURCES =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("SUPPLIER")));
    private static final Set<String> LOW_SOURCES =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("MANUAL", "RETURN", "LEGACY")));

    private S1LotTrustAggregator() {
    }

    /** 单行来源入参：只带聚合需要的四个字段。 */
    public static final class SourceRow {
        private final String cusCode;
        private final String goodsId;
        private final String proData;
        private final String proSource;

        public SourceRow(String cusCode, String goodsId, String proData, String proSource) {
            this.cusCode = cusCode;
            this.goodsId = goodsId;
            this.proData = proData;
            this.proSource = proSource;
        }
    }

    /** 聚合结果：key 为批次三元组，value 为档位与统计。 */
    public static final class LotTrust {
        private final String cusCode;
        private final String goodsId;
        private final String proData;
        private int rowCount;
        private final Set<String> sources = new LinkedHashSet<>();
        private boolean hasLow;
        private boolean hasUnknown;
        private boolean hasMedium;
        private boolean hasHigh;

        private LotTrust(String keyCus, String keyGoods, String keyPro) {
            this.cusCode = keyCus;
            this.goodsId = keyGoods;
            this.proData = keyPro;
        }

        public String getCusCode() {
            return cusCode;
        }

        public String getGoodsId() {
            return goodsId;
        }

        public String getProData() {
            return proData;
        }

        public int getRowCount() {
            return rowCount;
        }

        public String getSources() {
            List<String> ordered = new ArrayList<>(sources);
            Collections.sort(ordered);
            return String.join(",", ordered);
        }

        public String getLevel() {
            if (hasLow) {
                return TRUST_LOW;
            }
            if (hasUnknown) {
                return TRUST_UNKNOWN;
            }
            if (hasMedium) {
                return TRUST_MEDIUM;
            }
            return hasHigh ? TRUST_HIGH : TRUST_UNKNOWN;
        }
    }

    /**
     * 聚合收货行为批次级可信度，保持首次出现顺序（便于前端/日志稳定对比）。
     */
    public static List<LotTrust> aggregate(List<SourceRow> rows) {
        Map<String, LotTrust> lots = new LinkedHashMap<>();
        if (rows == null) {
            return new ArrayList<>();
        }
        for (SourceRow row : rows) {
            if (row == null) {
                continue;
            }
            String key = row.cusCode + "|" + row.goodsId + "|" + row.proData;
            LotTrust lot = lots.computeIfAbsent(key, k -> new LotTrust(row.cusCode, row.goodsId, row.proData));
            lot.rowCount++;
            String source = normalize(row.proSource);
            lot.sources.add(source);
            if (LOW_SOURCES.contains(source)) {
                lot.hasLow = true;
            } else if (MEDIUM_SOURCES.contains(source)) {
                lot.hasMedium = true;
            } else if (HIGH_SOURCES.contains(source)) {
                lot.hasHigh = true;
            } else {
                // 空值/脏值一律记为未知：缺标记不等于高可信。
                lot.hasUnknown = true;
            }
        }
        return new ArrayList<>(lots.values());
    }

    /** 归一化：去空格、转大写，缺失记为 {@code UNKNOWN}。 */
    static String normalize(String raw) {
        if (raw == null) {
            return TRUST_UNKNOWN;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return TRUST_UNKNOWN;
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }
}
