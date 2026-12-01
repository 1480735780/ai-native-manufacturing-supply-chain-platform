package com.zeroone.star.outgoodsmanage.s1.dto;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <p>
 * 描述：S1 外包派工补偿请求（{@code POST /outbound/s1/outsource-dispatch/compensate}）
 * </p>
 *
 * <p>
 * 补偿与正向的区别只在两处，其余契约完全相同：
 * </p>
 * <ul>
 *     <li>幂等键用 <b>{@code comp:{execution_id}:{step_seq}}</b>（{@code idempotencyKeyMode="COMP"}），
 *     与正向的 {@code {execution_id}:{step_seq}} 是两行独立记录——否则补偿会把正向那行覆盖掉，
 *     事后就无法回答「这一步到底做没做过」。</li>
 *     <li>{@code dispatchId} 必填：补偿的对象必须是被明确指名的那一笔派工，
 *     而不是「这个执行下的某一次派工」，后者在重复派工被数据库挡住时语义含糊。</li>
 * </ul>
 *
 * <p>
 * 补偿是一次可逆操作：把 {@code s1_outsource_dispatch.status} 从 {@code DISPATCHED}
 * 置为 {@code CANCELLED}，并把正向幂等记录同步置 {@code COMPENSATED}。
 * 两步必须在<b>同一个事务</b>里，否则会出现「PG 认为已补偿、MySQL 还挂着派工」的跨库裂缝。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1OutsourceCompensateRequest", description = "S1 外包派工补偿请求")
public class S1OutsourceCompensateRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope, Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty(value = "仓库编码，必须与 ExecGrant 票据一致", required = true, example = "W01")
    private String warehouse;

    @ApiModelProperty(value = "货主编码集合，必须与 ExecGrant 票据一致", required = true)
    private List<String> cusCodes;

    @ApiModelProperty(value = "受影响实体主键集合，必须与 ExecGrant 票据一致", required = true)
    private List<String> entityIds;

    @ApiModelProperty(value = "被补偿的派工单号", required = true, example = "OSD-xxxxxxxx")
    private String dispatchId;

    @ApiModelProperty(value = "被补偿步骤的序号：拼补偿幂等键 comp:{exec_id}:{step_seq}", required = true,
            example = "1")
    private Integer stepSeq;

    @ApiModelProperty(value = "补偿原因，必填（审计叙述，不参与 request_hash）", required = true,
            example = "后续步骤失败，回滚外包派工")
    private String reason;

    @Override
    public int idempotencyStepSeq() {
        if (stepSeq == null) {
            throw new IllegalArgumentException(
                    "S1 外包派工补偿缺少 stepSeq：补偿幂等键 comp:{exec_id}:{step_seq} 需要请求体显式给出");
        }
        return stepSeq;
    }

    /**
     * 参与 {@code request_hash} 的业务指纹。
     *
     * <p>只放 {@code dispatchId} 与范围三元组：补偿的唯一业务身份就是「撤销哪一张派工单」。
     * 若把 reason 也算进来，同一笔补偿因为换了个措辞就无法回放。</p>
     */
    @Override
    public Map<String, Object> idempotencyScope() {
        Map<String, Object> scope = new TreeMap<>();
        scope.put("warehouse", warehouse);
        scope.put("dispatchId", dispatchId);
        scope.put("entityIds", normalized(entityIds));
        scope.put("cusCodes", normalized(cusCodes));
        return scope;
    }

    private List<String> normalized(List<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(new TreeSet<>(values));
    }
}
