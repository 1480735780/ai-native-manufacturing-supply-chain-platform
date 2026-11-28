package com.zeroone.star.outgoodsmanage.s1.vo;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * <p>
 * 描述：S1 灰区挂起受理结果（{@code POST /outbound/s1/lot/gray-hold}）
 * </p>
 *
 * <p>
 * {@code accepted} 与 {@code executed} 必须分开看：
 * </p>
 * <ul>
 *     <li>{@code accepted=true}：请求通过了身份、角色、一次性授权票据与范围校验，
 *     端点已受理。</li>
 *     <li>{@code executed=false}：M1a 阶段<b>不执行</b>任何外部写。
 *     按《S1 代码实施设计文档 v2.3-rc1》附录 D 的「M1a 兜底（无外部写）」口径，
 *     真实挂起属于 M3 需逐动作安全评审后放行的范围，本阶段只把请求受理下来。</li>
 * </ul>
 *
 * <p>
 * 把「受理」与「已执行」分成两个字段，是为了不出现「看起来挂起了、其实没挂起」的歧义：
 * 调用方（含巡检 Agent）必须能一眼看出这次动作有没有真的落到业务上。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1GrayHoldVO", description = "S1 灰区挂起受理结果")
public class S1GrayHoldVO implements Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty(value = "动作码，固定 GRAY_HOLD", example = "GRAY_HOLD")
    private String actionCode;

    @ApiModelProperty(value = "仓库编码", example = "W01")
    private String warehouse;

    @ApiModelProperty(value = "实体类型", example = "WM_TO_DOWN")
    private String entityType;

    @ApiModelProperty(value = "受影响实体主键集合")
    private List<String> entityIds;

    @ApiModelProperty(value = "货主编码集合")
    private List<String> cusCodes;

    @ApiModelProperty(value = "挂起单号（M3 对账键）：目标范围哈希", example = "620e4af6…")
    private String holdId;

    @ApiModelProperty(value = "是否已受理", example = "true")
    private Boolean accepted;

    @ApiModelProperty(value = "是否已真实执行（M1a 恒为 false）", example = "false")
    private Boolean executed;

    @ApiModelProperty(value = "执行阶段标记（M1a 恒为 M1a_NO_EXTERNAL_WRITE）",
            example = "M1a_NO_EXTERNAL_WRITE")
    private String stage;

    @ApiModelProperty(value = "挂起原因")
    private String reason;

    @ApiModelProperty(value = "执行编号，来自 ExecGrant 票据，用于回放审计", example = "exec-gray-0001")
    private String executionId;

    @ApiModelProperty(value = "一次性授权票据 jti，已在 s1_exec_grant_used 落库防重放", example = "jti-1")
    private String jti;

    @ApiModelProperty(value = "说明", example = "已受理，M1a 阶段不执行外部写")
    private String message;
}
