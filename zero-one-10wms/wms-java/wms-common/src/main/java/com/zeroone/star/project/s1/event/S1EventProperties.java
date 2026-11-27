package com.zeroone.star.project.s1.event;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * <p>
 * 描述：S1 事件流水开关与默认值
 * </p>
 *
 * <p>
 * 设计文档给出的回滚预案是「置 {@code s1.event.enabled=false} 秒停写流水」，
 * 因此这里的开关必须能在不改代码、不重启事务逻辑的前提下立刻生效：
 * 关闭后 {@link S1OpsStateEventWriter#append} 直接返回 false，
 * 既不查库也不写库，主业务完全不受影响（事务修复与已采样本保留）。
 * </p>
 *
 * <p>
 * 配置方式（任选其一）：
 * </p>
 * <ul>
 *     <li>{@code application.yaml} 中写 {@code s1.event.enabled: false}</li>
 *     <li>环境变量 {@code S1_EVENT_ENABLED=false}</li>
 *     <li>启动参数 {@code --s1.event.enabled=false}</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
@ConfigurationProperties(prefix = "s1.event")
public class S1EventProperties {

    /**
     * 事件流水总开关。false 时全链路不写 {@code wm_ops_state_event}。
     */
    private boolean enabled = true;

    /**
     * 事件写失败时是否降级放行主业务。
     * <p>true：仅回滚 SAVEPOINT 并记错误日志与降级计数，主事务继续提交；
     * false：异常上抛，主事务整体回滚。</p>
     * <p>注意：该开关只覆盖「连接存活时的事件写异常」。若回滚 SAVEPOINT 时
     * 底层连接已断开，主事务必然随断连整体回滚，此处不会伪造成功。</p>
     */
    private boolean failOpen = true;

    /**
     * 默认仓库编码。多仓场景由调用方显式传入，此处只作为兜底。
     */
    private String warehouse = "W01";

    /**
     * 默认班次，取不到排班信息时使用。
     */
    private String defaultShift = S1EventType.Shift.DAY;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isFailOpen() {
        return failOpen;
    }

    public void setFailOpen(boolean failOpen) {
        this.failOpen = failOpen;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }

    public String getDefaultShift() {
        return defaultShift;
    }

    public void setDefaultShift(String defaultShift) {
        this.defaultShift = defaultShift;
    }
}
