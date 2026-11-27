package com.zeroone.star.project.s1.authorize;

import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 硬鉴权切面契约测试
 * </p>
 *
 * <p>
 * 这个切面是 M0 阶段 {@code POST /outbound/s1/ops-start} 唯一的真实访问控制
 * （网关当前处于 audit-authorization=true 的观察模式，未登记路径与角色不匹配
 * 都只写审计日志就放行）。因此这里必须把「无登录态拒绝、服务令牌默认拒绝、
 * 角色不足拒绝、角色命中放行」四种结局钉死。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1HardAuthorizeAspectTest {

    private S1HardAuthorizeAspect aspect;

    private UserHolder userHolder;

    private SecuredController controller;

    @BeforeEach
    void setUp() {
        aspect = new S1HardAuthorizeAspect();
        userHolder = mock(UserHolder.class);
        controller = new SecuredController();
        ReflectionTestUtils.setField(aspect, "userHolder", userHolder);
    }

    @Test
    @DisplayName("切面序必须在事务之外：@Order(HIGHEST_PRECEDENCE + 10)")
    void aspectOrderIsStrictlyOuterOfTransactional() {
        Order order = S1HardAuthorizeAspect.class.getAnnotation(Order.class);
        assertNotNull(order, "切面必须显式声明 @Order，否则与 @Transactional 的包裹顺序不确定");
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 10, order.value());
        assertTrue(order.value() < Ordered.LOWEST_PRECEDENCE,
                "必须严格小于 Spring @Transactional 的 LOWEST_PRECEDENCE");
    }

    @Test
    @DisplayName("拿不到登录用户时返回 401，且不执行业务方法")
    void rejectsWhenNoUserContext() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(null);
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(401, error.getStatus());
        assertFalse(stub.isProceedCalled(), "鉴权失败绝不能进入业务方法");
    }

    @Test
    @DisplayName("解析登录用户抛异常时同样返回 401")
    void rejectsWhenUserResolutionThrows() throws Throwable {
        when(userHolder.getCurrentUser()).thenThrow(new IllegalStateException("token 过期"));
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(401, error.getStatus());
        assertFalse(stub.isProceedCalled());
    }

    @Test
    @DisplayName("服务令牌默认被人类端点拒绝（403）")
    void rejectsServiceTokenByDefault() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("agent_s1_auto", "agent_auto_exec"));
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(403, error.getStatus());
        assertFalse(stub.isProceedCalled());
    }

    @Test
    @DisplayName("显式 allowServiceToken=true 时服务令牌放行")
    void allowsServiceTokenWhenDeclared() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("agent_s1_auto", "agent_auto_exec"));
        Stub stub = new Stub(SecuredController.class.getMethod("serviceAllowed"));

        assertEquals("ok", aspect.around(stub.joinPoint));
        assertTrue(stub.isProceedCalled());
    }

    @Test
    @DisplayName("allowServiceToken=true 不豁免人类的角色校验")
    void serviceAllowedEndpointStillChecksHumanRoles() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("lisi", "cw"));
        Stub stub = new Stub(SecuredController.class.getMethod("serviceAllowed"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(403, error.getStatus());
        assertFalse(stub.isProceedCalled());
    }

    @Test
    @DisplayName("角色命中任一即放行（「或」语义）")
    void allowsWhenAnyRequiredRoleMatches() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("zhangsan", "cw", "ckjl"));
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        assertEquals("ok", aspect.around(stub.joinPoint));
        assertTrue(stub.isProceedCalled());
    }

    @Test
    @DisplayName("角色全不命中时返回 403")
    void rejectsWhenNoRoleMatches() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("lisi", "cw"));
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(403, error.getStatus());
        assertFalse(stub.isProceedCalled());
    }

    @Test
    @DisplayName("空角色集合表示只要求登录态，任意登录用户放行")
    void allowsAnyLoggedInUserWhenRolesEmpty() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(user("wangwu", "cw"));
        Stub stub = new Stub(SecuredController.class.getMethod("openToAnyUser"));

        assertEquals("ok", aspect.around(stub.joinPoint));
        assertTrue(stub.isProceedCalled());
    }

    @Test
    @DisplayName("空角色集合不等于免登录：没有用户上下文仍是 401")
    void emptyRolesStillRequireLogin() throws Throwable {
        when(userHolder.getCurrentUser()).thenReturn(null);
        Stub stub = new Stub(SecuredController.class.getMethod("openToAnyUser"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> aspect.around(stub.joinPoint));
        assertEquals(401, error.getStatus());
    }

    @Test
    @DisplayName("用户 roles 为 null 时按空角色处理，不抛 NPE")
    void toleratesNullRoles() throws Throwable {
        UserDTO dto = UserDTO.builder().id("1").username("nobody").isEnabled((byte) 1).build();
        when(userHolder.getCurrentUser()).thenReturn(dto);
        Stub stub = new Stub(SecuredController.class.getMethod("secured"));

        assertThrows(S1AuthorizationException.class, () -> aspect.around(stub.joinPoint));
        assertFalse(stub.isProceedCalled());
    }

    private UserDTO user(String username, String... roles) {
        return UserDTO.builder()
                .id("1")
                .username(username)
                .realname(username)
                .isEnabled((byte) 1)
                .roles(Arrays.asList(roles))
                .build();
    }

    /**
     * 被保护的目标类：覆盖「角色列表 / 空角色 / 允许服务令牌」三种声明。
     */
    static class SecuredController {

        @S1HardAuthorize(roles = {"cg", "ckjl"}, desc = "测试用受保护端点")
        public String secured() {
            return "ok";
        }

        @S1HardAuthorize(roles = {})
        public String openToAnyUser() {
            return "ok";
        }

        @S1HardAuthorize(roles = {"cg"}, allowServiceToken = true)
        public String serviceAllowed() {
            return "ok";
        }
    }

    /**
     * ProceedingJoinPoint 桩：只实现切面真正用到的三个方法。
     */
    private class Stub {

        private final ProceedingJoinPoint joinPoint;

        private final Method method;

        private boolean proceedCalled;

        Stub(Method method) {
            this.method = method;
            MethodSignature signature = mock(MethodSignature.class);
            when(signature.getMethod()).thenReturn(method);
            when(signature.getDeclaringType()).thenReturn(SecuredController.class);
            this.joinPoint = mock(ProceedingJoinPoint.class);
            when(joinPoint.getSignature()).thenReturn(signature);
            when(joinPoint.getTarget()).thenReturn(controller);
            when(joinPoint.toShortString()).thenReturn("SecuredController." + method.getName() + "()");
            try {
                when(joinPoint.proceed()).thenAnswer(invocation -> {
                    proceedCalled = true;
                    return this.method.invoke(controller);
                });
            } catch (Throwable t) {
                throw new IllegalStateException("无法为 proceed() 打桩", t);
            }
        }

        boolean isProceedCalled() {
            return proceedCalled;
        }
    }
}
