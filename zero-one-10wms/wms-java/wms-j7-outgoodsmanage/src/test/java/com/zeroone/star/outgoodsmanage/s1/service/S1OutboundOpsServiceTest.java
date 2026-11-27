package com.zeroone.star.outgoodsmanage.s1.service;

import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.outgoodsmanage.mapper.TaskConfirMapper;
import com.zeroone.star.outgoodsmanage.s1.S1UnavailableException;
import com.zeroone.star.outgoodsmanage.s1.dto.S1OpsStartRequest;
import com.zeroone.star.outgoodsmanage.s1.mapper.S1OpsQueryMapper;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsSnapshotVO;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OpsStartVO;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventProperties;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 出库作业流水面契约测试（M0）
 * </p>
 *
 * <p>
 * 重点校验两件事：
 * 一是「前置状态守卫」不能省——已确认下架（{@code bin_sta='Y'}）的任务若还允许上报开始，
 * 会产出「先完成、后开始」的时间倒序样本，直接毒化 TBD-1 的工时配对；
 * 二是快照必须全有或全无，且在依赖缺失时给出可定位的 503 而不是裸 500。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1OutboundOpsServiceTest {

    private S1OutboundOpsService service;

    private TaskConfirMapper taskConfirMapper;

    private S1OpsQueryMapper queryMapper;

    private S1OpsStateEventWriter eventWriter;

    private S1ActorResolver actorResolver;

    @BeforeEach
    void setUp() {
        service = new S1OutboundOpsService();
        taskConfirMapper = mock(TaskConfirMapper.class);
        queryMapper = mock(S1OpsQueryMapper.class);
        eventWriter = mock(S1OpsStateEventWriter.class);
        actorResolver = mock(S1ActorResolver.class);

        S1EventProperties properties = new S1EventProperties();
        properties.setWarehouse("W01");

        ReflectionTestUtils.setField(service, "taskConfirMapper", taskConfirMapper);
        ReflectionTestUtils.setField(service, "s1OpsQueryMapper", queryMapper);
        ReflectionTestUtils.setField(service, "s1EventWriter", eventWriter);
        ReflectionTestUtils.setField(service, "s1ActorResolver", actorResolver);
        ReflectionTestUtils.setField(service, "s1EventProperties", properties);

        when(actorResolver.currentUserKey()).thenReturn("zhangsan");
        when(actorResolver.resolveProxyBy(any())).thenReturn(null);
        when(eventWriter.nextAttemptSeq(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        when(eventWriter.append(any(S1OpStateEvent.class)))
                .thenReturn(S1OpsStateEventWriter.Outcome.WRITTEN);
    }

    @Test
    @DisplayName("只接受待下架任务行：其它实体类型一律 400")
    void rejectsUnsupportedEntityType() {
        S1OpsStartRequest request = validRequest();
        request.setEntityType("WM_TO_DOWN");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.startOps(request));
        assertTrue(error.getMessage().contains("不支持的实体类型"), error.getMessage());
        verify(taskConfirMapper, never()).selectByIdForUpdate(anyString());
    }

    @Test
    @DisplayName("工序阶段白名单只含 TASK_CONFIRM 与 DOWN_PICK")
    void rejectsUnsupportedStage() {
        S1OpsStartRequest request = validRequest();
        request.setStage("LOAD_RECHECK");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.startOps(request));
        assertTrue(error.getMessage().contains("不支持的工序阶段"), error.getMessage());
    }

    @Test
    @DisplayName("本端点只接受 STARTED，避免把其它动作混进开始时刻样本")
    void rejectsUnsupportedAction() {
        S1OpsStartRequest request = validRequest();
        request.setAction("COMPLETED");

        assertThrows(IllegalArgumentException.class, () -> service.startOps(request));
    }

    @Test
    @DisplayName("开始时刻来源白名单外一律拒绝")
    void rejectsUnsupportedStartSource() {
        S1OpsStartRequest request = validRequest();
        request.setStartSource("GUESS");

        assertThrows(IllegalArgumentException.class, () -> service.startOps(request));
    }

    @Test
    @DisplayName("entityId 空白时拒绝，不进入加锁查询")
    void rejectsBlankEntityId() {
        S1OpsStartRequest request = validRequest();
        request.setEntityId("   ");

        assertThrows(IllegalArgumentException.class, () -> service.startOps(request));
        verify(taskConfirMapper, never()).selectByIdForUpdate(anyString());
    }

    @Test
    @DisplayName("任务不存在时返回 400 语义，不写事件")
    void rejectsMissingTask() {
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.startOps(validRequest()));
        assertTrue(error.getMessage().contains("待下架任务不存在"), error.getMessage());
        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("已确认下架的任务拒绝上报开始（防时间倒序样本）")
    void rejectsAlreadyConfirmedTask() {
        WmOmQmI task = task("Y");
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(task);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.startOps(validRequest()));
        assertTrue(error.getMessage().contains("已确认下架"), error.getMessage());
        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("正常上报写事件并回显 recorded=true")
    void writesEventOnRealStart() {
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(task("N"));

        S1OpsStartVO vo = service.startOps(validRequest());

        assertEquals("WM_OM_QM_I", vo.getEntityType());
        assertEquals("TASK_CONFIRM", vo.getStage());
        assertEquals("STARTED", vo.getAction());
        assertEquals("EXPLICIT_SCAN", vo.getStartSource());
        assertEquals(1, vo.getAttemptSeq().intValue());
        assertTrue(vo.getRecorded());
        assertFalse(vo.getDegraded());
        assertNull(vo.getProxyBy());

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        S1OpStateEvent event = captor.getValue();
        assertEquals("WM_OM_QM_I", event.getEntityType());
        assertEquals("T-1", event.getEntityId());
        assertEquals("OM-1", event.getOrderId(), "订单号取自任务行，不由调用方传入");
        assertEquals("zhangsan", event.getOperatorId(), "operator_id 取当前登录账号");
        assertEquals(new BigDecimal("12.500"), event.getTotalQty());
    }

    @Test
    @DisplayName("降级落库时回显 degraded=true 且 recorded=false")
    void marksDegradedWhenWriterDegrades() {
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(task("N"));
        when(eventWriter.append(any(S1OpStateEvent.class)))
                .thenReturn(S1OpsStateEventWriter.Outcome.DEGRADED);

        S1OpsStartVO vo = service.startOps(validRequest());

        assertFalse(vo.getRecorded());
        assertTrue(vo.getDegraded());
    }

    @Test
    @DisplayName("显式代报时把代报人落到 proxyBy")
    void setsProxyByWhenProxying() {
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(task("N"));
        when(actorResolver.resolveProxyBy("lisi")).thenReturn("zhangsan");
        S1OpsStartRequest request = validRequest();
        request.setOperatorId("lisi");

        S1OpsStartVO vo = service.startOps(request);
        assertEquals("zhangsan", vo.getProxyBy());

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        assertEquals("zhangsan", captor.getValue().getProxyBy());
    }

    @Test
    @DisplayName("空列表 ids 与非空 ids 之外的边界：未传 waveId 时回落到任务行波次")
    void fallsBackToRowWaveWhenRequestOmitsIt() {
        WmOmQmI task = task("N");
        task.setWaveId("WAVE-9");
        when(taskConfirMapper.selectByIdForUpdate("T-1")).thenReturn(task);

        service.startOps(validRequest());

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        assertEquals("WAVE-9", captor.getValue().getWaveId());
    }

    @Test
    @DisplayName("快照聚合三个队列并共用同一 observedAt")
    void snapshotAggregatesQueues() {
        when(queryMapper.countPendingDownPick()).thenReturn(5L);
        when(queryMapper.sumPendingDownPickQty()).thenReturn(new BigDecimal("60.000"));
        when(queryMapper.countInTransit()).thenReturn(3L);
        when(queryMapper.sumInTransitQty()).thenReturn(new BigDecimal("30.000"));
        when(queryMapper.countPendingLoadRecheck()).thenReturn(2L);
        when(queryMapper.countEventsSince(eq("W01"), any(LocalDateTime.class))).thenReturn(7L);
        when(queryMapper.selectLastEventAt("W01")).thenReturn(LocalDateTime.of(2026, 11, 27, 10, 0));

        S1OpsSnapshotVO snapshot = service.snapshot(null);

        assertEquals("W01", snapshot.getWarehouseCode());
        assertNotNull(snapshot.getObservedAt());
        assertEquals(5L, snapshot.getPendingDownPick().getCount().longValue());
        assertEquals(new BigDecimal("60.000"), snapshot.getPendingDownPick().getTotalQty());
        assertEquals(3L, snapshot.getInTransit().getCount().longValue());
        assertEquals(2L, snapshot.getPendingLoadRecheck().getCount().longValue());
        assertEquals(BigDecimal.ZERO, snapshot.getPendingLoadRecheck().getTotalQty());
        assertEquals(7L, snapshot.getRecentEventCount().longValue());
        assertEquals(7L, snapshot.getTodayEventCount().longValue());
        assertEquals(LocalDateTime.of(2026, 11, 27, 10, 0), snapshot.getLastEventAt());
    }

    @Test
    @DisplayName("依赖不可用时快照整体失败并给出可定位的提示（不返回部分数据）")
    void snapshotFailsWholeWhenDependencyMissing() {
        when(queryMapper.countPendingDownPick())
                .thenThrow(new InvalidDataAccessResourceUsageException("Table doesn't exist"));

        S1UnavailableException error = assertThrows(S1UnavailableException.class,
                () -> service.snapshot(null));
        assertTrue(error.getMessage().contains("migrate_s1_day0_ops_state_event.sql"),
                "错误提示必须指向确实的迁移脚本：" + error.getMessage());
    }

    @Test
    @DisplayName("显式指定仓库时流水计数按该仓过滤，业务表队列不受影响（单仓部署口径）")
    void snapshotHonorsExplicitWarehouse() {
        when(queryMapper.countPendingDownPick()).thenReturn(1L);
        when(queryMapper.sumPendingDownPickQty()).thenReturn(new BigDecimal("1.000"));
        when(queryMapper.countInTransit()).thenReturn(0L);
        when(queryMapper.sumInTransitQty()).thenReturn(BigDecimal.ZERO);
        when(queryMapper.countPendingLoadRecheck()).thenReturn(0L);
        when(queryMapper.countEventsSince(eq("W02"), any(LocalDateTime.class))).thenReturn(4L);
        when(queryMapper.selectLastEventAt("W02")).thenReturn(LocalDateTime.of(2026, 11, 27, 9, 30));

        S1OpsSnapshotVO snapshot = service.snapshot("W02");

        assertEquals("W02", snapshot.getWarehouseCode());
        assertEquals(4L, snapshot.getRecentEventCount().longValue());
        verify(queryMapper).selectLastEventAt("W02");
        verify(queryMapper, never()).selectLastEventAt("W01");
    }

    private S1OpsStartRequest validRequest() {
        S1OpsStartRequest request = new S1OpsStartRequest();
        request.setEntityType("wm_om_qm_i");
        request.setEntityId("T-1");
        request.setStage("task_confirm");
        return request;
    }

    private WmOmQmI task(String binSta) {
        WmOmQmI task = new WmOmQmI();
        task.setId("T-1");
        task.setOmNoticeId("OM-1");
        task.setCusCode("C-1");
        task.setBinId("B-01-01");
        task.setBinSta(binSta);
        task.setBaseGoodscount("12.500");
        return task;
    }
}
