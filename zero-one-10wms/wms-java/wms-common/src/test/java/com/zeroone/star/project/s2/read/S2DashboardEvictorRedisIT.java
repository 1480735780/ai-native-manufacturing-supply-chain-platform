package com.zeroone.star.project.s2.read;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * F-119 真实 Redis 端到端：验证 {@link S2DashboardCacheEvictor} 在真库上确实删对了键。
 *
 * <p>与 {@code S2DashboardCacheEvictorTest} 的分工：那个用例用录制模板验「调了 delete」，
 * 这个用例连真 Redis 验「键真的没了、别的键没被误删」。单元用例无法发现
 * 「键名拼接错一位」「前缀常量与运行期实际写入不一致」这类问题，只有真键才暴露。</p>
 *
 * <p>连接参数用系统属性覆盖，默认指向 dev 环境：
 * {@code -Ds2.redis.host=192.168.89.128 -Ds2.redis.port=6379 [-Ds2.redis.password=xxx]}。
 * Redis 不可达时整个类 {@code assumeTrue} 跳过，不制造假绿。</p>
 *
 * <p>注意：本用例会删除 {@code DASHBOARD:} 前缀下由 {@link S2DashboardReadPort#evictionKeys()}
 * 声明的 8 个键——它们都是可重建的缓存，删掉后首页下一次请求会重新查库。</p>
 */
class S2DashboardEvictorRedisIT {

    private static final String HOST = System.getProperty("s2.redis.host", "192.168.89.128");
    private static final int PORT = Integer.getInteger("s2.redis.port", 6379);
    private static final String PASSWORD = System.getProperty("s2.redis.password", "");
    private static final String PREFIX = "DASHBOARD:";

    /** 不在登记表里、但带同样前缀的键：用来证明失效器不是按前缀通配删。 */
    private static final String CONTROL_KEY = PREFIX + "s2-it-control-not-registered";
    private static final String FOREIGN_KEY = "OTHER:s2-it-foreign";

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;
    private static S2DashboardCacheEvictor evictor;

    @BeforeAll
    static void setUpClass() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(HOST, PORT);
        if (StringUtils.hasText(PASSWORD)) {
            configuration.setPassword(PASSWORD);
        }
        factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();

        assumeTrue(canConnect(), "Redis 不可达 " + HOST + ":" + PORT + "，跳过真实 Redis 用例");

        evictor = new S2DashboardCacheEvictor(template);
    }

    @AfterAll
    static void tearDownClass() {
        if (factory != null) {
            factory.destroy();
            factory = null;
        }
    }

    @AfterEach
    void cleanUp() {
        if (template != null) {
            Collection<String> keys = new ArrayList<>(S2DashboardReadPort.evictionKeys());
            keys.add(CONTROL_KEY);
            keys.add(FOREIGN_KEY);
            template.delete(keys);
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static boolean canConnect() {
        try {
            factory.getConnection().ping();
            return true;
        } catch (RuntimeException e) {
            System.out.println("[IT] Redis ping 失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
            return false;
        }
    }

    private void seedAllRegisteredKeys() {
        for (String key : S2DashboardReadPort.evictionKeys()) {
            template.opsForValue().set(key, "1");
        }
    }

    @Test
    void everyRegisteredKeyIsEvicted() {
        seedAllRegisteredKeys();
        List<String> keys = new ArrayList<>(S2DashboardReadPort.evictionKeys());
        assertEquals(8, keys.size(), "登记表应声明 8 个需要失效的缓存键");

        List<String> before = keys.stream().filter(k -> template.hasKey(k)).collect(Collectors.toList());
        assertEquals(8, before.size(), "前置：8 个键都应已写入真 Redis");

        int removed = evictor.evictNow();
        assertEquals(8, removed, "evictNow 应返回实际删除的键数");

        keys.forEach(k -> assertFalse(Boolean.TRUE.equals(template.hasKey(k)), "键应已删除：" + k));
    }

    @Test
    void unregisteredKeysSurvive() {
        seedAllRegisteredKeys();
        template.opsForValue().set(CONTROL_KEY, "control");
        template.opsForValue().set(FOREIGN_KEY, "foreign");

        evictor.evictNow();

        assertTrue(Boolean.TRUE.equals(template.hasKey(CONTROL_KEY)),
                "同前缀但未登记的键不得被删——说明失效器是按白名单删，不是按前缀通配");
        assertTrue(Boolean.TRUE.equals(template.hasKey(FOREIGN_KEY)), "无关键不得被删");
    }

    @Test
    void secondEvictReturnsZero() {
        seedAllRegisteredKeys();
        assertEquals(8, evictor.evictNow());
        assertEquals(0, evictor.evictNow(), "键已不存在时再次失效应返回 0，而不是计数虚报");
    }

    @Test
    void evictionWaitsForCommitInsideSynchronization() {
        TransactionSynchronizationManager.initSynchronization();
        seedAllRegisteredKeys();

        evictor.evictAfterCommit();
        assertTrue(Boolean.TRUE.equals(template.hasKey(S2DashboardReadPort.evictionKeys().iterator().next())),
                "未提交前不得删除缓存，否则业务回滚会留下空缓存被重新预热成旧值");

        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        TransactionSynchronizationManager.clearSynchronization();

        S2DashboardReadPort.evictionKeys()
                .forEach(k -> assertFalse(Boolean.TRUE.equals(template.hasKey(k)), "提交后应删除：" + k));
    }

    @Test
    void registeredKeysAreDistinctDashboardKeys() {
        List<String> keys = S2DashboardReadPort.evictionKeys();
        assertEquals(keys.size(), keys.stream().distinct().count(), "登记表内不得重复");
        assertEquals(8, keys.size());
        keys.forEach(k -> assertTrue(k.startsWith(PREFIX), "缓存键应带 DASHBOARD: 前缀：" + k));
        assertFalse(keys.contains(S2DashboardReadPort.ONE_DAY_COST.redisKey()),
                "费用键由 00:01 定时任务维护，不在写口失效范围");
    }
}
