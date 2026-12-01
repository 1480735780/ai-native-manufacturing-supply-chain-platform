package com.zeroone.star.stockln.s1.reconcile;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * <p>
 * 描述：开启本模块的定时调度能力
 * </p>
 *
 * <p>
 * <b>为什么单独开一个配置类</b>：{@code wms-common} 的 {@code TaskConfig} 虽然带
 * {@code @EnableScheduling}，但它在 {@code com.zeroone.star.project.config.task} 包下，
 * 而本模块的组件扫描只覆盖 {@code com.zeroone.star.project.s1}，那份配置扫不到。
 * 与其把调度能力全局打开（会影响所有模块的 {@code @Scheduled} 行为），不如在本模块内
 * 显式声明——本模块目前只有 {@link S1ReconcileScheduler} 一个定时任务。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Configuration
@EnableScheduling
public class S1ReconcileScheduleConfig {
}
