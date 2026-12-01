package com.zeroone.star.outgoodsmanage.s1.dto;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

/**
 * <p>
 * 描述：S1 作业开始上报请求（{@code POST /outbound/s1/ops-start}）
 * </p>
 *
 * <p>
 * 为什么需要一个显式上报端点：现有 WMS 的下架/拣货工序没有「作业开始时刻」，
 * 只有任务创建与完成。轴三的相对产能判据（{@code actual_duration_sec = COMPLETED − STARTED}）
 * 全靠这个字段，缺了它 M2 的 TBD-1 退出门槛永远算不出来。
 * </p>
 *
 * <p>
 * 字段口径：
 * </p>
 * <ul>
 *     <li>{@code entityType} 支持 {@code WM_OM_QM_I}（待下架任务行）与
 *     {@code WM_TO_DOWN}（下架/拣货/复核明细）；其余实体等对应工序端点接入时再逐一放行。</li>
 *     <li>{@code stage} 支持 {@code TASK_CONFIRM}／{@code DOWN_PICK}／{@code LOAD_RECHECK}。</li>
 *     <li>{@code startSource} 语义见设计文档：只有 {@code EXPLICIT_SCAN}（现场真扫码/点开始）
 *     才能进工时配对；{@code INFERRED_ASSIGN}（派工即推定开始）与 {@code NA} 只做留痕。</li>
 *     <li>{@code operatorId} 是<b>被代报人的登录账号</b>，不是人名。
 *     班组长代报时填班组成员账号，系统据此把 {@code proxy_by} 落成班组长本人账号；
 *     本人自己上报时不填或填自己账号，{@code proxy_by} 保持 null。</li>
 * </ul>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@ApiModel(value = "S1OpsStartRequest", description = "S1 作业开始上报请求")
public class S1OpsStartRequest implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty(value = "实体类型：WM_OM_QM_I / WM_TO_DOWN", required = true, example = "WM_TO_DOWN")
    private String entityType;

    @ApiModelProperty(value = "实体主键（wm_om_qm_i.id 或 wm_to_down_goods.id）", required = true)
    private String entityId;

    @ApiModelProperty(value = "工序阶段：TASK_CONFIRM / DOWN_PICK / LOAD_RECHECK", required = true, example = "DOWN_PICK")
    private String stage;

    @ApiModelProperty(value = "发生动作，缺省 STARTED", example = "STARTED")
    private String action;

    @ApiModelProperty(value = "开始时刻来源：EXPLICIT_SCAN / INFERRED_ASSIGN / NA，缺省 EXPLICIT_SCAN",
            example = "EXPLICIT_SCAN")
    private String startSource;

    @ApiModelProperty(value = "被代报人登录账号；为空或等于当前账号表示非代报")
    private String operatorId;

    @ApiModelProperty(value = "班组编码，缺省由服务端按仓库默认值补全")
    private String teamCode;

    @ApiModelProperty(value = "库区编码。注意：不是库位号（bin_id），库位与库区不可混用")
    private String binArea;

    @ApiModelProperty(value = "波次编号，用于双阻尼的局部改判率分组")
    private String waveId;
}
