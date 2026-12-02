package com.zeroone.star.project.s1.ledger;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：一次账本记账请求（业务侧 -> 账本服务的唯一入口）
 * </p>
 *
 * <p>
 * 一次记账 = 操作类型 + 主键 + 数量 + 计量单位 + 幂等键。
 * 所有字段都由调用方（j6 上架、j7 分波次/出库、对账、TTL）显式给出，
 * 账本**不反查业务表**——反查会把两个事务的锁顺序搅在一起，
 * 也违反"账本只记账、不做业务判断"的分层约定。
 * </p>
 *
 * <p>
 * {@code bizIdemKey} 是跨事务幂等的唯一凭据：同一个业务动作重试时必须**完全相同**
 * （例如 {@code UP:<wm_to_up_goods.id>}、{@code ALLOC:<wm_om_qm_i.id>}）。
 * 唯一键冲突意味着"这笔已经记过了"，service 会返回重放结果而不是二次记账。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1LedgerCommand {

    private final S1LedgerOp op;
    private final S1LotKey key;
    /**
     * 同桶移库的目标库位主键，仅 {@link S1LedgerOp#LOCATION_MOVE} 使用；
     * 其它操作必须为 {@code null}（自杀式换库位最容易在这里混进来）。
     */
    private final S1LotKey targetKey;
    private final BigDecimal qty;
    private final String baseUnit;
    private final String channelCode;
    private final S1LedgerCounter counter;
    private final String executionId;
    private final String orderId;
    private final String operatorId;
    private final String bizIdemKey;

    private S1LedgerCommand(Builder builder) {
        this.op = builder.op;
        this.key = builder.key;
        this.targetKey = builder.targetKey;
        this.qty = builder.qty;
        this.baseUnit = builder.baseUnit;
        this.channelCode = builder.channelCode;
        this.counter = builder.counter;
        this.executionId = builder.executionId;
        this.orderId = builder.orderId;
        this.operatorId = builder.operatorId;
        this.bizIdemKey = builder.bizIdemKey;
    }

    public static Builder builder() {
        return new Builder();
    }

    public S1LedgerOp getOp() {
        return op;
    }

    public S1LotKey getKey() {
        return key;
    }

    /** 同桶移库的目标库位主键；非移库命令为 {@code null}。 */
    public S1LotKey getTargetKey() {
        return targetKey;
    }

    public BigDecimal getQty() {
        return qty;
    }

    public String getBaseUnit() {
        return baseUnit;
    }

    public String getChannelCode() {
        return channelCode;
    }

    public S1LedgerCounter getCounter() {
        return counter;
    }

    public String getExecutionId() {
        return executionId;
    }

    public String getOrderId() {
        return orderId;
    }

    public String getOperatorId() {
        return operatorId;
    }

    public String getBizIdemKey() {
        return bizIdemKey;
    }

    @Override
    public String toString() {
        return "S1LedgerCommand{op=" + op + ", key=" + key + ", qty=" + qty
                + ", unit=" + baseUnit + ", channel=" + channelCode
                + ", counter=" + counter + ", bizIdemKey=" + bizIdemKey + '}';
    }

    /**
     * 构造器：{@code op/key/qty/baseUnit/bizIdemKey} 必填，其余按操作类型选填。
     */
    public static final class Builder {

        private S1LedgerOp op;
        private S1LotKey key;
        private S1LotKey targetKey;
        private BigDecimal qty;
        private String baseUnit;
        private String channelCode;
        private S1LedgerCounter counter;
        private String executionId;
        private String orderId;
        private String operatorId;
        private String bizIdemKey;

        public Builder op(S1LedgerOp value) {
            this.op = value;
            return this;
        }

        public Builder key(S1LotKey value) {
            this.key = value;
            return this;
        }

        /** 同桶移库的目标库位；只有 {@link S1LedgerOp#LOCATION_MOVE} 需要。 */
        public Builder targetKey(S1LotKey value) {
            this.targetKey = value;
            return this;
        }

        public Builder qty(BigDecimal value) {
            this.qty = value;
            return this;
        }

        public Builder qty(String value) {
            this.qty = value == null ? null : new BigDecimal(value);
            return this;
        }

        public Builder baseUnit(String value) {
            this.baseUnit = value;
            return this;
        }

        public Builder channelCode(String value) {
            this.channelCode = value;
            return this;
        }

        public Builder counter(S1LedgerCounter value) {
            this.counter = value;
            return this;
        }

        public Builder executionId(String value) {
            this.executionId = value;
            return this;
        }

        public Builder orderId(String value) {
            this.orderId = value;
            return this;
        }

        public Builder operatorId(String value) {
            this.operatorId = value;
            return this;
        }

        public Builder bizIdemKey(String value) {
            this.bizIdemKey = value;
            return this;
        }

        public S1LedgerCommand build() {
            if (op == null) {
                throw new IllegalArgumentException("op 必填");
            }
            if (key == null) {
                throw new IllegalArgumentException("key 必填");
            }
            if (qty == null) {
                throw new IllegalArgumentException("qty 必填");
            }
            if (baseUnit == null || baseUnit.trim().isEmpty()) {
                throw new IllegalArgumentException("baseUnit 必填（账本所有数量必须带单位）");
            }
            if (bizIdemKey == null || bizIdemKey.trim().isEmpty()) {
                throw new IllegalArgumentException("bizIdemKey 必填（账本靠它做跨事务幂等）");
            }
            return new S1LedgerCommand(this);
        }
    }
}
