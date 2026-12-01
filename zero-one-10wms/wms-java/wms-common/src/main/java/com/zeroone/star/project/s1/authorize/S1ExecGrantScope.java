package com.zeroone.star.project.s1.authorize;

import com.zeroone.star.project.s1.event.S1CanonicalJson;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** RFC 8785 范围哈希：warehouse/cusCodes/entityIds，数组排序去重。 */
public final class S1ExecGrantScope {

    private static final String WAREHOUSE = "warehouse";
    private static final String CUS_CODES = "cusCodes";
    private static final String ENTITY_IDS = "entityIds";

    private S1ExecGrantScope() {
    }

    public static String hash(
            String warehouse, Collection<String> cusCodes, Collection<String> entityIds) {
        return S1CanonicalJson.sha256Hex(canonicalJson(warehouse, cusCodes, entityIds));
    }

    public static String canonicalJson(
            String warehouse, Collection<String> cusCodes, Collection<String> entityIds) {
        if (warehouse == null || warehouse.trim().isEmpty()) {
            throw new IllegalArgumentException("warehouse 必须是非空字符串");
        }
        Map<String, Object> scope = new TreeMap<>();
        scope.put(WAREHOUSE, warehouse.trim());
        scope.put(CUS_CODES, normalizeForVerify(cusCodes, CUS_CODES));
        scope.put(ENTITY_IDS, normalizeForVerify(entityIds, ENTITY_IDS));
        return S1CanonicalJson.canonicalize(scope);
    }

    public static List<String> normalizeForVerify(Collection<String> values, String field) {
        TreeSet<String> normalized = new TreeSet<>();
        if (values != null) {
            for (String value : values) {
                if (value == null || value.trim().isEmpty()) {
                    throw new IllegalArgumentException(field + " 必须是非空字符串");
                }
                normalized.add(value.trim());
            }
        }
        return new ArrayList<>(normalized);
    }
}
