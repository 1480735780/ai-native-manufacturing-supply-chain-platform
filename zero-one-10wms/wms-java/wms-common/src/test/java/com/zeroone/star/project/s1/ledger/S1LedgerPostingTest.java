package com.zeroone.star.project.s1.ledger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：账本记账纯函数的口径测试
 * </p>
 *
 * <p>
 * 这里只验证"旧行 + 命令 -> 新行"的推导与拦截，不碰 Spring、不碰数据库。
 * 每条用例对应一条冻结会签口径（D3 数量 0 容忍、I-5 高门槛禁 UNKNOWN、
 * 在途桶只记物理量），改口径必须先改这些用例。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1LedgerPostingTest {

    @Test
    @DisplayName("首次上架：空余额行按 8 列主键建出、实物量从 0 加到 10.000")
    void putawayOnAbsentRowCreatesIt() {
        S1LotBalanceRow row = S1LedgerPosting.apply(null, command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "10", "个"));

        assertEquals("WH01", row.getWarehouseCode());
        assertEquals("ON_HAND", row.getStorageBucket());
        assertEquals("A-01-01", row.getLocationCode());
        assertEquals("C001", row.getCusCode());
        assertEquals("G001", row.getGoodsId());
        assertEquals("个", row.getBaseUnit());
        assertQty("10", row.getPhysicalQty());
        assertQty("0", row.getReservedHighQty());
        assertQty("0", row.getReservedMidQty());
        assertQty("0", row.getLockedTempQty());
        assertQty("0", row.getAllocatedOutboundQty());
        assertEquals(S1LotBalanceRow.DEFAULT_VERSION, row.getVersion());
        assertEquals(S1LotBalanceRow.DEFAULT_LOT_TRUST_LEVEL, row.getLotTrustLevel(),
                "建行必须给非空可信度档，否则真库会报 Column 'lot_trust_level' cannot be null");
        assertEquals(S1LotBalanceRow.DEFAULT_RECONCILE_STATUS, row.getReconcileStatus());
    }

    @Test
    @DisplayName("连续上架：实物量累加，幂等键不同即两笔不同的账")
    void putawayAccumulates() {
        S1LotBalanceRow first = S1LedgerPosting.apply(null, command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "10", "个"));
        S1LotBalanceRow second = S1LedgerPosting.apply(first, command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "5", "个"));

        assertQty("15", second.getPhysicalQty());
        assertQty("10", first.getPhysicalQty());
    }

    @Test
    @DisplayName("分波次生成待下架任务：只增占用量，不动实物量")
    void allocateOnlyTouchesAllocated() {
        S1LotBalanceRow base = withPhysical(onHand("A-01-01"), "10");
        S1LotBalanceRow row = S1LedgerPosting.apply(base, command(S1LedgerOp.ALLOCATE, onHand("A-01-01"), "4", "个"));

        assertQty("10", row.getPhysicalQty());
        assertQty("4", row.getAllocatedOutboundQty());
    }

    @Test
    @DisplayName("取消待下架任务：占用量归零，但不会归成负数")
    void releaseCannotGoNegative() {
        S1LotBalanceRow allocated = withAllocated(onHand("A-01-01"), "10", "3");

        S1LotBalanceRow ok = S1LedgerPosting.apply(allocated, command(S1LedgerOp.RELEASE, onHand("A-01-01"), "3", "个"));
        assertQty("0", ok.getAllocatedOutboundQty());

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(allocated, command(S1LedgerOp.RELEASE, onHand("A-01-01"), "4", "个")));
        assertTrue(ex.getMessage().contains("allocated_outbound_qty 不能为负"), ex.getMessage());
    }

    @Test
    @DisplayName("下架出库：在库侧实物量与占用量同时减，双边记账的另一半落到在途桶")
    void transferOutConsumesBothPhysicalAndAllocation() {
        S1LotBalanceRow base = withAllocated(onHand("A-01-01"), "10", "4");
        S1LotBalanceRow out = S1LedgerPosting.apply(base, command(S1LedgerOp.TRANSFER_OUT, onHand("A-01-01"), "4", "个"));

        assertQty("6", out.getPhysicalQty());
        assertQty("0", out.getAllocatedOutboundQty());

        S1LotBalanceRow transit = S1LedgerPosting.apply(null, command(S1LedgerOp.TRANSFER_IN, inTransit("D001"), "4", "个"));
        assertQty("4", transit.getPhysicalQty());
        assertEquals("IN_TRANSIT", transit.getStorageBucket());
    }

    @Test
    @DisplayName("出库确认扣减：在途桶实物量减少")
    void deductReducesInTransit() {
        S1LotBalanceRow transit = withPhysical(inTransit("D001"), "6");
        S1LotBalanceRow row = S1LedgerPosting.apply(transit, command(S1LedgerOp.DEDUCT, inTransit("D001"), "6", "个"));

        assertQty("0", row.getPhysicalQty());
    }

    @Test
    @DisplayName("在途桶不允许承载任何预留/占用")
    void inTransitRejectsAllocation() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(null, command(S1LedgerOp.ALLOCATE, inTransit("D001"), "1", "个")));
        assertTrue(ex.getMessage().contains("只能记在 ON_HAND"), ex.getMessage());
    }

    @Test
    @DisplayName("下架扣减类操作不允许记在在库桶")
    void deductOnlyAllowedInTransit() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.DEDUCT, onHand("A-01-01"), "1", "个")));
        assertTrue(ex.getMessage().contains("只能记在 IN_TRANSIT"), ex.getMessage());
    }

    @Test
    @DisplayName("高门槛预留：渠道为 UNKNOWN 直接拒绝（不变量 I-5），真实渠道正常入账")
    void highGateRejectsUnknownChannel() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.RESERVE_HIGH, onHand("A-01-01"), "3", "个", S1LedgerPosting.CHANNEL_UNKNOWN)));
        assertTrue(ex.getMessage().contains("I-5"), ex.getMessage());

        S1LotBalanceRow row = S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                command(S1LedgerOp.RESERVE_HIGH, onHand("A-01-01"), "3", "个", "JD"));
        assertQty("3", row.getReservedHighQty());
        assertQty("0", row.getReservedMidQty());
    }

    @Test
    @DisplayName("中门槛预留：缺渠道拒绝")
    void midGateRequiresChannel() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.RESERVE_MID, onHand("A-01-01"), "3", "个")));
        assertTrue(ex.getMessage().contains("channel_code"), ex.getMessage());
    }

    @Test
    @DisplayName("预留释放：必须用 counter 指明高门槛还是中门槛")
    void reserveReleaseNeedsCounter() {
        S1LotBalanceRow base = withHighGate(onHand("A-01-01"), "10", "5");

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(base,
                        S1LedgerCommand.builder().op(S1LedgerOp.RESERVE_RELEASE).key(onHand("A-01-01"))
                                .qty("2").baseUnit("个").channelCode("JD").bizIdemKey("REL-1").build()));
        assertTrue(ex.getMessage().contains("counter"), ex.getMessage());

        S1LotBalanceRow row = S1LedgerPosting.apply(base,
                S1LedgerCommand.builder().op(S1LedgerOp.RESERVE_RELEASE).key(onHand("A-01-01"))
                        .qty("2").baseUnit("个").channelCode("JD").counter(S1LedgerCounter.RESERVED_HIGH)
                        .bizIdemKey("REL-1").build());
        assertQty("3", row.getReservedHighQty());
    }

    @Test
    @DisplayName("占用守恒：占用量合计超过实物量即拒绝，不自动抹平（D3 0 容忍）")
    void occupiedCannotExceedPhysical() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "5"),
                        command(S1LedgerOp.ALLOCATE, onHand("A-01-01"), "6", "个")));
        assertTrue(ex.getMessage().contains("占用量超过实物量"), ex.getMessage());
    }

    @Test
    @DisplayName("数量精度：最多 3 位小数，多一位就拒绝而不是四舍五入")
    void quantityScaleIsStrict() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(null, command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "1.2345", "个")));
        assertTrue(ex.getMessage().contains("3 位小数"), ex.getMessage());
    }

    @Test
    @DisplayName("计量单位：与余额行不一致即拒绝（不同单位是两笔不同的账）")
    void baseUnitMustMatch() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "1", "箱")));
        assertTrue(ex.getMessage().contains("计量单位不一致"), ex.getMessage());
    }

    @Test
    @DisplayName("主键一致性：余额行与命令不是同一 8 列组合即拒绝")
    void keyMismatchRejected() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.PUTAWAY, onHand("B-02-02"), "1", "个")));
        assertTrue(ex.getMessage().contains("主键与命令主键不一致"), ex.getMessage());
    }

    @Test
    @DisplayName("非正数：普通操作数量必须大于 0")
    void nonPositiveQuantityRejected() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(null, command(S1LedgerOp.PUTAWAY, onHand("A-01-01"), "0", "个")));
        assertTrue(ex.getMessage().contains("数量必须大于 0"), ex.getMessage());
    }

    @Test
    @DisplayName("对账修正：允许带符号的差异量，通过追加流水修正而不是改历史")
    void reconcileFixAllowsSignedDelta() {
        S1LotBalanceRow base = withPhysical(onHand("A-01-01"), "10");

        S1LotBalanceRow row = S1LedgerPosting.apply(base, S1LedgerCommand.builder()
                .op(S1LedgerOp.RECONCILE_FIX).key(onHand("A-01-01"))
                .qty("-2").baseUnit("个").counter(S1LedgerCounter.PHYSICAL)
                .bizIdemKey("FIX-1").build());

        assertQty("8", row.getPhysicalQty());
        assertQty("10", base.getPhysicalQty());
    }

    @Test
    @DisplayName("临时锁定与解锁：仅动 locked_temp，不影响实物量")
    void lockAndUnlock() {
        S1LotBalanceRow base = withPhysical(onHand("A-01-01"), "10");
        S1LotBalanceRow locked = S1LedgerPosting.apply(base, command(S1LedgerOp.LOCK, onHand("A-01-01"), "3", "个"));
        S1LotBalanceRow unlocked = S1LedgerPosting.apply(locked, command(S1LedgerOp.UNLOCK, onHand("A-01-01"), "3", "个"));

        assertQty("3", locked.getLockedTempQty());
        assertQty("0", unlocked.getLockedTempQty());
        assertQty("10", unlocked.getPhysicalQty());
    }

    // ------------------------------------------------------------------
    // 构造辅助
    // ------------------------------------------------------------------

    private static S1LotKey onHand(String locationCode) {
        return S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(locationCode)
                .palletId("P001")
                .cusCode("C001")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .proData("")
                .build();
    }

    private static S1LotKey inTransit(String orderId) {
        return S1LotKey.builder()
                .warehouseCode("WH01")
                .storageBucket(S1LedgerPosting.BUCKET_IN_TRANSIT)
                .locationCode("")
                .palletId("")
                .cusCode("C001")
                .goodsId("G001")
                .goodsBatch("B20261201")
                .proData(orderId)
                .build();
    }

    private static S1LedgerCommand command(S1LedgerOp op, S1LotKey key, String qty, String unit) {
        return command(op, key, qty, unit, null);
    }

    private static S1LedgerCommand command(S1LedgerOp op, S1LotKey key, String qty, String unit, String channel) {
        return S1LedgerCommand.builder()
                .op(op)
                .key(key)
                .qty(qty)
                .baseUnit(unit)
                .channelCode(channel)
                .executionId("exec-1")
                .orderId("D001")
                .operatorId("tester")
                .bizIdemKey(op.name() + '-' + key.getStorageBucket() + '-' + key.getLocationCode() + '-' + qty)
                .build();
    }

    @Test
    @DisplayName("同桶移库：源库位实物减少，占用不受影响")
    void locationMoveOutReducesPhysicalOnly() {
        S1LotBalanceRow row = S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                command(S1LedgerOp.LOCATION_MOVE_OUT, onHand("A-01-01"), "4", "个"));

        assertQty("6", row.getPhysicalQty());
        assertQty("0", row.getAllocatedOutboundQty());
        assertQty("0", row.getReservedHighQty());
    }

    @Test
    @DisplayName("同桶移库：目标库位实物增加")
    void locationMoveInAddsPhysical() {
        S1LotBalanceRow row = S1LedgerPosting.apply(withPhysical(onHand("B-02-02"), "1"),
                command(S1LedgerOp.LOCATION_MOVE_IN, onHand("B-02-02"), "4", "个"));

        assertQty("5", row.getPhysicalQty());
    }

    @Test
    @DisplayName("同桶移库：源行带占用时拒绝，避免占用悬在旧库位")
    void locationMoveOutRejectsOccupiedSource() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withAllocated(onHand("A-01-01"), "10", "3"),
                        command(S1LedgerOp.LOCATION_MOVE_OUT, onHand("A-01-01"), "4", "个")));

        assertTrue(ex.getMessage().contains("同桶移库"), ex.getMessage());
    }

    @Test
    @DisplayName("同桶移库：复合 op 不允许当单行记账算")
    void locationMoveCompositeRejectedInPosting() {
        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> S1LedgerPosting.apply(withPhysical(onHand("A-01-01"), "10"),
                        command(S1LedgerOp.LOCATION_MOVE, onHand("A-01-01"), "4", "个")));

        assertTrue(ex.getMessage().contains("复合操作"), ex.getMessage());
    }

    private static S1LotBalanceRow withPhysical(S1LotKey key, String physical) {
        S1LotBalanceRow row = S1LotBalanceRow.zeroOf(key, "个");
        row.setPhysicalQty(new BigDecimal(physical));
        return row;
    }

    private static S1LotBalanceRow withAllocated(S1LotKey key, String physical, String allocated) {
        S1LotBalanceRow row = withPhysical(key, physical);
        row.setAllocatedOutboundQty(new BigDecimal(allocated));
        return row;
    }

    private static S1LotBalanceRow withHighGate(S1LotKey key, String physical, String high) {
        S1LotBalanceRow row = withPhysical(key, physical);
        row.setReservedHighQty(new BigDecimal(high));
        return row;
    }

    private static void assertQty(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + (actual == null ? "null" : actual.toPlainString()));
    }
}
