package com.zeroone.star.project.s1.ledger;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：余额行上可以被记账改动的五个计数量
 * </p>
 *
 * <p>
 * 守恒口径（D3，0 容忍）：{@code physical_qty} 是实物量，
 * 其余四个是"占用量"，四者之和**任何时刻**都不得超过实物量：
 * {@code reserved_high_qty + reserved_mid_qty + locked_temp_qty + allocated_outbound_qty <= physical_qty}。
 * 这里不做任何自动抹平——差额只能靠对账发现并追加 {@code RECONCILE_FIX} 流水。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public enum S1LedgerCounter {

    /** 实物量。 */
    PHYSICAL("physical_qty"),

    /** 高门槛渠道预留。 */
    RESERVED_HIGH("reserved_high_qty"),

    /** 中门槛渠道预留。 */
    RESERVED_MID("reserved_mid_qty"),

    /** 低可信/灰区/TTL 临时锁定。 */
    LOCKED_TEMP("locked_temp_qty"),

    /** 已生成待下架任务的占用量。 */
    ALLOCATED("allocated_outbound_qty");

    private final String column;

    S1LedgerCounter(String column) {
        this.column = column;
    }

    public String getColumn() {
        return column;
    }

    public BigDecimal read(S1LotBalanceRow row) {
        switch (this) {
            case RESERVED_HIGH:
                return row.getReservedHighQty();
            case RESERVED_MID:
                return row.getReservedMidQty();
            case LOCKED_TEMP:
                return row.getLockedTempQty();
            case ALLOCATED:
                return row.getAllocatedOutboundQty();
            case PHYSICAL:
            default:
                return row.getPhysicalQty();
        }
    }
}
