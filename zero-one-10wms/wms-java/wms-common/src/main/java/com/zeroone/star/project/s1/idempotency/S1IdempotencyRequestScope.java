package com.zeroone.star.project.s1.idempotency;

import java.util.Map;

/**
 * <p>
 * 描述：S1 M3 写端点的幂等范围契约（只有 M3 写端点才实现它）
 * </p>
 *
 * <p>
 * 设计要点（见《S1 代码实施设计文档 v2.3-rc1》§3.1(3) 与 §6.3 附录 C 契约 3）：
 * </p>
 * <ul>
 *     <li><b>这不是</b> M2 常规业务钩子的幂等。M2 的 {@code PUTAWAY / ALLOCATE / DEDUCT}
 *     走的是 {@code s1_stock_reservation_ledger.biz_idem_key}（{@code <op>:<表>:<id>}），
 *     两套幂等表互不通用：高频常规 WMS 事务不能混进 S1 执行安全表。</li>
 *     <li>本契约只服务于 <b>M3 写端点</b>：幂等键形状固定为
 *     {@code {exec_id}:{step_seq}}（补偿为 {@code comp:{exec_id}:{step_seq}}），
 *     与设计文档、Python 侧 {@code app/s1/compensation.py} 的 {@code KEY_TEMPLATE} 逐字对齐。</li>
 *     <li>{@link #idempotencyScope()} 返回的字段集合决定 {@code request_hash}：
 *     同一把幂等键携带不同业务体 → 命中 422（拒绝），而不是当作重放放行。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public interface S1IdempotencyRequestScope {

    /**
     * 步骤序号（与 ExecGrant 票据里的 {@code execution_id} 组成幂等键）。
     * <p>必须从请求体取值，不能由服务端推断，否则重试会算出不同的键。</p>
     *
     * @return 步骤序号，必须大于 0
     */
    int idempotencyStepSeq();

    /**
     * 参与 {@code request_hash} 计算的业务字段。
     * <p>只放<b>业务语义</b>字段（会改变业务结果的入参）；不要放服务端生成的时间戳、
     * 流水号等易变字段，否则同一请求重试会算出不同哈希、被误判成 422。</p>
     *
     * @return 业务字段映射；不可为 {@code null}，键必须非空
     */
    Map<String, Object> idempotencyScope();
}
