package com.zeroone.star.stockln.s1.backfill;

import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 期初回填作业的单测。
 * </p>
 *
 * <p>这些用例锁死的是回填最容易出事的四条纪律：</p>
 * <ol>
 *     <li>账本没开就不许写（{@code s1.ledger.enabled=false} 直接阻断）；</li>
 *     <li>试算不许碰账本；</li>
 *     <li>一行都写不进去的行（缺字段 / 净额非正 / 单位打架 / 已冻结）必须显式跳过并说清原因，
 *         不能悄悄吞掉；</li>
 *     <li>没有批次归属的行必须进差异清单，不能静默归到某个批次。</li>
 * </ol>
 */
class S1BackfillServiceTest {

    private S1BackfillService service;

    private S1BackfillMapper mapper;

    private S1LedgerService ledgerService;

    private S1LedgerProperties properties;

    @BeforeEach
    void setUp() {
        service = new S1BackfillService();
        mapper = mock(S1BackfillMapper.class);
        ledgerService = mock(S1LedgerService.class);
        properties = new S1LedgerProperties();
        properties.setEnabled(true);
        properties.setWarehouse("W01");
        S1ActorResolver actorResolver = mock(S1ActorResolver.class);
        when(actorResolver.currentUserKey()).thenReturn("caiwu001");

        ReflectionTestUtils.setField(service, "mapper", mapper);
        ReflectionTestUtils.setField(service, "ledgerService", ledgerService);
        ReflectionTestUtils.setField(service, "properties", properties);
        ReflectionTestUtils.setField(service, "actorResolver", actorResolver);

        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>());
        when(mapper.selectViewRows()).thenReturn(new ArrayList<>());
        when(mapper.selectInTransitRows()).thenReturn(new ArrayList<>());
        when(mapper.selectFrozenKeys(anyString())).thenReturn(new ArrayList<>());
        when(ledgerService.post(any())).thenReturn(S1LedgerResult.posted(1L, "biz"));
    }

    private S1BackfillSourceRow source(String srcClass, String location, String pallet, String cus,
                                        String goods, String batch, String pro, String unit, String qty) {
        S1BackfillSourceRow row = new S1BackfillSourceRow();
        row.setSrcClass(srcClass);
        row.setLocationCode(location);
        row.setPalletId(pallet);
        row.setCusCode(cus);
        row.setGoodsId(goods);
        row.setGoodsBatch(batch);
        row.setProData(pro);
        row.setBaseUnit(unit);
        row.setQty(qty == null ? null : new BigDecimal(qty));
        return row;
    }

    private S1BackfillSourceRow physical(String qty) {
        return source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-A-01", "BIN-A01", "1250",
                "123456789", "B1", "2025-12-01", "支", qty);
    }

    @Test
    @DisplayName("账本没开时回填直接阻断，连源表都不读")
    void applyIsBlockedWhenLedgerDisabled() {
        properties.setEnabled(false);
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));

        S1BackfillReport report = service.apply("W01");

        assertEquals(S1BackfillReport.STATUS_BLOCKED, report.getStatus());
        assertTrue(report.getBlockedReason().contains("s1.ledger.enabled=false"));
        verify(mapper, never()).selectSourceRows();
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("试算不写账本")
    void planDoesNotWriteLedger() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(S1BackfillReport.MODE_PLAN, report.getMode());
        assertEquals(1, report.getPlannedItems());
        verify(ledgerService, never()).post(any());
    }

    @Test
    @DisplayName("执行回填逐行入账，算子与桶按段区分")
    void applyPostsEachPlannedItem() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Arrays.asList(
                physical("120"),
                source(S1BackfillSourceRow.CLASS_ALLOCATED, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "-10"))));

        S1BackfillReport report = service.apply("W01");

        assertEquals(2, report.getPostedItems());
        assertEquals(0, report.getFailedItems());
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService, times(2)).post(captor.capture());
        List<S1LedgerCommand> commands = captor.getAllValues();
        assertEquals("PUTAWAY", commands.get(0).getOp().name());
        assertEquals("ON_HAND", commands.get(0).getKey().getStorageBucket());
        assertEquals("ALLOCATE", commands.get(1).getOp().name());
        assertEquals("ON_HAND", commands.get(1).getKey().getStorageBucket());
        assertEquals(new BigDecimal("10"), commands.get(1).getQty());
    }

    @Test
    @DisplayName("幂等重放不重复记账，状态记为 REPLAYED")
    void applyMarksReplayedItems() {
        when(ledgerService.post(any())).thenReturn(S1LedgerResult.replayed(7L, "biz"));
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));

        S1BackfillReport report = service.apply("W01");

        assertEquals(1, report.getReplayedItems());
        assertEquals(0, report.getPostedItems());
        assertEquals(S1BackfillReport.Item.STATUS_REPLAYED,
                report.getItems().get(0).getStatus());
    }

    @Test
    @DisplayName("一行记账失败不影响其它行，失败进报告")
    void applyKeepsGoingAfterFailure() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Arrays.asList(
                physical("120"),
                source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-B-01", "BIN-B01", "1250",
                        "RL001", "B2", "2026-01-01", "瓶", "60"))));
        when(ledgerService.post(any())).thenThrow(new IllegalStateException("余额行已冻结"))
                .thenReturn(S1LedgerResult.posted(2L, "biz"));

        S1BackfillReport report = service.apply("W01");

        assertEquals(1, report.getFailedItems());
        assertEquals(1, report.getPostedItems());
        assertEquals(S1BackfillReport.STATUS_FAILED, report.getStatus());
        assertTrue(report.getItems().get(0).getReason().contains("余额行已冻结"));
    }

    @Test
    @DisplayName("已冻结的余额行不写，并说清原因")
    void applySkipsFrozenRows() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));
        when(mapper.selectFrozenKeys("W01")).thenReturn(new ArrayList<>(Collections.singletonList(
                "W01|ON_HAND|KW-A-01|BIN-A01|1250|123456789|B1|2025-12-01")));

        S1BackfillReport report = service.apply("W01");

        assertEquals(1, report.getSkippedItems());
        assertEquals(0, report.getPostedItems());
        assertTrue(report.getItems().get(0).getReason().contains("DRIFT_FROZEN"));
    }

    @Test
    @DisplayName("读不到冻结状态时不中断，差异清单留痕")
    void applySurvivesFrozenCheckFailure() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));
        when(mapper.selectFrozenKeys(anyString())).thenThrow(new IllegalStateException("账本表不存在"));

        S1BackfillReport report = service.apply("W01");

        assertEquals(1, report.getPostedItems());
        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_FROZEN_CHECK_UNAVAILABLE.equals(diff.getReason())) {
                found = true;
            }
        }
        assertTrue(found, "读不到冻结状态必须留一条差异");
    }

    @Test
    @DisplayName("没有批次归属的行进差异清单")
    void planReportsNoBatchDiff() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "", "2025-12-01", "支", "120"))));

        S1BackfillReport report = service.plan("W01");

        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_NO_BATCH.equals(diff.getReason())) {
                found = true;
                assertEquals(new BigDecimal("120"), diff.getActualQty());
            }
        }
        assertTrue(found, "无批次行必须显式登记");
        assertEquals(S1BackfillReport.STATUS_REVIEW_REQUIRED, report.getStatus());
    }

    @Test
    @DisplayName("与业务视图对不上时登记差异")
    void planReportsViewMismatch() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));
        when(mapper.selectViewRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_VIEW, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "", "2025-12-01", "支", "130"))));

        S1BackfillReport report = service.plan("W01");

        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_VIEW_MISMATCH.equals(diff.getReason())) {
                found = true;
                assertEquals(new BigDecimal("130"), diff.getExpectedQty());
                assertEquals(new BigDecimal("120"), diff.getActualQty());
            }
        }
        assertTrue(found, "净额对不上必须登记");
    }

    @Test
    @DisplayName("待上架未上架的货物只登记差异，不进账本")
    void planReportsPendingNotShelved() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_PENDING, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "30"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(0, report.getPlannedItems());
        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_PENDING_NOT_SHELVED.equals(diff.getReason())) {
                found = true;
            }
        }
        assertTrue(found, "待上架必须登记成差异");
    }

    @Test
    @DisplayName("占用行找不到对应实物行时登记差异")
    void planReportsAllocatedWithoutPhysical() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_ALLOCATED, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "-10"))));

        S1BackfillReport report = service.plan("W01");

        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_ALLOCATED_WITHOUT_PHYSICAL.equals(diff.getReason())) {
                found = true;
            }
        }
        assertTrue(found, "占用无实物必须登记");
    }

    @Test
    @DisplayName("缺计量单位的行跳过并说明缺哪个字段")
    void planSkipsRowWithoutUnit() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "", "120"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(1, report.getSkippedItems());
        assertEquals(0, report.getPlannedItems());
        assertTrue(report.getItems().get(0).getReason().contains("base_unit"));
    }

    @Test
    @DisplayName("实物净额非正的行跳过")
    void planSkipsNonPositivePhysical() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("0"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(1, report.getSkippedItems());
        assertTrue(report.getItems().get(0).getReason().contains("非正"));
    }

    @Test
    @DisplayName("同一储位两种单位时跳过，不猜口径")
    void planSkipsUnitConflict() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Arrays.asList(
                physical("120"),
                source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "箱", "5"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(1, report.getSkippedItems());
        assertTrue(report.getItems().get(0).getReason().contains("计量单位"));
    }

    @Test
    @DisplayName("在途段走 TRANSFER_IN 且落在 IN_TRANSIT 桶")
    void inTransitItemsArePostedIntoInTransitBucket() {
        when(mapper.selectInTransitRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_IN_TRANSIT, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "30"))));

        S1BackfillReport report = service.apply("W01");

        assertEquals(1, report.getPostedItems());
        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService).post(captor.capture());
        assertEquals("TRANSFER_IN", captor.getValue().getOp().name());
        assertEquals("IN_TRANSIT", captor.getValue().getKey().getStorageBucket());
    }

    @Test
    @DisplayName("幂等键按 BACKFILL:<段>:<键> 生成")
    void bizKeyFollowsContract() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Arrays.asList(
                physical("120"),
                source(S1BackfillSourceRow.CLASS_ALLOCATED, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "-10"))));
        when(mapper.selectInTransitRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_IN_TRANSIT, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "B1", "2025-12-01", "支", "30"))));

        S1BackfillReport report = service.plan("W01");

        List<String> keys = new ArrayList<>();
        for (S1BackfillReport.Item item : report.getItems()) {
            keys.add(item.getBizIdemKey());
        }
        assertTrue(keys.contains("BACKFILL:ON_HAND:KW-A-01|BIN-A01|1250|123456789|B1|2025-12-01"), keys.toString());
        assertTrue(keys.contains("BACKFILL:ALLOCATED:KW-A-01|BIN-A01|1250|123456789|B1|2025-12-01"), keys.toString());
        assertTrue(keys.contains("BACKFILL:IN_TRANSIT:KW-A-01|BIN-A01|1250|123456789|B1|2025-12-01"), keys.toString());
    }

    @Test
    @DisplayName("幂等键超长时改用摘要，避免被列长度截断后撞键")
    void bizKeyIsHashedWhenTooLong() {
        StringBuilder longGoods = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            longGoods.append("GOODS");
        }
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_PHYSICAL, "KW-A-01", "BIN-A01", "1250",
                        longGoods.toString(), "B1", "2025-12-01", "支", "120"))));

        S1BackfillReport report = service.plan("W01");

        String key = report.getItems().get(0).getBizIdemKey();
        assertTrue(key.length() <= 128, "幂等键长度必须落在列宽内：" + key.length());
        assertTrue(key.startsWith("BACKFILL:ON_HAND:"), key);
    }

    @Test
    @DisplayName("干净的数据集状态是 OK")
    void planStatusIsOkWhenNothingWrong() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));
        when(mapper.selectViewRows()).thenReturn(new ArrayList<>(Collections.singletonList(
                source(S1BackfillSourceRow.CLASS_VIEW, "KW-A-01", "BIN-A01", "1250",
                        "123456789", "", "2025-12-01", "支", "120"))));

        S1BackfillReport report = service.plan("W01");

        assertEquals(0, report.getDiffs().size(), "净额对得上就没有差异：" + report.getDiffs().size());
        assertEquals(0, report.getSkippedItems());
        assertEquals(1, report.getPlannedItems());
        assertEquals(S1BackfillReport.STATUS_OK, report.getStatus());
    }

    @Test
    @DisplayName("入账命令带齐键、单位与数量")
    void commandCarriesKeyUnitAndQty() {
        when(mapper.selectSourceRows()).thenReturn(new ArrayList<>(Collections.singletonList(physical("120"))));

        service.apply("W01");

        ArgumentCaptor<S1LedgerCommand> captor = ArgumentCaptor.forClass(S1LedgerCommand.class);
        verify(ledgerService).post(captor.capture());
        S1LedgerCommand command = captor.getValue();
        assertNotNull(command.getKey());
        assertEquals("W01", command.getKey().getWarehouseCode());
        assertEquals("KW-A-01", command.getKey().getLocationCode());
        assertEquals("BIN-A01", command.getKey().getPalletId());
        assertEquals("1250", command.getKey().getCusCode());
        assertEquals("123456789", command.getKey().getGoodsId());
        assertEquals("B1", command.getKey().getGoodsBatch());
        assertEquals("2025-12-01", command.getKey().getProData());
        assertEquals("支", command.getBaseUnit());
        assertEquals(new BigDecimal("120"), command.getQty());
        assertEquals("caiwu001", command.getOperatorId());
    }
}
