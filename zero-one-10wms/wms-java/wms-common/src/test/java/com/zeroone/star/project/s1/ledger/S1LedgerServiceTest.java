package com.zeroone.star.project.s1.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：账本记账服务的编排测试（开关、幂等、建行、CAS 重试、回滚语义）
 * </p>
 *
 * <p>
 * 用 mock 的 mapper 精确控制"读到了什么版本、写回返回几行"，
 * 从而验证 service 在四种关键分支上的行为：
 * 关闭不落库、重放不二次记账、建行/更新走对版本号、并发冲突重试而口径违规直接抛。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1LedgerServiceTest {

    private S1LedgerMapper mapper;
    private S1LedgerProperties properties;
    private S1LedgerService service;

    @BeforeEach
    void setUp() {
        mapper = mock(S1LedgerMapper.class);
        properties = new S1LedgerProperties();
        properties.setEnabled(true);
        service = new S1LedgerService(mapper, properties);
    }

    @Test
    @DisplayName("默认关闭：s1.ledger.enabled=false 时不查库不写库，直接抛未开启异常")
    void disabledDoesNotTouchDatabase() {
        properties.setEnabled(false);

        S1LedgerDisabledException ex = assertThrows(S1LedgerDisabledException.class,
                () -> service.post(putawayCommand("10")));

        assertTrue(ex.getMessage().contains("s1.ledger.enabled=false"), ex.getMessage());
        verifyNoInteractions(mapper);
    }

    @Test
    @DisplayName("幂等重放：幂等键已存在时返回原流水号，不锁余额、不重复记账")
    void replayedRequestReturnsExistingLedgerId() {
        S1LedgerRecord existing = new S1LedgerRecord();
        existing.setLedgerId(9L);
        existing.setBizIdemKey("PA-1");
        when(mapper.selectLedgerByBizKey("PA-1")).thenReturn(existing);

        S1LedgerResult result = service.post(putawayCommand("10"));

        assertTrue(result.isReplayed());
        assertEquals(9L, result.getLedgerId());
        verify(mapper, never()).selectForUpdate(any(S1LotKey.class));
        verify(mapper, never()).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("首次记账：行不存在则建行（version=1，与 DDL 默认一致）并追加流水，返回新流水号")
    void firstPostingCreatesBalanceRow() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(null);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.insertBalance(any(S1LotBalanceRow.class))).thenReturn(1);
        stubLedgerInsert(77L);

        S1LedgerResult result = service.post(putawayCommand("10"));

        assertFalse(result.isReplayed());
        assertEquals(77L, result.getLedgerId());

        ArgumentCaptor<S1LotBalanceRow> rowCaptor = ArgumentCaptor.forClass(S1LotBalanceRow.class);
        verify(mapper).insertBalance(rowCaptor.capture());
        assertQty("10", rowCaptor.getValue().getPhysicalQty());
        assertEquals(S1LotBalanceRow.DEFAULT_VERSION, rowCaptor.getValue().getVersion());

        ArgumentCaptor<S1LedgerRecord> recordCaptor = ArgumentCaptor.forClass(S1LedgerRecord.class);
        verify(mapper).insertLedger(recordCaptor.capture());
        assertEquals("PUTAWAY", recordCaptor.getValue().getOpType());
        assertEquals("tester", recordCaptor.getValue().getOperatorId());
    }

    @Test
    @DisplayName("已有余额行：带旧版本号做 CAS，写回时版本 +1")
    void postingExistingRowUsesVersionCas() {
        S1LotBalanceRow current = rowOf(4L, "10");
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(current);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), eq(4L))).thenReturn(1);
        stubLedgerInsert(88L);

        S1LedgerResult result = service.post(putawayCommand("5"));

        assertEquals(88L, result.getLedgerId());
        ArgumentCaptor<S1LotBalanceRow> rowCaptor = ArgumentCaptor.forClass(S1LotBalanceRow.class);
        verify(mapper).updateByVersion(rowCaptor.capture(), eq(4L));
        assertQty("15", rowCaptor.getValue().getPhysicalQty());
        assertEquals(5L, rowCaptor.getValue().getVersion());
    }

    @Test
    @DisplayName("版本冲突：CAS 返回 0 时重读重试，第二次成功，不静默覆盖")
    void versionConflictRetries() {
        S1LotBalanceRow stale = rowOf(1L, "10");
        S1LotBalanceRow fresh = rowOf(2L, "10");
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(stale, fresh);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), eq(1L))).thenReturn(0);
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), eq(2L))).thenReturn(1);
        stubLedgerInsert(99L);

        S1LedgerResult result = service.post(putawayCommand("5"));

        assertEquals(99L, result.getLedgerId());
        verify(mapper).updateByVersion(any(S1LotBalanceRow.class), eq(1L));
        verify(mapper).updateByVersion(any(S1LotBalanceRow.class), eq(2L));
    }

    @Test
    @DisplayName("口径违规：数量超出 3 位小数时不写任何表，异常向上抛")
    void violationAbortsWithoutWriting() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(null);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);

        assertThrows(S1LedgerViolationException.class, () -> service.post(putawayCommand("1.2345")));

        verify(mapper, never()).insertBalance(any(S1LotBalanceRow.class));
        verify(mapper, never()).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("流水唯一键冲突：明确抛异常触发整体回滚，不吞掉脏余额")
    void ledgerDuplicateRollsBack() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenReturn(null);
        when(mapper.selectLedgerByBizKey(anyString())).thenReturn(null);
        when(mapper.insertBalance(any(S1LotBalanceRow.class))).thenReturn(1);
        when(mapper.insertLedger(any(S1LedgerRecord.class))).thenThrow(new DuplicateKeyException("dup"));

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(putawayCommand("10")));

        assertTrue(ex.getMessage().contains("事务已整体回滚"), ex.getMessage());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    @Test
    @DisplayName("同桶移库：一条命令展开成 OUT/IN 两笔流水，幂等键带后缀")
    void locationMoveExpandsIntoTwoDerivedPostings() {
        when(mapper.selectForUpdate(any(S1LotKey.class))).thenAnswer(invocation -> {
            S1LotKey key = invocation.getArgument(0);
            S1LotBalanceRow row = S1LotBalanceRow.zeroOf(key, "个");
            row.setPhysicalQty(new BigDecimal("A-01-01".equals(key.getLocationCode()) ? "10" : "0"));
            row.setVersion(1L);
            return row;
        });
        when(mapper.updateByVersion(any(S1LotBalanceRow.class), eq(1L))).thenReturn(1);
        stubLedgerInsert(77L);

        S1LedgerResult result = service.post(moveCommand("A-01-01", "B-02-02", "4", "MV-1"));

        ArgumentCaptor<S1LedgerRecord> captor = ArgumentCaptor.forClass(S1LedgerRecord.class);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(2)).insertLedger(captor.capture());
        S1LedgerRecord out = captor.getAllValues().get(0);
        S1LedgerRecord in = captor.getAllValues().get(1);
        assertEquals(S1LedgerOp.LOCATION_MOVE_OUT.name(), out.getOpType());
        assertEquals(S1LedgerOp.LOCATION_MOVE_IN.name(), in.getOpType());
        assertEquals("MV-1:OUT", out.getBizIdemKey());
        assertEquals("MV-1:IN", in.getBizIdemKey());
        assertEquals("A-01-01", out.getLocationCode());
        assertEquals("B-02-02", in.getLocationCode());
        assertEquals(77L, result.getLedgerId());
        assertFalse(result.isReplayed());
    }

    @Test
    @DisplayName("同桶移库：源库位与目标库位相同直接拒绝，不落任何流水")
    void locationMoveRejectsSameLocation() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(moveCommand("A-01-01", "A-01-01", "4", "MV-2")));

        assertTrue(ex.getMessage().contains("相同"), ex.getMessage());
        verify(mapper, never()).insertLedger(any(S1LedgerRecord.class));
    }

    @Test
    @DisplayName("同桶移库：只允许换库位，货主不同即拒绝")
    void locationMoveRejectsDifferentOwner() {
        S1LedgerCommand base = moveCommand("A-01-01", "B-02-02", "4", "MV-3");
        S1LotKey target = S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode("B-02-02")
                .palletId("P001")
                .cusCode("C999")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .build();
        S1LedgerCommand cmd = S1LedgerCommand.builder()
                .op(S1LedgerOp.LOCATION_MOVE)
                .key(base.getKey())
                .targetKey(target)
                .qty("4")
                .baseUnit("个")
                .executionId("exec-mv")
                .orderId("D-MV")
                .operatorId("tester")
                .bizIdemKey("MV-3")
                .build();

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(cmd));

        assertTrue(ex.getMessage().contains("只允许换库位"), ex.getMessage());
    }

    private static S1LedgerCommand moveCommand(String from, String to, String qty, String bizKey) {
        S1LotKey source = S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(from)
                .palletId("P001")
                .cusCode("C001")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .build();
        S1LotKey target = S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(to)
                .palletId("P001")
                .cusCode("C001")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .build();
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.LOCATION_MOVE)
                .key(source)
                .targetKey(target)
                .qty(qty)
                .baseUnit("个")
                .executionId("exec-mv")
                .orderId("D-MV")
                .operatorId("tester")
                .bizIdemKey(bizKey)
                .build();
    }

    private void stubLedgerInsert(final long ledgerId) {
        doAnswer(invocation -> {
            S1LedgerRecord record = invocation.getArgument(0);
            record.setLedgerId(ledgerId);
            return 1;
        }).when(mapper).insertLedger(any(S1LedgerRecord.class));
    }

    private static S1LedgerCommand putawayCommand(String qty) {
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.PUTAWAY)
                .key(S1LotKey.builder()
                        .warehouseCode("WH01")
                        .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                        .locationCode("A-01-01")
                        .palletId("P001")
                        .cusCode("C001")
                        .goodsId("G001")
                        .goodsBatch("B20261201")
                        .build())
                .qty(qty)
                .baseUnit("个")
                .executionId("exec-1")
                .orderId("D001")
                .operatorId("tester")
                .bizIdemKey("PA-1")
                .build();
    }

    private static S1LotBalanceRow rowOf(long version, String physical) {
        S1LotBalanceRow row = S1LotBalanceRow.zeroOf(S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode("A-01-01")
                .palletId("P001")
                .cusCode("C001")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .build(), "个");
        row.setPhysicalQty(new BigDecimal(physical));
        row.setVersion(version);
        return row;
    }

    private static void assertQty(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + (actual == null ? "null" : actual.toPlainString()));
    }
}
