package com.zeroone.star.msgmw.s1.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * <p>Outbox worker 与租约参数。<b>默认 enabled=false</b>：M3 未放行前不许自动发信。</p>
 *
 * <p>{@code jitterRatio} 默认 0.1，对应设计文档「±10% 抖动」。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "s1.notice.worker")
public class S1OutboxProperties {

    /** 是否启用后台 worker。生产放行前保持 false。 */
    private boolean enabled = false;

    /** 轮询间隔（毫秒）。 */
    private long intervalMs = 5000L;

    /** 每批抢占行数。 */
    private int batchSize = 20;

    /** 租约秒数：超过这个时间仍停在 SENDING 的行视为"无人负责"。 */
    private int leaseSeconds = 60;

    /** 最大尝试次数（含首次）。达到即 DEAD。 */
    private int maxAttempts = S1OutboxRetryPolicy.DEFAULT_MAX_ATTEMPTS;

    /** 退避抖动比例 0~1。 */
    private double jitterRatio = 0.1d;

    /** worker 的租约持有者标识前缀（实际值再拼实例名/主机名）。 */
    private String ownerPrefix = "s1-outbox";
}
