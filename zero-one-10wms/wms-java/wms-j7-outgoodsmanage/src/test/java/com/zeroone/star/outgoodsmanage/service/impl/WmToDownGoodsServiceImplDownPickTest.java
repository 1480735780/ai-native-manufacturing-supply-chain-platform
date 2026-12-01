package com.zeroone.star.outgoodsmanage.service.impl;

import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.s1.ledger.S1TransferLedgerHook;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyBaseDTO;
import com.zeroone.star.project.dto.j7.adpick.AdPickModifyDTO;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventProperties;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 下架（{@code DOWN_PICK}）作业流水埋点单元测试。
 *
 * <p>下架是 Day 0 流水的第三个真实写入点：{@code wm_to_down_goods} 的
 * {@code goods_quaok}/{@code down_sta} 只能由拣货单修改接口写入，因此埋点必须挂在
 * {@code modifyAdPick}/{@code modifyAdPickList} 上，且只对「值确实变了」的行落事件。</p>
 *
 * @author S1
 * @version 1.0.0
 */
class WmToDownGoodsServiceImplDownPickTest {

    private static final String GOODS_NAME = "可口可乐330ml";
    private static final String IM_CUS_CODE = "IM-001";

    private WmToDownGoodsServiceImpl service;
    private WmToDownGoodsMapper mapper;
    private S1OpsStateEventWriter eventWriter;
    private S1ActorResolver actorResolver;
    private S1TransferLedgerHook transferLedgerHook;

    @BeforeEach
    void setUp() {
        service = new WmToDownGoodsServiceImpl();
        mapper = mock(WmToDownGoodsMapper.class);
        eventWriter = mock(S1OpsStateEventWriter.class);
        actorResolver = mock(S1ActorResolver.class);
        transferLedgerHook = mock(S1TransferLedgerHook.class);
        ReflectionTestUtils.setField(service, "wmToDownGoodsMapper", mapper);
        ReflectionTestUtils.setField(service, "s1EventWriter", eventWriter);
        ReflectionTestUtils.setField(service, "s1ActorResolver", actorResolver);
        ReflectionTestUtils.setField(service, "s1EventProperties", new S1EventProperties());
        // M2 账本：下架即搬运。本类只验事件埋点，账本搬运由 S1TransferLedgerHookTest /
        // S1TransferLedgerMySqlIT 覆盖，这里用 mock 把两者隔开。
        ReflectionTestUtils.setField(service, "s1TransferLedgerHook", transferLedgerHook);

        when(actorResolver.currentUserKey()).thenReturn("cg01");
        when(eventWriter.nextAttemptSeq(anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        when(eventWriter.append(any(S1OpStateEvent.class))).thenReturn(S1OpsStateEventWriter.Outcome.WRITTEN);
    }

    @Test
    @DisplayName("实际完成数量变化时写一条 DOWN_PICK/COMPLETED 流水")
    void writesEventOnRealChange() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        AdPickModifyDTO dto = request("12", null, "12.000");
        assertTrue(service.modifyAdPick(dto));

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        S1OpStateEvent event = captor.getValue();

        assertEquals(S1EventType.Stage.DOWN_PICK, event.getStage());
        assertEquals(S1EventType.Action.COMPLETED, event.getAction());
        assertEquals(S1EventType.EntityType.WM_TO_DOWN, event.getEntityType());
        assertEquals("TD-1", event.getEntityId());
        assertEquals("SO-1", event.getOrderId());
        assertEquals("C001", event.getCusCode());
        assertEquals("W01", event.getWarehouseCode());
        assertEquals("cg01", event.getOperatorId());
        assertEquals(1, event.getAttemptSeq().intValue());
        assertEquals("ds=N|qk=12", event.getBizSeq());
        assertEquals(new BigDecimal("12.000"), event.getTotalQty());
        assertNotNull(event.getOccurredAt());
        verify(eventWriter).nextAttemptSeq("W01", S1EventType.EntityType.WM_TO_DOWN, "TD-1",
                S1EventType.Stage.DOWN_PICK);
    }

    @Test
    @DisplayName("重复提交同样的值不写流水（避免制造假跃迁样本）")
    void skipsWhenSubmittedValuesEqualBefore() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("12", "N", "12.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        assertTrue(service.modifyAdPick(request("12", null, "12.000")));

        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
        verify(eventWriter, never()).nextAttemptSeq(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("加锁读取不到 before 行时不写流水（无法判定跃迁）")
    void skipsWhenBeforeRowsMissing() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList())).thenReturn(Collections.emptyList());
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        assertTrue(service.modifyAdPick(request("12", "DONE", "12.000")));

        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("下架状态单独变化也算真实跃迁，并进 bizSeq 留档")
    void treatsStatusChangeAsTransition() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("12", "N", "12.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        service.modifyAdPick(request(null, "DONE", null));

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        assertEquals("ds=DONE|qk=12", captor.getValue().getBizSeq());
    }

    @Test
    @DisplayName("批量路径不写 down_sta，故只能靠数量变化判跃迁")
    void batchPathJudgesByQuantityOnly() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateBatchByGoodsAndOrder(anyList())).thenReturn(1);

        AdPickModifyBaseDTO changed = baseRequest("10", "11.000");
        assertTrue(service.modifyAdPickList(Collections.singletonList(changed)));

        ArgumentCaptor<S1OpStateEvent> captor = ArgumentCaptor.forClass(S1OpStateEvent.class);
        verify(eventWriter).append(captor.capture());
        // 批量路径 down_sta 恒视为未提交，因此沿用 before 的 N
        assertEquals("ds=N|qk=10", captor.getValue().getBizSeq());
        assertEquals(new BigDecimal("11.000"), captor.getValue().getTotalQty());
    }

    @Test
    @DisplayName("批量路径同值提交不写流水")
    void batchPathSkipsUnchangedRows() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateBatchByGoodsAndOrder(anyList())).thenReturn(1);

        assertTrue(service.modifyAdPickList(Collections.singletonList(baseRequest("10", "10.000"))));

        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("多行命中时只为真实变化行写事件")
    void writesOnlyForChangedRowsAmongMany() {
        WmToDownGoods changedRow = beforeRow("10", "N", "10.000");
        WmToDownGoods sameRow = beforeRow("20", "N", "20.000");
        sameRow.setId("TD-2");
        sameRow.setGoodsName("雪碧330ml");
        when(mapper.selectByGoodsAndOrderForUpdate(anyList())).thenReturn(Arrays.asList(changedRow, sameRow));
        when(mapper.updateBatchByGoodsAndOrder(anyList())).thenReturn(2);

        List<AdPickModifyBaseDTO> dtos = Arrays.asList(
                baseRequest("12", "12.000"),
                baseRequestFor("雪碧330ml", "20", "20.000"));
        assertTrue(service.modifyAdPickList(dtos));

        verify(eventWriter, times(1)).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("流水降级丢弃时不影响主业务返回（fail-open 只丢事件不丢作业结果）")
    void degradedWriterDoesNotBreakMainFlow() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);
        when(eventWriter.append(any(S1OpStateEvent.class))).thenReturn(S1OpsStateEventWriter.Outcome.DEGRADED);

        assertTrue(service.modifyAdPick(request("12", null, "12.000")));

        verify(eventWriter).append(any(S1OpStateEvent.class));
    }

    @Test
    @DisplayName("空/全空定位键的批量请求直接返回 false 且不查库")
    void rejectsEmptyBatch() {
        assertFalse(service.modifyAdPickList(Collections.<AdPickModifyBaseDTO>emptyList()));

        verify(mapper, never()).selectByGoodsAndOrderForUpdate(anyList());
        verify(eventWriter, never()).append(any(S1OpStateEvent.class));
    }

    // ---------------------------------------------------------------- M2 账本搬运

    @Test
    @DisplayName("数量真的变了才搬运：调用钩子并带上更新后的基本单位数量")
    void transferIsInvokedWhenQuantityChanges() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        assertTrue(service.modifyAdPick(request("12", null, "12.000")));

        ArgumentCaptor<WmToDownGoods> rowCaptor = ArgumentCaptor.forClass(WmToDownGoods.class);
        verify(transferLedgerHook).afterDownPick(rowCaptor.capture(), eq("12.000"), eq("cg01"));
        assertEquals("TD-1", rowCaptor.getValue().getId());
    }

    @Test
    @DisplayName("只改 down_sta 不搬运：数量未提交时不得把整批货搬进在途桶")
    void transferIsSkippedOnStatusOnlyTransition() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("12", "N", "12.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        service.modifyAdPick(request(null, "DONE", null));

        // 事件照写（状态跃迁是作业留档），但账本一行不动。
        verify(eventWriter).append(any(S1OpStateEvent.class));
        verify(transferLedgerHook, never()).afterDownPick(any(), any(), any());
    }

    @Test
    @DisplayName("重复提交同样的值：既不写事件也不搬运")
    void transferIsSkippedWhenNothingChanges() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("12", "N", "12.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);

        service.modifyAdPick(request("12", null, "12.000"));

        verify(transferLedgerHook, never()).afterDownPick(any(), any(), any());
    }

    @Test
    @DisplayName("搬运抛异常必须穿透，不能吞掉留下「事件写了、货没搬」")
    void transferFailurePropagates() {
        when(mapper.selectByGoodsAndOrderForUpdate(anyList()))
                .thenReturn(Collections.singletonList(beforeRow("10", "N", "10.000")));
        when(mapper.updateByGoodsAndOrder(any(AdPickModifyDTO.class))).thenReturn(1);
        when(transferLedgerHook.afterDownPick(any(), any(), any()))
                .thenThrow(new com.zeroone.star.project.s1.ledger.S1LedgerViolationException("占用量超过实物量"));

        assertThrows(com.zeroone.star.project.s1.ledger.S1LedgerViolationException.class,
                () -> service.modifyAdPick(request("12", null, "12.000")));
    }

    private WmToDownGoods beforeRow(String goodsQuaok, String downSta, String baseGoodscount) {
        WmToDownGoods row = new WmToDownGoods();
        row.setId("TD-1");
        row.setOrderId("SO-1");
        row.setCusCode("C001");
        row.setGoodsName(GOODS_NAME);
        row.setImCusCode(IM_CUS_CODE);
        row.setGoodsQua("10");
        row.setGoodsQuaok(goodsQuaok);
        row.setDownSta(downSta);
        row.setBaseGoodscount(baseGoodscount);
        return row;
    }

    private AdPickModifyDTO request(String goodsQuaok, String downSta, String baseGoodscount) {
        AdPickModifyDTO dto = new AdPickModifyDTO();
        dto.setGoodsName(GOODS_NAME);
        dto.setImCusCode(IM_CUS_CODE);
        dto.setGoodsQuaok(goodsQuaok);
        dto.setDownSta(downSta);
        dto.setBaseGoodscount(baseGoodscount);
        return dto;
    }

    private AdPickModifyBaseDTO baseRequest(String goodsQuaok, String baseGoodscount) {
        return baseRequestFor(GOODS_NAME, goodsQuaok, baseGoodscount);
    }

    private AdPickModifyBaseDTO baseRequestFor(String goodsName, String goodsQuaok, String baseGoodscount) {
        AdPickModifyBaseDTO dto = new AdPickModifyBaseDTO();
        dto.setGoodsName(goodsName);
        dto.setImCusCode(IM_CUS_CODE);
        dto.setGoodsQuaok(goodsQuaok);
        dto.setBaseGoodscount(baseGoodscount);
        return dto;
    }
}
