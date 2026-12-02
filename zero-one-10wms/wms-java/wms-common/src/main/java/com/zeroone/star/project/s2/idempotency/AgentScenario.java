package com.zeroone.star.project.s2.idempotency;

/**
 * <p>场景标识。幂等台账与 ExecGrant 台账都按场景分栏，靠这一列把 S1 / S2 / S3 隔开。</p>
 *
 * <p>为什么不给每个场景建一套表：门闩逻辑本身与场景无关（占位、完成、守卫置失败），
 * 差异只在状态机的首态命名与 Grant 的载荷字段。一张带 {@code scenario_code} 的表
 * 既能让运维一次查完所有在途命令，也避免每上一个场景就要新建一套表/索引/归档作业。</p>
 *
 * @author S2
 * @version 1.0.0
 */
public final class AgentScenario {

    /** S1 库存过账。 */
    public static final String S1 = "S1";
    /** S2 入库预约与智能上架。 */
    public static final String S2 = "S2";
    /** S3 预留。 */
    public static final String S3 = "S3";

    private AgentScenario() {
    }
}
