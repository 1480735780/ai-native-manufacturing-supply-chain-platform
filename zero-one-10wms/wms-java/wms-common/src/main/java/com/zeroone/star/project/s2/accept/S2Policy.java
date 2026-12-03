package com.zeroone.star.project.s2.accept;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-018 版本化策略配置 {@code s2_policy.yaml} 的内存快照。
 *
 * <p>本类只做「读进来 + 校验结构」，不做热重载：进程内加载一次，改文件必须重启并升 {@code version}。
 * 配置里目前只有单位归一与保质期文本换算两段，业务阈值（B-00 ~ B-07 六态决策表）仍为空数组，
 * 待业务签署后由 {@code criteria.ruleCells} 填入。</p>
 *
 * <p><b>红线</b>：同义词只解决写法差异，任何情况下都不做单位换算——{@code 个} 归一成 {@code 件}，
 * 但 {@code 件} 与 {@code 箱} 永远不相等，比较由 {@link UnitNormalizer} 判 {@code B-00 DATA_MISSING}。</p>
 */
public final class S2Policy {

    private final String version;
    private final String status;
    private final Set<String> canonicalUnits;
    private final Map<String, String> unitSynonyms;
    private final Map<String, Integer> shelfLifeDaysPerUnit;

    private S2Policy(String version, String status, Set<String> canonicalUnits,
                     Map<String, String> unitSynonyms, Map<String, Integer> shelfLifeDaysPerUnit) {
        this.version = version;
        this.status = status;
        this.canonicalUnits = canonicalUnits;
        this.unitSynonyms = unitSynonyms;
        this.shelfLifeDaysPerUnit = shelfLifeDaysPerUnit;
    }

    /** 解析 YAML；结构不全或类型不对一律抛 {@link S2PolicyException}（启动即失败，不吞异常）。 */
    public static S2Policy parse(InputStream in) {
        if (in == null) {
            throw new S2PolicyException("S2_POLICY_MISSING", "策略配置为空");
        }
        Object root;
        try {
            root = new Yaml().load(in);
        } catch (RuntimeException e) {
            throw new S2PolicyException("S2_POLICY_INVALID", "策略配置不是合法 YAML: " + e.getMessage());
        }
        if (!(root instanceof Map)) {
            throw new S2PolicyException("S2_POLICY_INVALID", "策略配置根节点必须是映射");
        }
        Map<?, ?> rootMap = (Map<?, ?>) root;

        String version = requiredString(rootMap, "version");
        String status = optionalString(rootMap, "status", "");
        Map<?, ?> units = requiredMap(rootMap, "units");
        List<?> canonicalList = requiredList(units, "canonical");
        Map<?, ?> synonymsMap = requiredMap(units, "synonyms");
        Map<?, ?> shelfLife = requiredMap(rootMap, "shelfLife");
        Map<?, ?> daysPerUnit = requiredMap(shelfLife, "daysPerUnit");

        Set<String> canonical = new LinkedHashSet<>();
        for (Object item : canonicalList) {
            String unit = asString(item, "units.canonical[]");
            canonical.add(unit);
        }
        if (canonical.isEmpty()) {
            throw new S2PolicyException("S2_POLICY_INVALID", "units.canonical 不能为空");
        }

        Map<String, String> synonyms = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : synonymsMap.entrySet()) {
            String alias = asString(e.getKey(), "units.synonyms 的键");
            String target = asString(e.getValue(), "units.synonyms." + alias);
            if (!canonical.contains(target)) {
                throw new S2PolicyException("S2_POLICY_INVALID",
                        "units.synonyms." + alias + " 指向未登记的规范单位: " + target);
            }
            synonyms.put(alias, target);
        }

        Map<String, Integer> days = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : daysPerUnit.entrySet()) {
            String unit = asString(e.getKey(), "shelfLife.daysPerUnit 的键");
            Object raw = e.getValue();
            if (!(raw instanceof Number)) {
                throw new S2PolicyException("S2_POLICY_INVALID",
                        "shelfLife.daysPerUnit." + unit + " 必须是整数");
            }
            int value = ((Number) raw).intValue();
            if (value <= 0) {
                throw new S2PolicyException("S2_POLICY_INVALID",
                        "shelfLife.daysPerUnit." + unit + " 必须为正");
            }
            days.put(unit, value);
        }

        return new S2Policy(version, status,
                Collections.unmodifiableSet(canonical),
                Collections.unmodifiableMap(synonyms),
                Collections.unmodifiableMap(days));
    }

    public String version() {
        return version;
    }

    public String status() {
        return status;
    }

    public Set<String> canonicalUnits() {
        return canonicalUnits;
    }

    /**
     * 写法归一：规范写法直接返回，别名返回其规范单位，未知写法返回 {@code null}（调用方按 B-00 处理）。
     */
    public String canonicalUnit(String rawUnit) {
        if (rawUnit == null) {
            return null;
        }
        String unit = rawUnit.trim();
        if (unit.isEmpty()) {
            return null;
        }
        if (canonicalUnits.contains(unit)) {
            return unit;
        }
        return unitSynonyms.get(unit);
    }

    /** 保质期文本单位 → 天；未登记返回 {@code null}（这一段只是文本折算，不是判定阈值）。 */
    public Integer daysPerUnit(String shelfLifeUnit) {
        if (shelfLifeUnit == null) {
            return null;
        }
        return shelfLifeDaysPerUnit.get(shelfLifeUnit.trim());
    }

    // ---------- YAML 结构断言 ----------

    private static String requiredString(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            throw new S2PolicyException("S2_POLICY_INVALID", "缺少必填项 " + key);
        }
        return String.valueOf(value).trim();
    }

    private static String optionalString(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null ? fallback : String.valueOf(value).trim();
    }

    private static Map<?, ?> requiredMap(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (!(value instanceof Map)) {
            throw new S2PolicyException("S2_POLICY_INVALID", key + " 必须是映射");
        }
        return (Map<?, ?>) value;
    }

    private static List<?> requiredList(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            return new ArrayList<>();
        }
        if (!(value instanceof List)) {
            throw new S2PolicyException("S2_POLICY_INVALID", key + " 必须是列表");
        }
        return (List<?>) value;
    }

    private static String asString(Object value, String where) {
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            throw new S2PolicyException("S2_POLICY_INVALID", where + " 必须是非空字符串");
        }
        return String.valueOf(value).trim();
    }
}
