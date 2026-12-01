package com.zeroone.star.outgoodsmanage.s1.vo;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：单个作业队列的水位快照
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@Builder
@ApiModel(value = "S1QueueStatVO", description = "单个作业队列的水位快照")
public class S1QueueStatVO implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty("队列行数 / 单量")
    private Long count;

    @ApiModelProperty("数量合计（DECIMAL 求和，无有效数量时为 0）")
    private BigDecimal totalQty;
}
