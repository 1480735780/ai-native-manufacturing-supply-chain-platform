package com.zeroone.star.project.s1.idempotency;

import java.util.Map;

import com.zeroone.star.project.s1.event.S1CanonicalJson;

/**
 * <p>
 * 描述：S1 M3 幂等键与请求体哈希的构造规则
 * </p>
 *
 * <p>
 * 键形状（与设计文档 §6.3 附录 C 契约 3、Python 侧 {@code app/s1/compensation.py}
 * 的 {@code KEY_TEMPLATE} 逐字对齐）：
 * </p>
 * <ul>
 *     <li>正向步：{@code {exec_id}:{step_seq}}</li>
 *     <li>补偿步：{@code comp:{exec_id}:{step_seq}}（独立成行，不覆盖正向行）</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1IdempotencyKeys {

    /** 补偿幂等键前缀，必须与 Python 侧 {@code KEY_TEMPLATE} 一致。 */
    public static final String COMPENSATION_KEY_PREFIX = "comp:";

    /** 幂等键最大长度，与 {@code s1_idempotency_record.idempotency_key VARCHAR(128)} 对齐。 */
    public static final int MAX_KEY_LENGTH = 128;

    /** 补偿键模式标记（写进 {@code @S1HardAuthorize} 的注解属性）。 */
    public static final String MODE_COMPENSATION = "COMP";

    private S1IdempotencyKeys() {
    }

    /**
     * 正向幂等键：{@code {exec_id}:{step_seq}}。
     */
    public static String forwardKey(String executionId, int stepSeq) {
        return executionId + ":" + stepSeq;
    }

    /**
     * 补偿幂等键：{@code comp:{exec_id}:{step_seq}}。
     */
    public static String compensationKey(String executionId, int stepSeq) {
        return COMPENSATION_KEY_PREFIX + forwardKey(executionId, stepSeq);
    }

    /**
     * 按模式构造幂等键。
     *
     * @param executionId ExecGrant 票据里的执行号
     * @param stepSeq     请求体里的步骤序号
     * @param mode        空或 {@link #MODE_COMPENSATION}；其余值视为非法
     */
    public static String key(String executionId, int stepSeq, String mode) {
        if (executionId == null || executionId.trim().isEmpty()) {
            throw new IllegalArgumentException("S1 幂等键缺少 execution_id");
        }
        if (stepSeq <= 0) {
            throw new IllegalArgumentException("S1 幂等键的 step_seq 必须大于 0：" + stepSeq);
        }
        String normalized = mode == null ? "" : mode.trim();
        String key;
        if (normalized.isEmpty()) {
            key = forwardKey(executionId.trim(), stepSeq);
        } else if (MODE_COMPENSATION.equalsIgnoreCase(normalized)) {
            key = compensationKey(executionId.trim(), stepSeq);
        } else {
            throw new IllegalArgumentException("未知的 S1 幂等键模式：" + mode);
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("S1 幂等键超长（上限 " + MAX_KEY_LENGTH + "）：" + key);
        }
        return key;
    }

    /**
     * 请求体哈希：Canonical JSON 的 SHA-256 十六进制串。
     * <p>与 {@code s1_idempotency_record.request_hash CHAR(64)} 的定义一致。</p>
     */
    public static String requestHash(Map<String, Object> scope) {
        if (scope == null) {
            throw new IllegalArgumentException("S1 幂等请求体范围不能为 null");
        }
        return S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(scope));
    }
}
