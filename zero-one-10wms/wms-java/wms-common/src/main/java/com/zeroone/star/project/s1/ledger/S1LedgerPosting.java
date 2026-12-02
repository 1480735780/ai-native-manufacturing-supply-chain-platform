package com.zeroone.star.project.s1.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * <p>
 * 描述：账本记账纯函数——把一条 {@link S1LedgerCommand} 应用到余额行上
 * </p>
 *
 * <p>
 * 这个类**不碰数据库、不碰 Spring**，只做"旧行 + 命令 -> 新行"的确定性推导。
 * 所有口径检查都集中在这里，因此单测可以直接喂构造数据，不需要起容器：
 * </p>
 * <ol>
 *     <li><b>精度</b>：数量最多 3 位小数（对应 {@code DECIMAL(14,3)}），多一位就拒绝，
 *     不做四舍五入——账本上的"差不多"最终都会变成对不上的差额。</li>
 *     <li><b>单位</b>：命令里的 {@code baseUnit} 必须与余额行的 {@code base_unit} 一致；
 *     单位不同就是两笔不同的账，必须换行记，不能相加。</li>
 *     <li><b>桶</b>：{@code IN_TRANSIT}（在途）只允许物理量增减，
 *     不允许任何预留/锁定/占用（在途货不是可分配库存）；
 *     反之 {@code TRANSFER_IN}/{@code TRANSFER_REVERT}/{@code DEDUCT} 只允许记在在途桶。</li>
 *     <li><b>渠道</b>：高门槛预留的渠道不得为空且不得为 {@code UNKNOWN}（不变量 I-5）；
 *     中门槛预留的渠道不得为空。</li>
 *     <li><b>非负</b>：五个计数量任何一项都不许被减成负数。</li>
 *     <li><b>守恒</b>：{@code reserved_high + reserved_mid + locked_temp + allocated_outbound <= physical}，
 *     超出即拒绝（D3，0 容忍；不允许自动抹平）。</li>
 * </ol>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1LedgerPosting {

    /** 在库桶：可上架、可分配、可预留、可锁定。 */
    public static final String BUCKET_ON_HAND = "ON_HAND";

    /** 在途桶：只记物理量（下架未回单）。 */
    public static final String BUCKET_IN_TRANSIT = "IN_TRANSIT";

    /** 渠道缺失的占位值。高门槛预留禁止使用。 */
    public static final String CHANNEL_UNKNOWN = "UNKNOWN";

    private static final int QTY_SCALE = 3;

    private S1LedgerPosting() {
    }

    /**
     * 推导记账后的余额行。入参 {@code current} 为 {@code null} 表示该 8 列组合还没有余额行。
     *
     * @param current 已加锁读到的当前行（可为 null）
     * @param cmd     记账命令
     * @return 新的余额行（新对象，未写入 version 自增；自增由 service 负责）
     * @throws S1LedgerViolationException 任一账本口径被破坏
     */
    public static S1LotBalanceRow apply(S1LotBalanceRow current, S1LedgerCommand cmd) {
        if (cmd == null) {
            throw new S1LedgerViolationException("记账命令不能为空");
        }
        S1LedgerOp op = cmd.getOp();
        S1LotKey key = cmd.getKey();
        if (op == null || key == null) {
            throw new S1LedgerViolationException("记账命令缺少 op 或主键");
        }
        BigDecimal qty = normalizeQty(cmd.getQty());
        if (op != S1LedgerOp.RECONCILE_FIX && qty.signum() <= 0) {
            throw new S1LedgerViolationException("数量必须大于 0：" + cmd);
        }

        String bucket = key.getStorageBucket();
        S1LotBalanceRow working;
        if (current == null) {
            working = S1LotBalanceRow.zeroOf(key, cmd.getBaseUnit());
        } else {
            working = current.copy();
            assertSameKey(current, key);
            if (!cmd.getBaseUnit().equals(current.getBaseUnit())) {
                throw new S1LedgerViolationException("计量单位不一致：命令 " + cmd.getBaseUnit()
                        + " / 余额行 " + current.getBaseUnit() + "，主键 " + key.toHumanKey());
            }
        }
        checkBucket(op, bucket);
        checkChannel(op, cmd.getChannelCode());

        BigDecimal physical = nz(working.getPhysicalQty());
        BigDecimal high = nz(working.getReservedHighQty());
        BigDecimal mid = nz(working.getReservedMidQty());
        BigDecimal locked = nz(working.getLockedTempQty());
        BigDecimal allocated = nz(working.getAllocatedOutboundQty());

        switch (op) {
            case PUTAWAY:
                physical = physical.add(qty);
                break;
            case ALLOCATE:
                allocated = allocated.add(qty);
                break;
            case RELEASE:
                allocated = allocated.subtract(qty);
                break;
            case TRANSFER_OUT:
                // 双边记账的在库侧：实物出库，同时吃掉这笔占用
                physical = physical.subtract(qty);
                allocated = allocated.subtract(qty);
                break;
            case TRANSFER_IN:
                physical = physical.add(qty);
                break;
            case TRANSFER_REVERT:
                physical = physical.subtract(qty);
                break;
            case DEDUCT:
                physical = physical.subtract(qty);
                break;
            case LOCATION_MOVE_OUT:
                // 同桶移库的源库位半笔：只搬"干净"的实物，带占用不许换库位
                assertNoOccupation(high, mid, locked, allocated, key);
                physical = physical.subtract(qty);
                break;
            case LOCATION_MOVE_IN:
                physical = physical.add(qty);
                break;
            case LOCATION_MOVE:
                throw new S1LedgerViolationException("LOCATION_MOVE 是复合操作，必须经 "
                        + "S1LedgerService.post 展开成 OUT/IN 两笔，不能当单行记账算");
            case RESERVE_HIGH:
                high = high.add(qty);
                break;
            case RESERVE_MID:
                mid = mid.add(qty);
                break;
            case RESERVE_RELEASE:
                S1LedgerCounter releaseCounter = requireReleaseCounter(cmd);
                if (releaseCounter == S1LedgerCounter.RESERVED_HIGH) {
                    high = high.subtract(qty);
                } else {
                    mid = mid.subtract(qty);
                }
                break;
            case TTL_LOCK:
            case LOCK:
                locked = locked.add(qty);
                break;
            case TTL_RESTORE:
            case UNLOCK:
                locked = locked.subtract(qty);
                break;
            case RECONCILE_FIX:
                S1LedgerCounter fixCounter = requireFixCounter(cmd);
                switch (fixCounter) {
                    case PHYSICAL:
                        physical = physical.add(qty);
                        break;
                    case RESERVED_HIGH:
                        high = high.add(qty);
                        break;
                    case RESERVED_MID:
                        mid = mid.add(qty);
                        break;
                    case LOCKED_TEMP:
                        locked = locked.add(qty);
                        break;
                    case ALLOCATED:
                    default:
                        allocated = allocated.add(qty);
                        break;
                }
                break;
            default:
                throw new S1LedgerViolationException("未支持的操作类型：" + op);
        }

        checkNonNegative("physical_qty", physical, key);
        checkNonNegative("reserved_high_qty", high, key);
        checkNonNegative("reserved_mid_qty", mid, key);
        checkNonNegative("locked_temp_qty", locked, key);
        checkNonNegative("allocated_outbound_qty", allocated, key);

        if (BUCKET_IN_TRANSIT.equals(bucket)) {
            assertZero("reserved_high_qty", high, key);
            assertZero("reserved_mid_qty", mid, key);
            assertZero("locked_temp_qty", locked, key);
            assertZero("allocated_outbound_qty", allocated, key);
        }

        BigDecimal occupied = high.add(mid).add(locked).add(allocated);
        if (occupied.compareTo(physical) > 0) {
            throw new S1LedgerViolationException("占用量超过实物量：physical=" + physical
                    + " / 占用合计=" + occupied + "（" + high + "+" + mid + "+" + locked + "+" + allocated
                    + "），主键 " + key.toHumanKey());
        }

        working.setPhysicalQty(physical);
        working.setReservedHighQty(high);
        working.setReservedMidQty(mid);
        working.setLockedTempQty(locked);
        working.setAllocatedOutboundQty(allocated);
        return working;
    }

    private static void assertSameKey(S1LotBalanceRow row, S1LotKey key) {
        boolean same = eq(row.getWarehouseCode(), key.getWarehouseCode())
                && eq(row.getStorageBucket(), key.getStorageBucket())
                && eq(row.getLocationCode(), key.getLocationCode())
                && eq(row.getPalletId(), key.getPalletId())
                && eq(row.getCusCode(), key.getCusCode())
                && eq(row.getGoodsId(), key.getGoodsId())
                && eq(row.getGoodsBatch(), key.getGoodsBatch())
                && eq(row.getProData(), key.getProData());
        if (!same) {
            throw new S1LedgerViolationException("余额行主键与命令主键不一致：行 " + row.toKey().toHumanKey()
                    + " / 命令 " + key.toHumanKey());
        }
    }

    private static void checkBucket(S1LedgerOp op, String bucket) {
        if (!BUCKET_ON_HAND.equals(bucket) && !BUCKET_IN_TRANSIT.equals(bucket)) {
            throw new S1LedgerViolationException("未知的 storage_bucket：" + bucket);
        }
        if (op.isOnHandOnly() && !BUCKET_ON_HAND.equals(bucket)) {
            throw new S1LedgerViolationException("操作 " + op + " 只能记在 " + BUCKET_ON_HAND
                    + " 桶，收到 " + bucket);
        }
        if (op.isInTransitOnly() && !BUCKET_IN_TRANSIT.equals(bucket)) {
            throw new S1LedgerViolationException("操作 " + op + " 只能记在 " + BUCKET_IN_TRANSIT
                    + " 桶（下架后、回单前的物理量），收到 " + bucket);
        }
    }

    private static void checkChannel(S1LedgerOp op, String channelCode) {
        if (!op.requiresChannel()) {
            return;
        }
        if (channelCode == null || channelCode.trim().isEmpty()) {
            throw new S1LedgerViolationException(op + " 必须携带 channel_code（高/中门槛预留按渠道归集）");
        }
        if (op == S1LedgerOp.RESERVE_HIGH && CHANNEL_UNKNOWN.equalsIgnoreCase(channelCode.trim())) {
            throw new S1LedgerViolationException("高门槛预留不允许使用 " + CHANNEL_UNKNOWN
                    + " 渠道（不变量 I-5）");
        }
    }

    /**
     * 同桶移库的源行必须"干净"：把带占用的实物换个库位，占用就会悬在旧库位上，
     * 之后无论对账还是分波次都会对不上。要搬有占用的货，先释放占用再移。
     */
    private static void assertNoOccupation(BigDecimal high, BigDecimal mid, BigDecimal locked,
                                           BigDecimal allocated, S1LotKey key) {
        BigDecimal occupied = high.add(mid).add(locked).add(allocated);
        if (occupied.signum() > 0) {
            throw new S1LedgerViolationException("同桶移库只允许搬迁未被占用/预留/锁定的实物：占用合计="
                    + occupied + "（" + high + "+" + mid + "+" + locked + "+" + allocated + "），主键 "
                    + key.toHumanKey());
        }
    }

    private static S1LedgerCounter requireReleaseCounter(S1LedgerCommand cmd) {
        S1LedgerCounter counter = cmd.getCounter();
        if (counter != S1LedgerCounter.RESERVED_HIGH && counter != S1LedgerCounter.RESERVED_MID) {
            throw new S1LedgerViolationException("RESERVE_RELEASE 必须用 counter 指明释放高门槛还是中门槛预留，收到 " + counter);
        }
        return counter;
    }

    private static S1LedgerCounter requireFixCounter(S1LedgerCommand cmd) {
        S1LedgerCounter counter = cmd.getCounter();
        if (counter == null) {
            throw new S1LedgerViolationException("RECONCILE_FIX 必须用 counter 指明修正哪个计数量");
        }
        return counter;
    }

    private static BigDecimal normalizeQty(BigDecimal raw) {
        if (raw == null) {
            throw new S1LedgerViolationException("数量不能为空");
        }
        try {
            return raw.setScale(QTY_SCALE, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException ex) {
            throw new S1LedgerViolationException("数量最多 3 位小数（DECIMAL(14,3)），收到 " + raw.toPlainString());
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(QTY_SCALE) : value;
    }

    private static void checkNonNegative(String column, BigDecimal value, S1LotKey key) {
        if (value.signum() < 0) {
            throw new S1LedgerViolationException(column + " 不能为负：" + value.toPlainString()
                    + "，主键 " + key.toHumanKey());
        }
    }

    private static void assertZero(String column, BigDecimal value, S1LotKey key) {
        if (value.signum() != 0) {
            throw new S1LedgerViolationException(BUCKET_IN_TRANSIT + " 桶不允许 " + column
                    + " 非零（在途货不是可分配库存）：" + value.toPlainString()
                    + "，主键 " + key.toHumanKey());
        }
    }

    private static boolean eq(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }
}
