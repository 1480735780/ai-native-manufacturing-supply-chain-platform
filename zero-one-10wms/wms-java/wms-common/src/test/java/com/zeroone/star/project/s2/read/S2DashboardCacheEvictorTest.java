package com.zeroone.star.project.s2.read;

import com.zeroone.star.project.constant.j1.dashboard.GoodsRedisKeyConstant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：首页读口缓存失效器的行为测试。三个必须锁住的语义：
 * 事务内只在提交后失效、删键失败不影响业务、只删上架域那 8 个键。
 * </p>
 *
 * @author S2-M0a
 */
class S2DashboardCacheEvictorTest {

    @Test
    @DisplayName("无事务时立即删除 8 个上架域读口键，不动费用键")
    void evictsImmediatelyWithoutTransaction() {
        RecordingTemplate template = new RecordingTemplate();
        S2DashboardCacheEvictor evictor = new S2DashboardCacheEvictor(template);

        int deleted = evictor.evictNow();

        assertEquals(8, deleted);
        assertEquals(8, template.deleted.size());
        assertTrue(template.deleted.contains(GoodsRedisKeyConstant.GOODS_AWAITING_UP));
        assertTrue(template.deleted.contains(GoodsRedisKeyConstant.TOTAL_GOODS_UP));
        assertFalse(template.deleted.contains(GoodsRedisKeyConstant.ONE_DAY_TOTAL_COST));
    }

    @Test
    @DisplayName("事务活跃时注册 afterCommit，提交前一个键都不删")
    void defersEvictionUntilAfterCommit() {
        RecordingTemplate template = new RecordingTemplate();
        S2DashboardCacheEvictor evictor = new S2DashboardCacheEvictor(template);

        TransactionSynchronizationManager.initSynchronization();
        try {
            TransactionSynchronizationManager.setActualTransactionActive(true);

            evictor.evictAfterCommit();
            assertTrue(template.deleted.isEmpty(), "提交前不应删除任何键");

            for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
                synchronization.afterCommit();
            }
            assertEquals(8, template.deleted.size(), "提交后应删除 8 个键");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("单个键删除失败只跳过该键，不抛异常也不中断后续删除")
    void toleratesDeleteFailure() {
        RecordingTemplate template = new RecordingTemplate();
        template.failingKey = GoodsRedisKeyConstant.TOTAL_GOODS_UP;
        S2DashboardCacheEvictor evictor = new S2DashboardCacheEvictor(template);

        int deleted = evictor.evictNow();

        assertEquals(7, deleted);
        assertEquals(7, template.deleted.size());
        assertFalse(template.deleted.contains(GoodsRedisKeyConstant.TOTAL_GOODS_UP));
        assertTrue(template.deleted.contains(GoodsRedisKeyConstant.GOODS_AWAITING_UP));
    }

    @Test
    @DisplayName("没有 Redis 模板时静默跳过，返回 0")
    void skipsWhenTemplateMissing() {
        S2DashboardCacheEvictor evictor = new S2DashboardCacheEvictor((StringRedisTemplate) null);

        assertEquals(0, evictor.evictNow());
    }

    @Test
    @DisplayName("Redis 故障抛出 RuntimeException 时也不向上冒泡")
    void neverPropagatesRedisFailure() {
        StringRedisTemplate broken = new StringRedisTemplate() {
            @Override
            public Boolean delete(String key) {
                throw new IllegalStateException("redis down");
            }
        };
        S2DashboardCacheEvictor evictor = new S2DashboardCacheEvictor(broken);

        assertEquals(0, evictor.evictNow());
    }

    /** 记录删除了哪些键；可指定一个必失败的键。 */
    private static class RecordingTemplate extends StringRedisTemplate {

        private final List<String> deleted = new ArrayList<>();
        private String failingKey;

        @Override
        public Boolean delete(String key) {
            if (key != null && key.equals(failingKey)) {
                throw new IllegalStateException("redis down on " + key);
            }
            deleted.add(key);
            return Boolean.TRUE;
        }
    }
}
