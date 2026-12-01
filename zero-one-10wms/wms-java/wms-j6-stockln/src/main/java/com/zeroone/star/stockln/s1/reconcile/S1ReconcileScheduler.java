package com.zeroone.star.stockln.s1.reconcile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 小时级对账作业的定时触发
 * </p>
 *
 * <p>
 * 作业默认<b>不跑</b>（{@code s1.reconcile.enabled=false}）。原因很直接：
 * 对账会冻结余额行、让账本停止写入，在真实库上先跑影子模式、确认差异清单可读之后
 * 才允许打开定时开关。手工触发入口见 {@link S1ReconcileController}。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1ReconcileScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(S1ReconcileScheduler.class);

    @Resource
    private S1ReconcileService reconcileService;

    @Resource
    private S1ReconcileProperties reconcileProperties;

    /**
     * 每小时第 5 分钟跑一次（避开整点的对账高峰）。
     */
    @Scheduled(cron = "${s1.reconcile.cron:0 5 * * * ?}")
    public void runHourly() {
        if (!reconcileProperties.isEnabled()) {
            return;
        }
        String warehouse = reconcileProperties.getWarehouse();
        S1ReconcileReport report = reconcileService.run(warehouse, false);
        LOG.info("[S1-对账] 仓={} 状态={} 数量漂移={} 在途漂移={} 守恒违规={} 修复单={} 摘要={}",
                report.getWarehouseCode(), report.getStatus(), report.getDriftCount(),
                report.getInTransitDriftCount(), report.getConservationViolationCount(),
                report.getRepairOrderCount(), report.getSummary());
    }
}
