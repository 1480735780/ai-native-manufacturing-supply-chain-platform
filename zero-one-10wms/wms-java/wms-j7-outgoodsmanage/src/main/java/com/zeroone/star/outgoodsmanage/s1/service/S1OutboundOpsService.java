package com.zeroone.star.outgoodsmanage.s1.service;

import com.zeroone.star.outgoodsmanage.entity.WmOmNoticeH;
import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.LoadCheckMapper;
import com.zeroone.star.outgoodsmanage.mapper.TaskConfirMapper;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.s1.S1UnavailableException;
import com.zeroone.star.outgoodsmanage.s1.dto.S1OpsStartRequest;
import com.zeroone.star.outgoodsmanage.s1.mapper.S1OpsQueryMapper;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsSnapshotVO;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsStartVO;
import com.zeroone.star.outgoodsmanage.s1.vo.S1QueueStatVO;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventProperties;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * <p>
 * 描述：S1 出库作业流水面（M0）
 * </p>
 *
 * <p>
 * 只做两件事：接住「作业开始」这个事件，以及吐出一个内部一致的作业水位快照。
 * 真正的巡检决策（轴一~轴四）在 M1a 才做，此处刻意不引入任何策略判断。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1OutboundOpsService {

    /** 当前放行待下架任务行与下架明细；其余实体等对应工序端点接入时再逐一放开。 */
    private static final Set<String> SUPPORTED_ENTITY_TYPES =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                    S1EventType.EntityType.WM_OM_QM_I,
                    S1EventType.EntityType.WM_TO_DOWN)));

    private static final Set<String> SUPPORTED_STAGES =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                    S1EventType.Stage.TASK_CONFIRM,
                    S1EventType.Stage.DOWN_PICK,
                    S1EventType.Stage.LOAD_RECHECK)));

    private static final Set<String> SUPPORTED_ACTIONS =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                    S1EventType.Action.STARTED)));

    private static final Set<String> SUPPORTED_START_SOURCES =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                    S1EventType.StartSource.EXPLICIT_SCAN,
                    S1EventType.StartSource.INFERRED_ASSIGN,
                    S1EventType.StartSource.NA)));

    /**
     * 已确认下架标记，与 {@code TaskConfirmServiceImpl} 保持一致。
     */
    private static final String BIN_STA_CONFIRMED = "Y";

    @Resource
    private TaskConfirMapper taskConfirMapper;

    @Resource
    private WmToDownGoodsMapper wmToDownGoodsMapper;

    @Resource
    private LoadCheckMapper loadCheckMapper;

    @Resource
    private S1OpsQueryMapper s1OpsQueryMapper;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    @Resource
    private S1EventProperties s1EventProperties;

    /**
     * 上报一次「作业开始」。
     * <p>
     * 前置状态守卫是必须的：已经确认下架（{@code bin_sta='Y'}）的任务不该再有开始动作，
     * 若放行会产出「先完成、后开始」的时间倒序样本，直接毒化后续的工时配对。
     * </p>
     *
     * @param request 上报请求
     * @return 上报结果
     */
    @Transactional(rollbackFor = Exception.class)
    public S1OpsStartVO startOps(S1OpsStartRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String entityType = upper(request.getEntityType());
        String stage = upper(request.getStage());
        String action = upper(request.getAction());
        String startSource = upper(request.getStartSource());

        if (!SUPPORTED_ENTITY_TYPES.contains(entityType)) {
            throw new IllegalArgumentException("不支持的实体类型：" + request.getEntityType()
                    + "，当前仅支持 " + SUPPORTED_ENTITY_TYPES);
        }
        if (!SUPPORTED_STAGES.contains(stage)) {
            throw new IllegalArgumentException("不支持的工序阶段：" + request.getStage()
                    + "，当前仅支持 " + SUPPORTED_STAGES);
        }
        if (action == null || action.isEmpty()) {
            action = S1EventType.Action.STARTED;
        }
        if (!SUPPORTED_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("本端点仅接受 " + SUPPORTED_ACTIONS + "，收到：" + action);
        }
        if (startSource == null || startSource.isEmpty()) {
            startSource = S1EventType.StartSource.EXPLICIT_SCAN;
        }
        if (!SUPPORTED_START_SOURCES.contains(startSource)) {
            throw new IllegalArgumentException("不支持的开始时刻来源：" + request.getStartSource());
        }
        String entityId = trimToNull(request.getEntityId());
        if (entityId == null) {
            throw new IllegalArgumentException("entityId 不能为空");
        }
        if (S1EventType.EntityType.WM_OM_QM_I.equals(entityType)
                && S1EventType.Stage.LOAD_RECHECK.equals(stage)) {
            throw new IllegalArgumentException("WM_OM_QM_I 不支持 LOAD_RECHECK，请使用 WM_TO_DOWN");
        }
        if (S1EventType.EntityType.WM_TO_DOWN.equals(entityType)
                && S1EventType.Stage.TASK_CONFIRM.equals(stage)) {
            throw new IllegalArgumentException("WM_TO_DOWN 不支持 TASK_CONFIRM，请使用 WM_OM_QM_I");
        }

        String warehouseCode = defaultWarehouse();
        String orderId;
        String waveId = trimToNull(request.getWaveId());
        String cusCode;
        String totalQty;

        if (S1EventType.EntityType.WM_OM_QM_I.equals(entityType)) {
            WmOmQmI task = taskConfirMapper.selectByIdForUpdate(entityId);
            if (task == null) {
                throw new IllegalArgumentException("待下架任务不存在：" + entityId);
            }
            if (BIN_STA_CONFIRMED.equals(task.getBinSta())) {
                throw new IllegalStateException("该任务已确认下架（bin_sta=Y），不能再上报作业开始：" + entityId);
            }
            orderId = task.getOmNoticeId();
            if (waveId == null) {
                waveId = trimToNull(task.getWaveId());
            }
            cusCode = task.getCusCode();
            totalQty = task.getBaseGoodscount();
        } else {
            if (S1EventType.Stage.LOAD_RECHECK.equals(stage)) {
                WmToDownGoods preview = wmToDownGoodsMapper.selectById(entityId);
                if (preview == null) {
                    throw new IllegalArgumentException("下架明细不存在：" + entityId);
                }
                List<WmOmNoticeH> notices = loadCheckMapper.selectNoticeForUpdate(
                        Collections.singletonList(preview.getOrderId()));
                if (notices.isEmpty()) {
                    throw new IllegalArgumentException("下架明细关联的通知单不存在：" + preview.getOrderId());
                }
                if ("复核完成".equals(notices.get(0).getOmSta())) {
                    throw new IllegalStateException("该通知单已完成复核，不能再上报复核开始：" + entityId);
                }
            }

            WmToDownGoods row = wmToDownGoodsMapper.selectByIdForUpdate(entityId);
            if (row == null) {
                throw new IllegalArgumentException("下架明细不存在：" + entityId);
            }
            if (S1EventType.Stage.DOWN_PICK.equals(stage)
                    && trimToNull(row.getDownSta()) != null) {
                throw new IllegalStateException("该下架明细已有作业状态，不能重复上报开始：" + entityId);
            }
            orderId = row.getOrderId();
            cusCode = row.getCusCode();
            totalQty = row.getBaseGoodscount();
        }

        int attemptSeq = s1EventWriter.nextAttemptSeq(
                warehouseCode, entityType, entityId, stage);
        String proxyBy = s1ActorResolver.resolveProxyBy(request.getOperatorId());
        LocalDateTime occurredAt = LocalDateTime.now();

        S1OpStateEvent event = S1OpStateEvent.builder()
                .warehouseCode(warehouseCode)
                .stage(stage)
                .action(action)
                .startSource(startSource)
                .entityType(entityType)
                .entityId(entityId)
                .orderId(orderId)
                .waveId(waveId)
                .cusCode(cusCode)
                .operatorId(s1ActorResolver.currentUserKey())
                .proxyBy(proxyBy)
                .teamCode(trimToNull(request.getTeamCode()))
                .binArea(trimToNull(request.getBinArea()))
                .attemptSeq(attemptSeq)
                .occurredAt(occurredAt)
                .totalQty(parseDecimal(totalQty))
                .build();

        S1OpsStateEventWriter.Outcome outcome = s1EventWriter.append(event);

        return S1OpsStartVO.builder()
                .entityType(entityType)
                .entityId(entityId)
                .stage(stage)
                .action(action)
                .attemptSeq(attemptSeq)
                .startSource(startSource)
                .proxyBy(proxyBy)
                .occurredAt(occurredAt)
                .recorded(outcome == S1OpsStateEventWriter.Outcome.WRITTEN)
                .degraded(outcome == S1OpsStateEventWriter.Outcome.DEGRADED)
                .build();
    }

    /**
     * 读取作业水位快照。
     * <p>
     * 用 {@code REPEATABLE READ} 只读事务把六条查询锁在同一视图上，共用一个
     * {@code observedAt}；任一查询失败即整体失败，不返回部分数据。
     * 这是「全有或全无」的刻意选择：宁可让下游看到明确的不可用，
     * 也不能让它拿一份缺了队列的快照去算产能。
     * </p>
     *
     * <p>
     * 仓库口径：{@code wm_om_qm_i} / {@code wm_to_down_goods} / {@code wm_om_notice_h} 三张业务表
     * 都没有仓库列（本库是单仓部署，仓标识只存在于 {@code wm_ops_state_event.warehouse_code}），
     * 因此 {@code warehouseCode} 只用于流水计数与回显，<b>不是</b>业务表的行级过滤条件。
     * 调用方的仓库范围强校验发生在 {@code S1ServiceTokenGuard}，不在这里。
     * </p>
     *
     * @param warehouseCode 本次生效的仓库代码；为空时回落到 {@code s1.event.warehouse}
     * @return 快照
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ,
            propagation = Propagation.REQUIRED)
    public S1OpsSnapshotVO snapshot(String warehouseCode) {
        String effectiveWarehouse = trimToNull(warehouseCode) == null
                ? defaultWarehouse() : warehouseCode.trim();
        LocalDateTime observedAt = LocalDateTime.now();
        try {
            Long pendingDownPickCount = s1OpsQueryMapper.countPendingDownPick();
            BigDecimal pendingDownPickQty = s1OpsQueryMapper.sumPendingDownPickQty();
            Long inTransitCount = s1OpsQueryMapper.countInTransit();
            BigDecimal inTransitQty = s1OpsQueryMapper.sumInTransitQty();
            Long pendingLoadRecheckCount = s1OpsQueryMapper.countPendingLoadRecheck();
            Long recentEventCount = s1OpsQueryMapper.countEventsSince(effectiveWarehouse, observedAt.minusMinutes(30));
            Long todayEventCount = s1OpsQueryMapper.countEventsSince(
                    effectiveWarehouse, LocalDate.now().atStartOfDay());
            LocalDateTime lastEventAt = s1OpsQueryMapper.selectLastEventAt(effectiveWarehouse);

            return S1OpsSnapshotVO.builder()
                    .warehouseCode(effectiveWarehouse)
                    .observedAt(observedAt)
                    .pendingDownPick(S1QueueStatVO.builder()
                            .count(nullToZero(pendingDownPickCount))
                            .totalQty(nullToZero(pendingDownPickQty))
                            .build())
                    .inTransit(S1QueueStatVO.builder()
                            .count(nullToZero(inTransitCount))
                            .totalQty(nullToZero(inTransitQty))
                            .build())
                    .pendingLoadRecheck(S1QueueStatVO.builder()
                            .count(nullToZero(pendingLoadRecheckCount))
                            .totalQty(BigDecimal.ZERO)
                            .build())
                    .recentEventCount(nullToZero(recentEventCount))
                    .todayEventCount(nullToZero(todayEventCount))
                    .lastEventAt(lastEventAt)
                    .build();
        } catch (DataAccessException e) {
            // 最常见的原因是流水表迁移脚本尚未执行。把它说清楚，
            // 别让运维对着一句 InvalidDataAccessResourceUsageException 猜。
            throw new S1UnavailableException(
                    "S1 水位快照查询失败，请确认 migrate_s1_day0_ops_state_event.sql 已执行且数据库可用："
                            + e.getMessage(), e);
        }
    }

    private String defaultWarehouse() {
        String configured = s1EventProperties.getWarehouse();
        return (configured == null || configured.isEmpty()) ? "W01" : configured;
    }

    private long nullToZero(Long value) {
        return value == null ? 0L : value.longValue();
    }

    private BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String upper(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private BigDecimal parseDecimal(String raw) {
        String text = trimToNull(raw);
        if (text == null) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
