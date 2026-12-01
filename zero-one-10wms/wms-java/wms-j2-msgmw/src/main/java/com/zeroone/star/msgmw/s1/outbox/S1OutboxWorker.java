package com.zeroone.star.msgmw.s1.outbox;

import java.net.InetAddress;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * <p>Outbox 后台 worker：扫过期租约 → 抢占一批 → 事务外发信 → 带 token 写回。</p>
 *
 * <p><b>默认不启用</b>（{@code s1.notice.worker.enabled=false}，与 M3 未放行一致）。
 * 开启前请确认：通知通道真实可用（否则每条都会被转 MANUAL_CHECK）、租约秒数大于单次发信超时。</p>
 */
@Component
@ConditionalOnProperty(prefix = "s1.notice.worker", name = "enabled", havingValue = "true")
public class S1OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(S1OutboxWorker.class);

    private final S1OutboxService outboxService;

    private final S1NoticeSender noticeSender;

    private final S1OutboxProperties properties;

    /** 本实例的租约所有者标识：重启后换新值等于宣告旧租约作废，正是我们要的语义。 */
    private final String owner;

    public S1OutboxWorker(S1OutboxService outboxService,
                          S1NoticeSender noticeSender,
                          S1OutboxProperties properties) {
        this.outboxService = outboxService;
        this.noticeSender = noticeSender;
        this.properties = properties;
        this.owner = buildOwner(properties.getOwnerPrefix());
    }

    public String getOwner() {
        return owner;
    }

    @Scheduled(fixedDelayString = "${s1.notice.worker.interval-ms:5000}")
    public void tick() {
        try {
            int handled = runOnce();
            if (handled > 0) {
                log.info("S1 outbox 本轮处理 {} 条（owner={}）", handled, owner);
            }
        } catch (RuntimeException ex) {
            // worker 绝不能因单轮异常整体退出，否则后续行再没人管。
            log.error("S1 outbox 本轮异常，下一轮继续：owner=" + owner, ex);
        }
    }

    /**
     * 执行一轮。返回本轮实际抢占并发出的行数（测试直接调用本方法，不依赖调度器）。
     */
    public int runOnce() {
        outboxService.sweepExpiredLeases();
        List<S1OutboxEntry> batch = outboxService.claimBatch(owner, properties.getBatchSize(),
                properties.getLeaseSeconds());
        int sent = 0;
        for (S1OutboxEntry row : batch) {
            S1NoticeSendResult result = deliver(row);
            try {
                outboxService.complete(row, result);
                sent++;
            } catch (RuntimeException ex) {
                // 写回失败不影响其它行；这一行的租约到期后会被 sweep 转 MANUAL_CHECK。
                log.error("S1 outbox 写回失败：outboxId=" + row.getOutboxId() + "，token=" + row.tokenValue(), ex);
            }
        }
        return sent;
    }

    private S1NoticeSendResult deliver(S1OutboxEntry row) {
        try {
            S1NoticeSendResult result = noticeSender.send(S1NoticeMessage.from(row));
            if (result == null) {
                return S1NoticeSendResult.unknown("发信端口返回 null，无法判定是否送达");
            }
            return result;
        } catch (RuntimeException ex) {
            // 发信实现抛异常时无法区分"没发出"与"发出后断开"，按最保守处理。
            return S1NoticeSendResult.unknown("发信异常：" + ex.getClass().getSimpleName() + "：" + ex.getMessage());
        }
    }

    private static String buildOwner(String prefix) {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            host = "unknown-host";
        }
        String salt = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return (prefix == null || prefix.isEmpty() ? "s1-outbox" : prefix) + "-" + host + "-" + salt;
    }
}
