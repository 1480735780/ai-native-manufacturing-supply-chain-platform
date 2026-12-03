package com.zeroone.star.project.s2.read;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * <p>
 * 描述：首页读口缓存失效器。上架 / 下架写口成功后调用，删除
 * {@link S2DashboardReadPort#evictionKeys()} 登记的 Redis 键，让下一次读请求回源，
 * 而不是等到次日 00:01 的定时任务才刷新。
 * </p>
 *
 * <p>
 * 三条设计约束：
 * </p>
 * <ol>
 *   <li><b>必须在提交后失效</b>：写口本身在事务里，若在事务内删缓存，并发读会立刻
 *       回源读到未提交的旧数据并把旧值重新写回缓存，反而更脏。因此提供
 *       {@link #evictAfterCommit()}，事务活跃时注册 {@code afterCommit} 回调。</li>
 *   <li><b>尽力而为，不制造新失败</b>：缓存失效失败只会让数字短暂偏旧，绝不能把
 *       已经成功的上架事务回滚。所以每个键单独 try/catch，失败只记 warn。</li>
 *   <li><b>模板可缺省</b>：{@code StringRedisTemplate} 由 Spring Boot 自动装配，
 *       单测与无 Redis 的部署环境下可能不存在，取不到时直接跳过。</li>
 * </ol>
 *
 * @author S2-M0a
 */
@Component
public class S2DashboardCacheEvictor implements DashboardCacheEvictor {

    private static final Logger log = LoggerFactory.getLogger(S2DashboardCacheEvictor.class);

    private final ObjectProvider<StringRedisTemplate> templateProvider;
    private final StringRedisTemplate directTemplate;

    /** 运行期构造器：模板延迟到调用时再取，避免与自动装配顺序耦合。 */
    @Autowired
    public S2DashboardCacheEvictor(ObjectProvider<StringRedisTemplate> templateProvider) {
        this.templateProvider = templateProvider;
        this.directTemplate = null;
    }

    /** 测试构造器：直接给定模板，避免为 ObjectProvider 写假实现。 */
    S2DashboardCacheEvictor(StringRedisTemplate template) {
        this.templateProvider = null;
        this.directTemplate = template;
    }

    /**
     * 在当前事务提交后失效首页读口缓存；没有活跃事务时立即失效。
     */
    public void evictAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
                @Override
                public void afterCommit() {
                    evictNow();
                }
            });
            return;
        }
        evictNow();
    }

    /**
     * 立即删除登记的读口缓存键。
     *
     * @return 实际删除成功的键数量；模板不可用或全部删除失败时为 0
     */
    public int evictNow() {
        StringRedisTemplate template = resolveTemplate();
        if (template == null) {
            log.debug("未装配 StringRedisTemplate，跳过首页读口缓存失效");
            return 0;
        }
        List<String> keys = S2DashboardReadPort.evictionKeys();
        int deleted = 0;
        for (String key : keys) {
            try {
                Boolean removed = template.delete(key);
                if (Boolean.TRUE.equals(removed)) {
                    deleted++;
                }
            } catch (RuntimeException e) {
                // 缓存不可用不应影响已成功的业务写，只记录后继续删下一个键
                log.warn("首页读口缓存失效失败，key=" + key + "，原因：" + e);
            }
        }
        log.debug("首页读口缓存失效完成，成功 " + deleted + "/" + keys.size());
        return deleted;
    }

    private StringRedisTemplate resolveTemplate() {
        if (directTemplate != null) {
            return directTemplate;
        }
        return templateProvider == null ? null : templateProvider.getIfAvailable();
    }
}
