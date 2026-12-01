package com.zeroone.star.stockln.s1.reconcile;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * <p>
 * 描述：S1 三方对账的配置
 * </p>
 *
 * <p>
 * <b>默认关闭</b>：{@code s1.reconcile.enabled=false}。
 * 对账会冻结余额行、让账本停止写入，属于会影响生产的动作，
 * 必须显式打开才能跑小时级作业（与账本总开关 {@code s1.ledger.enabled} 同一条纪律）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
@ConfigurationProperties(prefix = "s1.reconcile")
public class S1ReconcileProperties {

    /**
     * 是否开启小时级对账作业。默认关闭。
     */
    private boolean enabled = false;

    /**
     * 对账的仓编码，与账本总开关的默认仓一致。
     */
    private String warehouse = "W01";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }
}
