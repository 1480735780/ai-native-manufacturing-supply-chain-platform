package com.zeroone.star.project.s2.accept;

import java.util.Collections;
import java.util.List;

/**
 * 验收条件的解析结果。
 *
 * <p>{@link #isDataMissing()} 为真时，场景 B 的六态决策必须落到 {@code B-00 DATA_MISSING}：
 * 文本为空、或存在任何一段无法确定性解析的条件，都按「安全类缺失」处理，不得放行。</p>
 */
public final class AcceptanceCriteria {

    private final String policyVersion;
    private final List<AcceptanceCriterion> criteria;
    private final List<String> unparsed;
    private final boolean blank;

    public AcceptanceCriteria(String policyVersion, List<AcceptanceCriterion> criteria,
                              List<String> unparsed, boolean blank) {
        this.policyVersion = policyVersion;
        this.criteria = Collections.unmodifiableList(criteria);
        this.unparsed = Collections.unmodifiableList(unparsed);
        this.blank = blank;
    }

    public String policyVersion() {
        return policyVersion;
    }

    public List<AcceptanceCriterion> criteria() {
        return criteria;
    }

    /** 无法确定性解析的原文片段；非空即视为数据缺失。 */
    public List<String> unparsed() {
        return unparsed;
    }

    public boolean blank() {
        return blank;
    }

    public boolean isDataMissing() {
        return blank || !unparsed.isEmpty();
    }

    @Override
    public String toString() {
        return "AcceptanceCriteria(policy=" + policyVersion + ", criteria=" + criteria
                + ", unparsed=" + unparsed + ", blank=" + blank + ")";
    }
}
