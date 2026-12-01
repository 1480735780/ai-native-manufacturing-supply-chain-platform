package com.zeroone.star.outgoodsmanage.s1.vo;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <p>
 * 描述：S1 作业开始上报结果
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@Builder
@ApiModel(value = "S1OpsStartVO", description = "S1 作业开始上报结果")
public class S1OpsStartVO implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty("实体类型")
    private String entityType;

    @ApiModelProperty("实体主键")
    private String entityId;

    @ApiModelProperty("工序阶段")
    private String stage;

    @ApiModelProperty("发生动作")
    private String action;

    @ApiModelProperty("第几次尝试（该实体本工序已 REVERTED 次数 + 1）")
    private Integer attemptSeq;

    @ApiModelProperty("开始时刻来源")
    private String startSource;

    @ApiModelProperty("代报人账号；非代报为 null")
    private String proxyBy;

    @ApiModelProperty("事件发生时刻（服务端时钟）")
    private LocalDateTime occurredAt;

    @ApiModelProperty("流水是否真正落库。false 表示命中唯一键幂等忽略，或降级丢弃（见 degraded 标记）")
    private Boolean recorded;

    @ApiModelProperty("是否发生降级丢弃。true 表示流水未落库且主业务保持成功，需告警排查")
    private Boolean degraded;
}
