package com.zeroone.star.project.s1.event;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：规范化 JSON 与 biz_key 哈希的契约测试
 * </p>
 *
 * <p>
 * 这套断言存在的理由：{@code wm_ops_state_event.biz_key_hash} 是幂等判定的唯一依据，
 * 一旦规范化结果随 JDK/依赖版本漂移，历史哈希与当期哈希就对不上，重复上报会被当成新样本。
 * 因此这里把「键序、数值写法、字符串转义」三件事都钉成可回归的断言。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1CanonicalJsonTest {

    @Test
    @DisplayName("对象键按 Unicode 升序输出，与插入顺序无关")
    void canonicalizeSortsKeys() {
        Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("b", 1);
        ordered.put("a", 2);
        assertEquals("{\"a\":2,\"b\":1}", S1CanonicalJson.canonicalize(ordered));

        Map<String, Object> reversed = new LinkedHashMap<>();
        reversed.put("a", 2);
        reversed.put("b", 1);
        assertEquals(S1CanonicalJson.canonicalize(ordered), S1CanonicalJson.canonicalize(reversed));
    }

    @Test
    @DisplayName("嵌套对象与数组递归规范化")
    void canonicalizeNested() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("y", 1);
        inner.put("x", 2);
        Map<String, Object> arrayHolder = new LinkedHashMap<>();
        arrayHolder.put("b", 2);
        // 只支持 Collection，不支持裸数组：裸数组的元素类型不受控，容易混进不可复现的对象。
        arrayHolder.put("a", Arrays.asList(3, inner));

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("z", arrayHolder);
        assertEquals("{\"z\":{\"a\":[3,{\"x\":2,\"y\":1}],\"b\":2}}",
                S1CanonicalJson.canonicalize(root));
    }

    @Test
    @DisplayName("标量写法固定：null / 布尔 / 整型 / 小数不用科学计数法")
    void canonicalizeScalars() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("n", null);
        map.put("t", Boolean.TRUE);
        map.put("i", 42);
        map.put("l", 42L);
        map.put("d", new BigDecimal("1.500"));
        assertEquals("{\"d\":1.5,\"i\":42,\"l\":42,\"n\":null,\"t\":true}",
                S1CanonicalJson.canonicalize(map));
    }

    @Test
    @DisplayName("BigDecimal 零与 double 整数值不发生指数化")
    void canonicalizeZeroAndDouble() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("a", new BigDecimal("0.000"));
        map.put("b", 100.0d);
        map.put("c", 100.0f);
        assertEquals("{\"a\":0,\"b\":100,\"c\":100}", S1CanonicalJson.canonicalize(map));
    }

    @Test
    @DisplayName("double 的 NaN / Infinity 直接拒绝，不产出不可复现写法")
    void canonicalizeRejectsNonFinite() {
        Map<String, Object> nan = new LinkedHashMap<>();
        nan.put("a", Double.NaN);
        assertThrows(IllegalArgumentException.class, () -> S1CanonicalJson.canonicalize(nan));

        Map<String, Object> infinite = new LinkedHashMap<>();
        infinite.put("a", Double.POSITIVE_INFINITY);
        assertThrows(IllegalArgumentException.class, () -> S1CanonicalJson.canonicalize(infinite));
    }

    @Test
    @DisplayName("只转义引号、反斜杠与控制字符，非 ASCII 原样保留")
    void canonicalizeEscapes() {
        // 拼出 a"b\c<LF>d<TAB>e<0x01>f中文：源码里不放原始控制字符，避免编辑器/校验工具改写。
        String raw = "a\"b\\c" + '\n' + "d" + '\t' + "e" + ((char) 1) + "f中文";
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("k", raw);
        assertEquals("{\"k\":\"a\\\"b\\\\c\\nd\\te\\u0001f中文\"}",
                S1CanonicalJson.canonicalize(map));
    }

    @Test
    @DisplayName("不支持的类型显式失败，绝不静默 toString 出不可复现字符串")
    void canonicalizeRejectsUnsupportedType() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("a", new Object());
        assertThrows(IllegalArgumentException.class, () -> S1CanonicalJson.canonicalize(map));
    }

    @Test
    @DisplayName("SHA-256 与标准向量一致（小写 hex）")
    void sha256MatchesStandardVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                S1CanonicalJson.sha256Hex(""));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                S1CanonicalJson.sha256Hex("abc"));
    }

    @Test
    @DisplayName("同一业务键不同插入顺序得到同一哈希（幂等判定的前提）")
    void sha256IsStableForSameBizKey() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("wh", "W01");
        first.put("entity_type", "WM_OM_QM_I");
        first.put("entity_id", "T-1");
        first.put("stage", "TASK_CONFIRM");
        first.put("action", "COMPLETED");
        first.put("attempt_seq", 1);
        first.put("biz_seq", "");

        Map<String, Object> second = new LinkedHashMap<>();
        second.put("biz_seq", "");
        second.put("attempt_seq", 1);
        second.put("action", "COMPLETED");
        second.put("stage", "TASK_CONFIRM");
        second.put("entity_id", "T-1");
        second.put("entity_type", "WM_OM_QM_I");
        second.put("wh", "W01");

        String firstHash = S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(first));
        String secondHash = S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(second));
        assertEquals(firstHash, secondHash);
        assertEquals(64, firstHash.length());
        assertTrue(firstHash.matches("[0-9a-f]{64}"), "哈希必须是小写 hex：" + firstHash);
    }

    @Test
    @DisplayName("attempt_seq 与 biz_seq 变化必须改变哈希（否则二次作业会被误判重复）")
    void differentAttemptOrBizSeqChangesHash() {
        assertEquals(0, hash("T-1", 1, "").compareTo(hash("T-1", 1, "")));
        assertTrue(!hash("T-1", 1, "").equals(hash("T-1", 2, "")),
                "attempt_seq 变化必须改变哈希");
        assertTrue(!hash("T-1", 1, "").equals(hash("T-1", 1, "回单完成")),
                "biz_seq 变化必须改变哈希");
    }

    private String hash(String entityId, int attemptSeq, String bizSeq) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("wh", "W01");
        key.put("entity_type", "WM_OM_QM_I");
        key.put("entity_id", entityId);
        key.put("stage", "TASK_CONFIRM");
        key.put("action", "COMPLETED");
        key.put("attempt_seq", attemptSeq);
        key.put("biz_seq", bizSeq);
        return S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(key));
    }
}
