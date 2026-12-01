package com.zeroone.star.outgoodsmanage.s1.vo;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * <p>
 * 描述：S1 外包派工 / 补偿的返回体
 * </p>
 *
 * <p>
 * {@code accepted} / {@code executed} / {@code dryRun} 三个字段刻意分开，是为了让调用方
 * 一眼看出这次到底有没有真的写库：
 * </p>
 * <ul>
 *     <li>{@code accepted}：请求通过了全部鉴权与参数校验；</li>
 *     <li>{@code executed}：业务主表真的写了一行（补偿则是真的把状态改成了 CANCELLED）；</li>
 *     <li>{@code dryRun}：本次走的是 dry_run 分支（写到这一步就停，不碰任何业务表）。</li>
 * </ul>
 *
 * <p>
 * 三者混成一个 {@code success} 字段，是这类端点最常见的谎话——
 * 「已受理」被读成「已执行」，等于让 dry_run 阶段凭空产生了执行事实。
 * </p>
 *
 * <p>
 * 注意：本对象会被序列化进 {@code s1_idempotency_record.response_json} 并在重试时
 * 原样回放，因此字段一旦上线就不要随意改名——改名等于让历史回放读到空字段。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1OutsourceCallVO", description = "S1 外包派工 / 补偿返回体")
public class S1OutsourceCallVO implements Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty("动作码：OUTSOURCE_CALL")
    private String actionCode;

    @ApiModelProperty("仓库编码")
    private String warehouse;

    @ApiModelProperty("波次号")
    private String waveId;

    @ApiModelProperty("派工单号")
    private String dispatchId;

    @ApiModelProperty("执行号（取自 ExecGrant 票据）")
    private String executionId;

    @ApiModelProperty("本次票据的一次性 jti")
    private String jti;

    @ApiModelProperty("外包人数")
    private Integer headcount;

    @ApiModelProperty("外包时长（小时）")
    private BigDecimal durationHours;

    @ApiModelProperty("单价（元/人时）")
    private BigDecimal unitPrice;

    @ApiModelProperty("预估费用 = 人数 × 时长 × 单价")
    private BigDecimal estimatedCost;

    @ApiModelProperty("派工状态：DISPATCHED / CANCELLED / PLANNED（dry_run）")
    private String status;

    @ApiModelProperty("请求已通过鉴权与参数校验")
    private Boolean accepted;

    @ApiModelProperty("业务主表真的被写入 / 真的被撤销")
    private Boolean executed;

    @ApiModelProperty("本次为 dry_run（未写任何业务表）")
    private Boolean dryRun;

    @ApiModelProperty("执行阶段标记")
    private String stage;

    @ApiModelProperty("服务端拼装的幂等键（正向 {exec}:{step} / 补偿 comp:{exec}:{step}）")
    private String idempotencyKey;

    @ApiModelProperty("人类可读说明")
    private String message;
}
