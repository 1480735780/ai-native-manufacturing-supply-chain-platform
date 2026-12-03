package com.zeroone.star.project.s2.accept;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@code wm_s2_acceptance_record.decision_status} 的八态与跃迁表（v2.2 §2.5，M1 场景 B）。
 *
 * <p>语义：决策单元从 {@code OPEN} 出发，只能落到七个终态之一；终态之间没有任何出边。</p>
 *
 * <p><b>待业务签署</b>：本表按文档列出的八态与业务语义推导，签署前不得据它批量改历史数据。</p>
 */
public enum DecisionStatus {

    /** 已生成决策单元，等待人工/证据卡处理。 */
    OPEN,
    /** 复检通过：放行为直收（不再走特采）。 */
    RETEST_PASS,
    /** 复检不通过：落拒收退货。 */
    RETEST_FAIL,
    /** 直接允收（B-05 GREEN）。 */
    DIRECT_ACCEPTED,
    /** 特采允收（B-06 经 Agent 提案 + 审批），是唯一受 {@code vetoed_flag} 硬门闩约束的落点。 */
    SPECIAL_ACCEPTED,
    /** 拒收退货（B-01 / B-02 / B-07）。 */
    REJECTED_RETURNED,
    /** 质量否决（{@code vetoed_flag = 1}）：锁内阻断一切特采。 */
    VETOED_REJECTED,
    /** 超时保守处置（复检超期 / 车辆等待超期），按拒收口径落地。 */
    TIMEOUT_CONSERVATIVE;

    private static final Set<DecisionStatus> TERMINAL = Collections.unmodifiableSet(
            new LinkedHashSet<DecisionStatus>(Arrays.asList(
                    RETEST_PASS, RETEST_FAIL, DIRECT_ACCEPTED, SPECIAL_ACCEPTED,
                    REJECTED_RETURNED, VETOED_REJECTED, TIMEOUT_CONSERVATIVE)));

    private static final Set<DecisionStatus> OPEN_OUT = Collections.unmodifiableSet(
            new LinkedHashSet<DecisionStatus>(Arrays.asList(
                    RETEST_PASS, RETEST_FAIL, DIRECT_ACCEPTED, SPECIAL_ACCEPTED,
                    REJECTED_RETURNED, VETOED_REJECTED, TIMEOUT_CONSERVATIVE)));

    /** 是否为终态（终态无出边）。 */
    public boolean terminal() {
        return TERMINAL.contains(this);
    }

    /** 是否允许 {@code this -> target} 的跃迁。 */
    public boolean canTransitionTo(DecisionStatus target) {
        if (target == null || target == this) {
            return false;
        }
        if (this == OPEN) {
            return OPEN_OUT.contains(target);
        }
        // 复检结论只能来自 OPEN（复检单是独立流程，不在本状态机里回环）。
        return false;
    }

    /** 该落点是否受 {@code vetoed_flag} 约束。 */
    public boolean blockedByVeto() {
        return this == SPECIAL_ACCEPTED;
    }

    public static DecisionStatus parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("decision_status 不能为空");
        }
        String normalized = raw.trim();
        for (DecisionStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("未知的 decision_status: " + raw);
    }
}
