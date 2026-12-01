package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.transaction.PlatformTransactionManager;

import com.zeroone.star.msgmw.MsgmwApplication;
import com.zeroone.star.project.components.jwt.JwtComponent;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;

/**
 * <p>证明 j2 的 S1 硬鉴权是<b>真的拦住</b>，而不是"注解在、切面不在"的错觉。</p>
 *
 * <p>背景：{@code @S1HardAuthorize} 只是注解，真正的门槛是
 * {@link com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect}。j2 的
 * {@link MsgmwApplication} 之前没把 {@code com.zeroone.star.project.s1.authorize}
 * 扫进容器，于是 Outbox 两个写端点上即便写了注解也不会生效。本测试做三件事：</p>
 * <ol>
 *   <li>用最小上下文（只扫 authorize 包 + 手工注册 Controller）验证<b>没有登录态就 401、
 *       角色不在声明集合就 403、角色命中才真正调到 service</b>；</li>
 *   <li>确认只读端点 {@code detail} 不受硬鉴权约束（它靠类级 {@code @ResourcePermission}）；</li>
 *   <li>直接断言启动类扫了 authorize 包 —— 防止有人"顺手"把它删掉后所有注解静默失效。</li>
 * </ol>
 */
public class S1OutboxAuthorizationWiringTest {

    private AnnotationConfigApplicationContext context;
    private UserHolder userHolder;
    private S1OutboxService outboxService;
    private S1OutboxController controller;

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = false)
    @ComponentScan("com.zeroone.star.project.s1.authorize")
    static class WiringConfig {

        /**
         * {@link UserHolder} 自身带 {@code @Resource JwtComponent}，容器的
         * CommonAnnotationBeanPostProcessor 会连 mock 的字段一起注入；缺这个 bean 时
         * 上下文根本起不来。测试里 {@code getCurrentUser()} 被整体 stub，jwt 不会真被用到。
         */
        @Bean
        public JwtComponent jwtComponent() {
            return mock(JwtComponent.class);
        }

        @Bean
        public UserHolder userHolder() {
            return mock(UserHolder.class);
        }

        @Bean
        public DataSource dataSource() {
            return mock(DataSource.class);
        }

        @Bean
        public PlatformTransactionManager transactionManager() {
            return mock(PlatformTransactionManager.class);
        }

        @Bean
        public S1OutboxService s1OutboxService() {
            return mock(S1OutboxService.class);
        }

        @Bean
        public S1OutboxController s1OutboxController() {
            return new S1OutboxController();
        }
    }

    @BeforeEach
    public void setUp() {
        context = new AnnotationConfigApplicationContext(WiringConfig.class);
        userHolder = context.getBean(UserHolder.class);
        outboxService = context.getBean(S1OutboxService.class);
        controller = context.getBean(S1OutboxController.class);
    }

    @AfterEach
    public void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    /** 造一个能通过 UserHolder 的用户。 */
    private static UserDTO user(String username, String... roles) {
        return UserDTO.builder()
                .id("U-" + username)
                .username(username)
                .roles(Arrays.asList(roles))
                .build();
    }

    @Test
    @DisplayName("没有登录态时 401，且根本不会碰到 service")
    public void noLoginIsRejectedBeforeServiceIsTouched() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(null);

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.cancel("OBX-1"));

        assertEquals(401, error.getStatus(), "没登录必须是 401，不是 403");
        assertTrue(error.getMessage().contains("登录态"), "错误信息要让人知道是登录问题：" + error.getMessage());
        verify(outboxService, never()).cancel(anyString());
    }

    @Test
    @DisplayName("角色不在声明集合里时 403，且不会碰到 service")
    public void roleOutsideTheDeclaredSetIsRejected() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(user("guest", "guest"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.cancel("OBX-1"));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("s1_sup"), "错误信息要列出允许角色：" + error.getMessage());
        verify(outboxService, never()).cancel(anyString());
    }

    @Test
    @DisplayName("声明集合里的角色能真正调到 service")
    public void declaredRoleReachesTheService() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(user("ops1", "s1_sup"));
        when(outboxService.cancel("OBX-1")).thenReturn(entry("OBX-1", "CANCELLED"));

        assertNotNull(controller.cancel("OBX-1"));

        verify(outboxService, times(1)).cancel("OBX-1");
    }

    @Test
    @DisplayName("人工裁决端点同样受硬鉴权保护")
    public void resolveManualIsGuardedToo() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(user("guest", "guest"));

        S1ResolveManualRequest body = new S1ResolveManualRequest();
        body.setAction("RETRY_ONCE");
        body.setManualEvidence("operator=ops1");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.resolveManual("OBX-2", body));

        assertEquals(403, error.getStatus());
        verify(outboxService, never()).resolveManual(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("人工裁决：角色命中后 operatorId 等参数原样透传")
    public void resolveManualPassesArgumentsThrough() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(user("cs1", "s1_cs"));
        when(outboxService.resolveManual("OBX-2", "ABANDON", "operator=cs1", "cs1"))
                .thenReturn(entry("OBX-2", "DEAD"));

        S1ResolveManualRequest body = new S1ResolveManualRequest();
        body.setAction("ABANDON");
        body.setManualEvidence("operator=cs1");
        body.setOperatorId("cs1");

        assertNotNull(controller.resolveManual("OBX-2", body));

        verify(outboxService, times(1)).resolveManual("OBX-2", "ABANDON", "operator=cs1", "cs1");
    }

    @Test
    @DisplayName("只读的 detail 不受硬鉴权约束：没有用户也照样查到 service")
    public void readOnlyDetailIsNotGated() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(null);
        when(outboxService.detail("OBX-3")).thenReturn(entry("OBX-3", "SENT"));

        assertNotNull(controller.detail("OBX-3"));

        verify(outboxService, times(1)).detail("OBX-3");
    }

    @Test
    @DisplayName("启动类必须扫到 authorize 包，否则上面所有用例的保护在生产里都会消失")
    public void applicationScansTheAuthorizePackage() {
        List<String> packages = Arrays.asList(
                MsgmwApplication.class.getAnnotation(ComponentScan.class).basePackages());

        assertTrue(packages.contains("com.zeroone.star.project.s1.authorize"),
                "MsgmwApplication 的 @ComponentScan 丢了 s1.authorize，@S1HardAuthorize 会静默失效：" + packages);
        assertTrue(packages.contains("com.zeroone.star.msgmw"), "原有扫描范围不能被删：" + packages);
    }

    @Test
    @DisplayName("注解声明与端点一一对应：两个写端点有、只读端点没有")
    public void annotationsMatchTheContract() throws Exception {
        S1HardAuthorize cancel = S1OutboxController.class
                .getMethod("cancel", String.class)
                .getAnnotation(S1HardAuthorize.class);
        S1HardAuthorize resolve = S1OutboxController.class
                .getMethod("resolveManual", String.class, S1ResolveManualRequest.class)
                .getAnnotation(S1HardAuthorize.class);
        S1HardAuthorize detail = S1OutboxController.class
                .getMethod("detail", String.class)
                .getAnnotation(S1HardAuthorize.class);

        assertNotNull(cancel, "cancel 必须有 @S1HardAuthorize");
        assertNotNull(resolve, "resolveManual 必须有 @S1HardAuthorize");
        assertEquals(null, detail, "detail 是只读端点，不该被硬鉴权拦住");

        assertEquals(Arrays.asList("s1_sup", "s1_cs"), Arrays.asList(cancel.roles()));
        assertEquals(Arrays.asList("s1_sup", "s1_cs"), Arrays.asList(resolve.roles()));
    }

    private static S1OutboxEntry entry(String id, String status) {
        S1OutboxEntry row = new S1OutboxEntry();
        row.setOutboxId(id);
        row.setStatus(status);
        row.setFencingToken(1L);
        return row;
    }
}
