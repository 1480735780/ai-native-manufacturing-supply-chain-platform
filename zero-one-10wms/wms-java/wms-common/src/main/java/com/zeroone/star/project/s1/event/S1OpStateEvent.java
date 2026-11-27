package com.zeroone.star.project.s1.event;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * <p>
 * 描述：S1 作业状态事件（{@code wm_ops_state_event} 一行的内存模型）
 * </p>
 *
 * <p>
 * 字段与表列一一对应，唯一例外是 {@link #bizSeq}：
 * 它参与 {@code biz_key_hash} 计算但不落库，用于区分「同一实体同一动作在
 * 同一 attempt 内确实发生了多次」的场景（例如同一行被多次撤销-重建）。
 * </p>
 *
 * <p>
 * 除 {@link #eventId} / {@link #bizSeq} 外的字段由
 * {@link S1OpsStateEventWriter#append(S1OpStateEvent)} 统一补默认值，
 * 调用方只需填写业务已知的部分，不必重复抄 DDL 默认值。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Data
@Builder
public class S1OpStateEvent {

    /** 事件 UUID，不填则由写入器生成 */
    private String eventId;

    /** 仓库编码，不填则取配置 s1.event.warehouse（默认 W01） */
    private String warehouseCode;

    /** 工序阶段，取值见 {@link S1EventType.Stage} */
    private String stage;

    /** 状态动作，取值见 {@link S1EventType.Action} */
    private String action;

    /**
     * 该实体在本工序的尝试序号。
     * <p>不填时由写入器按「已 REVERTED 次数 + 1」自动推导。</p>
     */
    private Integer attemptSeq;

    /**
     * 作业开始时刻来源，取值见 {@link S1EventType.StartSource}。
     * <p>不填时由写入器按最近一次 STARTED 事件推导，仍取不到则 NA。</p>
     */
    private String startSource;

    /** 实体类型，取值见 {@link S1EventType.EntityType} */
    private String entityType;

    /** 实体主键 */
    private String entityId;

    /** 出库通知单号 om_notice_id */
    private String orderId;

    /** 波次号 */
    private String waveId;

    /** 货主编码 */
    private String cusCode;

    /** 三方客户/渠道映射码（wm_om_qm_i 无此列，按需从上游单据带出） */
    private String ocusCode;

    /** 实际作业人账号 */
    private String operatorId;

    /** 班组长/主管代报账号，非代报必为 null */
    private String proxyBy;

    /** 班组编码 */
    private String teamCode;

    /** 库区编码 */
    private String binArea;

    /** 班次，取值见 {@link S1EventType.Shift} */
    private String shiftCode;

    /** 是否峰值/大促日：1 是 / 0 否 */
    private Integer isPeakDay;

    /** 本单 SKU 种数 */
    private Integer skuCount;

    /** 跨库区数 */
    private Integer crossZoneCount;

    /** 是否大件/异形：1 是 / 0 否 */
    private Integer isOversize;

    /** 复杂度分桶，取值见 {@link S1EventType.Complexity} */
    private String complexityBucket;

    /** 作业数量 */
    private BigDecimal totalQty;

    /** 精确业务发生时间，不填则取当前时间 */
    private LocalDateTime occurredAt;

    /** 参与 biz_key_hash 计算的业务序号，不落库 */
    private String bizSeq;
}
