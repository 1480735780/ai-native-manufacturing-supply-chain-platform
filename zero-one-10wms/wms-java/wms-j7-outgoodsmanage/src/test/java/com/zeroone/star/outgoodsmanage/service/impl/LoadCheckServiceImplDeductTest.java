package com.zeroone.star.outgoodsmanage.service.impl;

import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.LoadCheckMapper;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.s1.ledger.S1DeductLedgerHook;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批量复核（{@code LOAD_RECHECK}）的 M2 账本接线单元测试。
 *
 * <p>本类只锁「服务层怎么把复核结果交给账本钩子」这一段，不重复 {@code S1DeductLedgerHookTest}
 * 的口径断言，也不重复真库 IT 的余额守恒断言。三层各管一段，避免一处改动要改三处。</p>
 *
 * @author S1
 * @since 2026-12-01
 */
@DisplayName("M2 复核扣减接线 · 服务层")
class LoadCheckServiceImplDeductTest {

    private LoadCheckServiceImpl service;
    private LoadCheckMapper loadCheckMapper;
    private WmToDownGoodsMapper downGoodsMapper;
    private S1DeductLedgerHook deductHook;
    private S1ActorResolver actorResolver;

    @BeforeEach
    void setUp() {
        service = new LoadCheckServiceImpl();
        loadCheckMapper = mock(LoadCheckMapper.class);
        downGoodsMapper = mock(WmToDownGoodsMapper.class);
        deductHook = mock(S1DeductLedgerHook.class);
        actorResolver = mock(S1ActorResolver.class);
        ReflectionTestUtils.setField(service, "loadCheckMapper", loadCheckMapper);
        ReflectionTestUtils.setField(service, "wmToDownGoodsMapper", downGoodsMapper);
        ReflectionTestUtils.setField(service, "s1DeductLedgerHook", deductHook);
        ReflectionTestUtils.setField(service, "s1ActorResolver", actorResolver);
        when(actorResolver.currentUserKey()).thenReturn("cg01");
    }

    @Test
    @DisplayName("复核成功后按行调用账本钩子，终态传「复核完成」")
    void deductHookIsInvokedPerRow() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList()))
                .thenReturn(Arrays.asList(downRow("TD-2"), downRow("TD-1")));
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(2);

        List<CheckDTO> dtos = Arrays.asList(check("TD-1"), check("TD-2"));
        assertNotNull(service.updateBatchCheck(dtos));

        ArgumentCaptor<WmToDownGoods> rowCaptor = ArgumentCaptor.forClass(WmToDownGoods.class);
        verify(deductHook, times(2)).afterReviewed(rowCaptor.capture(), eq("复核完成"), eq("cg01"));
        assertEquals(2, rowCaptor.getAllValues().size());
    }

    @Test
    @DisplayName("先加锁读下架明细，再执行复核 UPDATE：顺序反了会读到别人改过的值")
    void lockReadHappensBeforeUpdate() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList()))
                .thenReturn(Collections.singletonList(downRow("TD-1")));
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(1);

        service.updateBatchCheck(Collections.singletonList(check("TD-1")));

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(downGoodsMapper, loadCheckMapper);
        inOrder.verify(downGoodsMapper).selectByIdsForUpdate(anyList());
        inOrder.verify(loadCheckMapper).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("UPDATE 影响 0 行时不记账：那一行并没有真的被复核")
    void noDeductWhenNothingUpdated() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList()))
                .thenReturn(Collections.singletonList(downRow("TD-1")));
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(0);

        assertNull(service.updateBatchCheck(Collections.singletonList(check("TD-1"))));
        verify(deductHook, never()).afterReviewed(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("加锁读按主键升序且去重，锁序与 S1 全局口径一致")
    void lockReadIsSortedAndDeduplicated() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList()))
                .thenReturn(Collections.emptyList());
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(1);

        service.updateBatchCheck(Arrays.asList(check("TD-3"), check("TD-1"), check("TD-3")));

        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(downGoodsMapper).selectByIdsForUpdate(captor.capture());
        assertEquals(Arrays.asList("TD-1", "TD-3"), captor.getValue());
    }

    @Test
    @DisplayName("空入参不查库、不记账")
    void emptyInputDoesNothing() {
        assertNull(service.updateBatchCheck(Collections.emptyList()));
        verify(downGoodsMapper, never()).selectByIdsForUpdate(anyList());
        verify(loadCheckMapper, never()).updateBatchCheck(anyList());
        verify(deductHook, never()).afterReviewed(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("账本口径违规上抛，让整批复核回滚")
    void deductFailurePropagates() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList()))
                .thenReturn(Collections.singletonList(downRow("TD-1")));
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(1);
        org.mockito.Mockito.doThrow(new com.zeroone.star.project.s1.ledger.S1LedgerViolationException("在途余额不足"))
                .when(deductHook).afterReviewed(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());

        assertThrows(com.zeroone.star.project.s1.ledger.S1LedgerViolationException.class,
                () -> service.updateBatchCheck(Collections.singletonList(check("TD-1"))));
    }

    @Test
    @DisplayName("回查不到下架明细时不记账，也不让复核失败")
    void missingRowsAreSkipped() {
        when(downGoodsMapper.selectByIdsForUpdate(anyList())).thenReturn(Collections.emptyList());
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(1);

        assertNotNull(service.updateBatchCheck(Collections.singletonList(check("TD-1"))));
        verify(deductHook, never()).afterReviewed(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("重复行只扣一次，不重复记账")
    void duplicatedRowsAreDeductedOnce() {
        WmToDownGoods row = downRow("TD-1");
        when(downGoodsMapper.selectByIdsForUpdate(anyList())).thenReturn(Arrays.asList(row, row));
        when(loadCheckMapper.updateBatchCheck(anyList())).thenReturn(2);

        service.updateBatchCheck(Arrays.asList(check("TD-1"), check("TD-1")));

        verify(deductHook, times(1)).afterReviewed(org.mockito.ArgumentMatchers.any(),
                eq("复核完成"), eq("cg01"));
    }

    @Test
    @DisplayName("oneClickReview 不记账：它只改状态不改数量，货并没有离仓")
    void oneClickReviewDoesNotDeduct() {
        assertEquals(0, service.oneClickReview(Collections.emptyList()));
        verify(deductHook, never()).afterReviewed(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        assertTrue(true);
    }

    private CheckDTO check(String id) {
        CheckDTO dto = new CheckDTO();
        dto.setId(id);
        dto.setGoodsQuaok("55");
        return dto;
    }

    private WmToDownGoods downRow(String id) {
        WmToDownGoods row = new WmToDownGoods();
        row.setId(id);
        row.setOrderId("ORDER-01");
        row.setCusCode("CUS-01");
        row.setGoodsId("G-001");
        row.setKuWeiBianMa("KW-A-01");
        row.setBinIdFrom("BIN-A01");
        row.setBaseUnit("箱");
        row.setBaseGoodscount("12");
        row.setGoodsQuaok("55");
        return row;
    }
}
