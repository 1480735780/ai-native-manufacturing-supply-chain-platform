package com.zeroone.star.project.s2.read;

/**
 * 描述：首页读口缓存失效的统一入口。
 *
 * <p>业务写口（上架、下架、待上架维护）只需要「提交后让读口重算」这一个动作，
 * 不应该知道 Redis 模板长什么样。把这条缝抽成接口，有两个实际好处：</p>
 *
 * <ul>
 *   <li><b>依赖可裁剪</b>：j6/j7 的运行期并不依赖 {@code spring-data-redis}，
 *       服务字段若直接写实现类，单元测试连 {@code mock()} 都会因
 *       {@code NoClassDefFoundError: StringRedisTemplate} 失败。接口上没有 Redis 类型，
 *       测试可以纯离线替身。</li>
 *   <li><b>语义单一</b>：方法名里带 {@code AfterCommit}——调用方必须理解「现在还没提交，
 *       提交后才真正删键」，这正是上架/下架事务里最容易写错的地方。</li>
 * </ul>
 *
 * @author S2-M0a
 */
public interface DashboardCacheEvictor {

    /**
     * 在当前事务提交后失效读口缓存；无事务时立即失效。
     *
     * <p>实现必须自己吞掉 Redis 异常：缓存失效失败只让首页数字短暂偏旧，
     * 不能反过来把已经成功的业务写入回滚掉。</p>
     */
    void evictAfterCommit();
}
