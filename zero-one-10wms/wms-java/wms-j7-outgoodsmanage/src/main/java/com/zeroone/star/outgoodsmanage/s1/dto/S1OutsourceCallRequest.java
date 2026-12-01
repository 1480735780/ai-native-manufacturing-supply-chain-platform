package com.zeroone.star.outgoodsmanage.s1.dto;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <p>
 * 描述：S1 外包派工请求（{@code POST /outbound/s1/outsource-dispatch}，M3 首个真实写端点）
 * </p>
 *
 * <p>
 * 本类同时实现两份契约，缺一不可：
 * </p>
 * <ol>
 *     <li>{@link S1ExecGrantRequestScope}：给 {@code S1HardAuthorize} 切面算「本次请求的目标范围」，
 *     与一次性票据 {@code X-S1-Exec-Grant} 里的仓库/货主/实体逐项比对。</li>
 *     <li>{@link S1IdempotencyRequestScope}：给幂等门闩算「本次请求的业务指纹」，
 *     即 {@code idempotency_step_seq}（进幂等键）与 {@code idempotency_scope}（进 request_hash）。</li>
 * </ol>
 *
 * <p>
 * 为什么 {@code stepSeq} 必须来自请求体而不是服务端自增：幂等键是
 * {@code {execution_id}:{step_seq}}，execution_id 来自已验签的票据，step_seq 是这次执行的
 * 第几步。两者都由服务端拼、但 step_seq 只能由调用方（SagaRunner）明确告知——
 * 服务端自己数「第几步」在重试场景下必然数错，一数错就变成两个不同的幂等键，
 * 于是同一笔业务被执行两次。
 * </p>
 *
 * <p>
 * 为什么 {@code idempotencyScope} 不含 {@code reason}：reason 是审计叙述，不是业务身份。
 * 若把它算进 request_hash，同一笔业务因为措辞不同就无法命中回放，反而被 422 拒掉。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1OutsourceCallRequest", description = "S1 外包派工请求（M3 首个真实写端点）")
public class S1OutsourceCallRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope, Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty(value = "仓库编码，必须与 ExecGrant 票据一致", required = true, example = "W01")
    private String warehouse;

    @ApiModelProperty(value = "货主编码集合，必须与 ExecGrant 票据一致", required = true)
    private List<String> cusCodes;

    @ApiModelProperty(value = "受影响实体主键集合（波次/单据主键），必须与 ExecGrant 票据一致", required = true)
    private List<String> entityIds;

    @ApiModelProperty(value = "波次号", required = true, example = "WV20261201001")
    private String waveId;

    @ApiModelProperty(value = "外包人数", required = true, example = "8")
    private Integer headcount;

    @ApiModelProperty(value = "外包时长（小时）", required = true, example = "4.50")
    private BigDecimal durationHours;

    @ApiModelProperty(value = "单价（元/人时）", required = true, example = "38.00")
    private BigDecimal unitPrice;

    @ApiModelProperty(value = "步骤序号：进幂等键 {exec_id}:{step_seq}，由 SagaRunner 明确给出", required = true, example = "1")
    private Integer stepSeq;

    @ApiModelProperty(value = "派工原因，必填（审计叙述，不参与 request_hash）", required = true,
            example = "波次积压，临时增加外包人手")
    private String reason;

    /**
     * 幂等键里的步骤序号。
     *
     * @throws IllegalArgumentException 未给出 stepSeq —— 缺它就无法拼出幂等键，必须拒绝而不是猜一个
     */
    @Override
    public int idempotencyStepSeq() {
        if (stepSeq == null) {
            throw new IllegalArgumentException("S1 外包派工缺少 stepSeq：幂等键 {exec_id}:{step_seq} 需要请求体显式给出");
        }
        return stepSeq;
    }

    /**
     * 参与 {@code request_hash} 的业务指纹。
     *
     * <p>只放「同一笔业务无论重试几次都相同」的字段：仓库、波次、实体、货主、人数、时长、单价。
     * 不放 stepSeq（已在幂等键里）、不放 reason（叙述而非身份）、不放任何时间戳或流水号
     * （每次调用都不同，会让重试必然 422）。</p>
     */
    @Override
    public Map<String, Object> idempotencyScope() {
        Map<String, Object> scope = new TreeMap<>();
        scope.put("warehouse", warehouse);
        scope.put("waveId", waveId);
        scope.put("entityIds", normalized(entityIds));
        scope.put("cusCodes", normalized(cusCodes));
        scope.put("headcount", headcount);
        scope.put("durationHours", durationHours);
        scope.put("unitPrice", unitPrice);
        return scope;
    }

    private List<String> normalized(List<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(new TreeSet<>(values == null ? Collections.<String>emptyList() : values));
    }
}
