package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * <p>证明不同 {@code s1.notice.sender.mode} 下容器里到底注册了哪个 {@link S1NoticeSender}。</p>
 *
 * <p>为什么值得单开一个测试：发信实现的选择靠条件注解完成，而条件注解写在
 * {@code @Component} 上时判定时机与"有没有别的人先注册"有关，读注解推不出结论。
 * 建用例时实测到：{@code @ConditionalOnMissingBean} 在两种模式下<b>都不注册</b>空实现，
 * 默认配置下容器里没有任何 {@link S1NoticeSender}，worker 注入必然失败——已改为
 * {@code @ConditionalOnProperty(mode=noop, matchIfMissing=true)}，由下面用例钉住。</p>
 */
class S1NoticeSenderWiringTest {

    @Test
    @DisplayName("mode=http：只注册 HTTP 实现")
    void httpModeRegistersOnlyHttpSender() {
        try (AnnotationConfigApplicationContext context = context("http", true)) {
            String[] names = context.getBeanNamesForType(S1NoticeSender.class);

            assertEquals(1, names.length, "同一时刻只该有一个发信实现");
            assertSame(S1HttpNoticeSender.class, context.getBean(S1NoticeSender.class).getClass());
        }
    }

    @Test
    @DisplayName("mode=noop：注册空实现，且它只报 UNKNOWN 不谎报已发")
    void noopModeRegistersNoopSender() {
        try (AnnotationConfigApplicationContext context = context("noop", true)) {
            String[] names = context.getBeanNamesForType(S1NoticeSender.class);

            assertEquals(1, names.length);
            S1NoticeSender sender = context.getBean(S1NoticeSender.class);
            assertSame(S1NoopNoticeSender.class, sender.getClass());

            S1NoticeSendResult result = sender.send(new S1NoticeMessage("O1", "EX1", "C001", "SMS",
                    "TPL", "{}", "DEDUPE", "O1:f1", 1L));
            assertEquals(S1NoticeSendResult.Outcome.UNKNOWN, result.getOutcome());
            assertTrue(result.getDetail().startsWith("NO_CHANNEL_CONFIGURED"));
        }
    }

    @Test
    @DisplayName("mode 未配置：仍然有发信实现（matchIfMissing），否则默认配置下 worker 起不来")
    void missingModeStillRegistersNoop() {
        try (AnnotationConfigApplicationContext context = context(null, true)) {
            assertEquals(1, context.getBeanNamesForType(S1NoticeSender.class).length);
            assertSame(S1NoopNoticeSender.class, context.getBean(S1NoticeSender.class).getClass());
        }
    }

    @Test
    @DisplayName("mode 写成不认识的值：一个都不注册")
    void unknownModeRegistersNoSender() {
        try (AnnotationConfigApplicationContext context = context("sms", false)) {
            assertEquals(0, context.getBeanNamesForType(S1NoticeSender.class).length);
        }
    }

    @Test
    @DisplayName("mode 写错且 worker 开着：启动期就失败，不会静默地什么都不发")
    void unknownModeWithWorkerFailsFast() {
        assertThrows(BeansException.class, () -> {
            try (AnnotationConfigApplicationContext ignored = context("sms", true)) {
                // refresh 已经在 context(...) 里抛异常
            }
        });
    }

    @Test
    @DisplayName("worker 能装配起来：实现互斥后不会出现注入歧义")
    void workerResolvesWithSender() {
        try (AnnotationConfigApplicationContext context = context("noop", true)) {
            S1OutboxWorker worker = context.getBean(S1OutboxWorker.class);

            assertTrue(worker.getOwner().startsWith("s1-outbox-"), "owner 前缀应来自默认配置");
        }
    }

    /**
     * @param mode 为 null 表示完全不配置该键
     */
    private static AnnotationConfigApplicationContext context(String mode, boolean workerEnabled) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        Map<String, Object> props = new HashMap<>();
        if (mode != null) {
            props.put("s1.notice.sender.mode", mode);
        }
        props.put("s1.notice.sender.base-url", "http://127.0.0.1:8082");
        if (workerEnabled) {
            props.put("s1.notice.worker.enabled", "true");
        }
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
        context.register(S1OutboxProperties.class, S1NoticeSenderProperties.class,
                S1NoopNoticeSender.class, S1HttpNoticeSender.class, S1OutboxWorker.class,
                WiringConfig.class);
        context.refresh();
        return context;
    }

    /** 提供协作者，避免真的发请求或连库。 */
    static class WiringConfig {

        @Bean
        public ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        public S1MessageClient s1MessageClient() {
            return envelope -> new S1MessageClient.Receipt(envelope.getProviderReqId(), "BIZ-LOCAL");
        }

        @Bean
        public S1OutboxService s1OutboxService(S1OutboxMapper mapper, S1OutboxProperties properties) {
            return new S1OutboxService(mapper, properties);
        }

        @Bean
        public S1OutboxMapper s1OutboxMapper() {
            return (S1OutboxMapper) java.lang.reflect.Proxy.newProxyInstance(
                    S1OutboxMapper.class.getClassLoader(),
                    new Class<?>[]{S1OutboxMapper.class},
                    (proxy, method, args) -> "claimBatch".equals(method.getName())
                            ? Collections.emptyList() : null);
        }
    }
}
