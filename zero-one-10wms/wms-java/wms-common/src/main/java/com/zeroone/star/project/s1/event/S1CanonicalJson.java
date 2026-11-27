package com.zeroone.star.project.s1.event;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * 描述：S1 规范化 JSON（Canonical JSON）与 SHA-256 工具
 * </p>
 *
 * <p>
 * 用途：{@code wm_ops_state_event.biz_key_hash} 必须可复现——同一业务事实无论由哪个节点、
 * 哪次重试产生，算出来的哈希必须完全一致，否则唯一键幂等会失效。
 * 因此这里不使用任何依赖实现细节的序列化器（Jackson/Fastjson 的字段顺序、
 * BigDecimal 写法、转义策略都随版本变化），而是自己实现一个最小子集：
 * </p>
 * <ul>
 *     <li>对象键按 Unicode 码点升序排列（{@link String#compareTo}）；</li>
 *     <li>字符串只转义 {@code "} {@code \} 与 U+0000~U+001F，其中
 *     {@code \b \f \n \r \t} 用短转义，其余控制字符用 {@code \\u00XX}；
 *     非 ASCII 字符原样保留 UTF-8（不做 {@code \\uXXXX} 转义），与 RFC 8785 一致；</li>
 *     <li>数字不做浮点格式化：{@link BigDecimal} 去尾零后取 plain string，
 *     双精度按 {@link BigDecimal#valueOf(double)} 转文本，禁止出现 {@code 1.0E+2} 这类写法；</li>
 *     <li>只支持对象/数组/字符串/布尔/null/数字，遇到其它类型直接抛异常——
 *     宁可显式失败，也不产生「看起来算出来了但其实不可复现」的哈希。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1CanonicalJson {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final String SHA_256 = "SHA-256";

    private S1CanonicalJson() {
    }

    /**
     * 生成规范化 JSON 文本。
     *
     * @param source 待序列化对象（键必须为 String）
     * @return 规范化 JSON
     */
    public static String canonicalize(Map<String, ?> source) {
        StringBuilder builder = new StringBuilder(192);
        writeObject(builder, source);
        return builder.toString();
    }

    /**
     * 计算 UTF-8 字节的 SHA-256 小写十六进制串。
     */
    public static String sha256Hex(String text) {
        if (text == null) {
            throw new IllegalArgumentException("S1 canonical json 不能为 null");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(SHA_256);
            byte[] hashed = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[hashed.length * 2];
            for (int i = 0; i < hashed.length; i++) {
                int value = hashed[i] & 0xFF;
                out[i * 2] = HEX[value >>> 4];
                out[i * 2 + 1] = HEX[value & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256，走到这里说明运行环境已不可信。
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    private static void writeObject(StringBuilder builder, Map<String, ?> source) {
        builder.append('{');
        List<String> keys = new ArrayList<>(source.size());
        for (String key : source.keySet()) {
            if (key == null) {
                throw new IllegalArgumentException("S1 canonical json 的键不能为 null");
            }
            keys.add(key);
        }
        Collections.sort(keys);
        boolean first = true;
        for (String key : keys) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            writeString(builder, key);
            builder.append(':');
            writeValue(builder, source.get(key));
        }
        builder.append('}');
    }

    private static void writeValue(StringBuilder builder, Object value) {
        if (value == null) {
            builder.append("null");
            return;
        }
        if (value instanceof CharSequence) {
            writeString(builder, value.toString());
            return;
        }
        if (value instanceof Boolean) {
            builder.append(((Boolean) value).booleanValue() ? "true" : "false");
            return;
        }
        if (value instanceof Number) {
            builder.append(numberText((Number) value));
            return;
        }
        if (value instanceof Map) {
            writeObjectCasted(builder, value);
            return;
        }
        if (value instanceof Collection) {
            writeArray(builder, (Collection<?>) value);
            return;
        }
        throw new IllegalArgumentException(
                "S1 canonical json 不支持的类型：" + value.getClass().getName());
    }

    @SuppressWarnings("unchecked")
    private static void writeObjectCasted(StringBuilder builder, Object value) {
        writeObject(builder, (Map<String, ?>) value);
    }

    private static void writeArray(StringBuilder builder, Collection<?> values) {
        builder.append('[');
        boolean first = true;
        for (Object element : values) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            writeValue(builder, element);
        }
        builder.append(']');
    }

    private static String numberText(Number number) {
        if (number instanceof BigDecimal) {
            BigDecimal decimal = (BigDecimal) number;
            BigDecimal stripped = decimal.stripTrailingZeros();
            // stripTrailingZeros 对 0 会得到 0E-7 之类，统一收敛为 0
            if (stripped.compareTo(BigDecimal.ZERO) == 0) {
                return "0";
            }
            return stripped.toPlainString();
        }
        if (number instanceof Double || number instanceof Float) {
            double primitive = number.doubleValue();
            if (Double.isNaN(primitive) || Double.isInfinite(primitive)) {
                throw new IllegalArgumentException(
                        "S1 canonical json 不接受 NaN/Infinity：" + number);
            }
            if (primitive == 0.0d) {
                return "0";
            }
            return BigDecimal.valueOf(primitive).stripTrailingZeros().toPlainString();
        }
        return number.toString();
    }

    private static void writeString(StringBuilder builder, String text) {
        builder.append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"':
                    builder.append("\\\"");
                    break;
                case '\\':
                    builder.append("\\\\");
                    break;
                case '\b':
                    builder.append("\\b");
                    break;
                case '\f':
                    builder.append("\\f");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    builder.append("\\r");
                    break;
                case '\t':
                    builder.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        builder.append("\\u00")
                                .append(HEX[(ch >> 4) & 0x0F])
                                .append(HEX[ch & 0x0F]);
                    } else {
                        builder.append(ch);
                    }
                    break;
            }
        }
        builder.append('"');
    }
}
