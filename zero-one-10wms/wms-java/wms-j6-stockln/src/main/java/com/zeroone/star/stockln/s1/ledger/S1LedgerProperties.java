package com.zeroone.star.stockln.s1.ledger;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * <p>
 * 描述：M2 权威库存账本的开关与并发参数
 * </p>
 *
 * <p>
 * 冻结会签（2026-11-30，D1~D6 + Q1~Q5）给出的放行条件是「逐片合入 + 默认关闭」：
 * 账本代码可以随代码库合入，但 {@code s1.ledger.enabled} 默认必须为 <b>false</b>——
 * 此时 {@link S1LedgerService#post} 直接抛 {@link S1LedgerDisabledException}，
 * 既不查库也不写库，主业务流程完全不受影响。
 * </p>
 *
 * <p>
 * 注意：这里和 {@code S1EventProperties}（{@code s1.event.enabled} 默认 true）刻意相反。
 * 事件流水是「写了才有据可查」的旁路记录，账本却是**权威余额**，
 * 一旦在未完成三方对账基线的情况下开写，就会把真实库存口径带偏；
 * 因此默认值取保守的一侧，只能由运维显式打开。
 * </p>
 *
 * <p>配置方式（任选其一）：</p>
 * <ul>
 *     <li>{@code application.yaml} 中写 {@code s1.ledger.enabled: true}</li>
 *     <li>环境变量 {@code S1_LEDGER_ENABLED=true}</li>
 *     <li>启动参数 {@code --s1.ledger.enabled=true}</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
@ConfigurationProperties(prefix = "s1.ledger")
public class S1LedgerProperties {

    /**
     * 账本总开关。false 时全链路不写 {@code s1_stock_lot_balance} / {@code s1_stock_reservation_ledger}。
     * <p>默认 false 是冻结会签的硬条件，不要在代码里改成 true。</p>
     */
    private boolean enabled = false;

    /**
     * 乐观锁冲突（version 被他人推进）时的最大重试次数。
     * <p>重试发生在同一事务内重新 {@code SELECT ... FOR UPDATE}，
     * 只解决「读到旧版本」这一种并发，不掩盖真正的余额不足。</p>
     */
    private int maxOptimisticRetries = 3;

    /**
     * 流水里的操作人兜底值。系统作业（对账、TTL）没带 operator 时使用。
     */
    private String defaultOperator = "system";

    /**
     * 单仓部署下的默认仓库编码，作为余额主键 8 列里的 {@code warehouse_code}。
     *
     * <p>取值与 {@code s1.event.warehouse} 保持同值（当前 S1 侧按单仓 "W01" 落地）；
     * 多仓接入时必须改为从单据上取真实仓库，不能再吃这个默认值。</p>
     */
    private String warehouse = "W01";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxOptimisticRetries() {
        return maxOptimisticRetries;
    }

    public void setMaxOptimisticRetries(int maxOptimisticRetries) {
        this.maxOptimisticRetries = maxOptimisticRetries;
    }

    public String getDefaultOperator() {
        return defaultOperator;
    }

    public void setDefaultOperator(String defaultOperator) {
        this.defaultOperator = defaultOperator;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }
}
