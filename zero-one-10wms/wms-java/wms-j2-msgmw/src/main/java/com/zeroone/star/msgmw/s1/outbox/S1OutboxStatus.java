package com.zeroone.star.msgmw.s1.outbox;

import java.util.Arrays;
import java.util.List;

/**
 * <p>S1 客户通知 Outbox 的六态。</p>
 *
 * <p>状态机的关键点不是"能发出去"，而是"发不出去时不许装作发过"：</p>
 * <ul>
 *   <li>{@code PENDING} 可以被 {@link #cancel} 打断（影响行数必须为 1，否则 409）；</li>
 *   <li>{@code SENDING} 持有租约与 fencing_token，只有持有当前 token 的 worker 才能回写；</li>
 *   <li>租约过期（已发出去但结果未知）<b>绝不自动重试</b>，一律转 {@link #MANUAL_CHECK}；</li>
 *   <li>{@code DEAD} 与 {@link #SENT} 都是终态，但前者代表"永久失败/放弃了"，不是成功。</li>
 * </ul>
 */
public final class S1OutboxStatus {

    public static final String PENDING = "PENDING";

    public static final String SENDING = "SENDING";

    public static final String SENT = "SENT";

    public static final String CANCELLED = "CANCELLED";

    public static final String MANUAL_CHECK = "MANUAL_CHECK";

    public static final String DEAD = "DEAD";

    private static final List<String> TERMINAL = Arrays.asList(SENT, CANCELLED, DEAD);

    private S1OutboxStatus() {
    }

    public static boolean isTerminal(String status) {
        return status != null && TERMINAL.contains(status);
    }
}
