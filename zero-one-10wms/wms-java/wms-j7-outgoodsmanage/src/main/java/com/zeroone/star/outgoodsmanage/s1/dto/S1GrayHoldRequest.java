package com.zeroone.star.outgoodsmanage.s1.dto;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * <p>
 * 描述：S1 灰区挂起受理请求（{@code POST /outbound/s1/lot/gray-hold}）
 * </p>
 *
 * <p>
 * 为什么请求体本身要实现 {@link S1ExecGrantRequestScope}：
 * {@code S1HardAuthorize} 切面靠它计算「本次请求的目标范围」，再与一次性授权票据
 * {@code X-S1-Exec-Grant} 里的范围逐项比对（仓库 + 货主 + 实体主键），
 * 两者必须完全一致，否则票据里的授权就管不住这次实际请求的对象。
 * 因此范围字段必须来自<b>请求体</b>，不能来自调用方另外声明的参数，
 * 否则会出现「授权的是 A 单，执行的是 B 单」。
 * </p>
 *
 * <p>
 * 字段口径：
 * </p>
 * <ul>
 *     <li>{@code warehouse} 必填，且必须与票据中的 {@code warehouse} 一致。</li>
 *     <li>{@code cusCodes} 必填（可为空集合但不得为 null），与票据中的货主集合一致。</li>
 *     <li>{@code entityIds} 必填非空，与票据中的实体主键集合一致。</li>
 *     <li>{@code entityType} 限定在 S1 已支持的实体类型内，避免凭票据去操作未登记的业务表。</li>
 *     <li>{@code reason} 必填：挂起属于要留痕的动作，没有原因就无法回放审计。</li>
 * </ul>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1GrayHoldRequest", description = "S1 灰区挂起受理请求")
public class S1GrayHoldRequest implements S1ExecGrantRequestScope, Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty(value = "仓库编码，必须与 ExecGrant 票据一致", required = true, example = "W01")
    private String warehouse;

    @ApiModelProperty(value = "货主编码集合，必须与 ExecGrant 票据一致", required = true)
    private List<String> cusCodes;

    @ApiModelProperty(value = "受影响实体主键集合，必须与 ExecGrant 票据一致", required = true)
    private List<String> entityIds;

    @ApiModelProperty(value = "实体类型：WM_OM_QM_I / WM_TO_DOWN", required = true, example = "WM_TO_DOWN")
    private String entityType;

    @ApiModelProperty(value = "挂起原因，必填", required = true, example = "灰区库存待复核，暂缓发运")
    private String reason;
}
