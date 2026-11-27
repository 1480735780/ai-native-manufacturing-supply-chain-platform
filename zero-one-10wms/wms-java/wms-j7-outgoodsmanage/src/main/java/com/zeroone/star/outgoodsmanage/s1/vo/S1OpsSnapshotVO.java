package com.zeroone.star.outgoodsmanage.s1.vo;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <p>
 * 描述：S1 作业水位快照（{@code GET /outbound/s1/ops-snapshot}）
 * </p>
 *
 * <p>
 * 契约与既有 {@code /dashboard/query-pend-snapshot} 保持一致，理由相同：
 * </p>
 * <ul>
 *     <li><b>共用同一个 {@code observedAt}</b>：所有队列在同一事务同一时刻读出，
 *     否则前端会把不同时刻的水位当成同一拍比较，轴二的产能推演直接失真；</li>
 *     <li><b>同一 REPEATABLE READ 只读事务</b>：保证快照内部一致，不受其他事务中途提交影响；</li>
 *     <li><b>全有或全无</b>：任一队列查询失败则整体失败，绝不返回部分数据冒充完整快照；</li>
 *     <li><b>数值在 SQL 侧用 DECIMAL 求和</b>，返回 {@code BigDecimal}，不经过 {@code double}，
 *     避免浮点误差在同一拍内被放大成假告警。</li>
 * </ul>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@Builder
@ApiModel(value = "S1OpsSnapshotVO", description = "S1 作业水位快照")
public class S1OpsSnapshotVO implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    @ApiModelProperty("仓库编码")
    private String warehouseCode;

    @ApiModelProperty("快照观测时刻（全队列共用）")
    private LocalDateTime observedAt;

    @ApiModelProperty("下架段待作业队列：wm_om_qm_i 中 bin_sta IN ('N','I')")
    private S1QueueStatVO pendingDownPick;

    @ApiModelProperty("在途队列：wm_to_down_goods 中已下架未回单")
    private S1QueueStatVO inTransit;

    @ApiModelProperty("待装车复核队列：wm_om_notice_h 中 om_sta 未达复核完成")
    private S1QueueStatVO pendingLoadRecheck;

    @ApiModelProperty("近 30 分钟流水事件数")
    private Long recentEventCount;

    @ApiModelProperty("当日流水事件数")
    private Long todayEventCount;

    @ApiModelProperty("最近一条流水事件时刻；无流水时为 null")
    private LocalDateTime lastEventAt;
}
