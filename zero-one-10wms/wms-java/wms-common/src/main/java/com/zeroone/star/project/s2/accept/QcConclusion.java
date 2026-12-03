package com.zeroone.star.project.s2.accept;

/** 质检结论（PRD v1.1 §7.1 只认三档）。 */
public enum QcConclusion {
    /** 合格。 */
    GOOD,
    /** 不合格（破损 / 变质 / 缺证）。 */
    FAILED,
    /** 待复检。 */
    PENDING
}
