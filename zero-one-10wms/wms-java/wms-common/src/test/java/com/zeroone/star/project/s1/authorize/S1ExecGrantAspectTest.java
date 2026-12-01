package com.zeroone.star.project.s1.authorize;

import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S1ExecGrantAspectTest {

    private S1HardAuthorizeAspect aspect;
    private S1ExecGrantVerifier verifier;
    private S1ExecGrantReplayGuard replayGuard;
    private UserHolder userHolder;
    private PlatformTransactionManager transactionManager;
    private TransactionStatus transactionStatus;
    private MockHttpServletRequest request;
    private Scope scope;

    @BeforeEach
    void setUp() throws Exception {
        aspect = new S1HardAuthorizeAspect();
        verifier = mock(S1ExecGrantVerifier.class);
        replayGuard = mock(S1ExecGrantReplayGuard.class);
        transactionManager = mock(PlatformTransactionManager.class);
        transactionStatus = mock(TransactionStatus.class);
        userHolder = mock(UserHolder.class);
        ReflectionTestUtils.setField(aspect, "userHolder", userHolder);
        ReflectionTestUtils.setField(aspect, "execGrantVerifier", verifier);
        ReflectionTestUtils.setField(aspect, "execGrantReplayGuard", replayGuard);
        ReflectionTestUtils.setField(aspect, "transactionManager", transactionManager);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        UserDTO user = UserDTO.builder().id("1").username("manager").roles(Collections.singletonList("gly")).build();
        when(userHolder.getCurrentUser()).thenReturn(user);
        request = new MockHttpServletRequest();
        request.addHeader("X-S1-Exec-Grant", "signed-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        scope = new Scope();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("验签并消费 jti 后才进入业务方法")
    void verifiesAndConsumesBeforeProceed() throws Throwable {
        S1ExecGrantClaims claims = claims();
        when(verifier.verify("signed-token", "CHECK_BATCH", "W02",
                Collections.emptyList(), Collections.singletonList("E1"))).thenReturn(claims);
        Stub stub = new Stub(true);

        assertEquals("ok", aspect.around(stub.joinPoint));
        verify(replayGuard).consume(claims);
        verify(transactionManager).commit(transactionStatus);
        assertTrue(stub.proceedCalled);
    }

    @Test
    @DisplayName("业务异常时 jti 消费与业务同事务回滚")
    void businessFailureRollsBackGrantConsumption() throws Throwable {
        S1ExecGrantClaims claims = claims();
        when(verifier.verify(any(), any(), any(), any(), any())).thenReturn(claims);
        Stub stub = new Stub(true, new IllegalStateException("business failed"));

        assertThrows(IllegalStateException.class, () -> aspect.around(stub.joinPoint));
        verify(replayGuard).consume(claims);
        verify(transactionManager).rollback(transactionStatus);
        verify(transactionManager, never()).commit(transactionStatus);
        assertTrue(stub.proceedCalled);
    }

    @Test
    @DisplayName("jti 重放时业务方法不得执行")
    void replayRejectionStopsBusiness() throws Throwable {
        S1ExecGrantClaims claims = claims();
        when(verifier.verify(any(), any(), any(), any(), any())).thenReturn(claims);
        org.mockito.Mockito.doThrow(S1ExecGrantException.forbidden("used"))
                .when(replayGuard).consume(claims);
        Stub stub = new Stub(true);

        assertThrows(S1ExecGrantException.class, () -> aspect.around(stub.joinPoint));
        assertFalse(stub.proceedCalled);
    }

    @Test
    @DisplayName("请求缺少范围契约时失败关闭")
    void missingScopeFailsClosed() throws Throwable {
        Stub stub = new Stub(false);
        assertThrows(S1AuthorizationException.class, () -> aspect.around(stub.joinPoint));
        verify(verifier, never()).verify(any(), any(), any(), any(), any());
        assertFalse(stub.proceedCalled);
    }

    private S1ExecGrantClaims claims() {
        return new S1ExecGrantClaims(
                "exec-1", "CHECK_BATCH", "W02", Collections.emptyList(),
                Collections.singletonList("E1"), "hash", "jti-1", 1700000000L, 1700000060L);
    }

    private static class Scope implements S1ExecGrantRequestScope {
        public String getWarehouse() {
            return "W02";
        }

        public List<String> getCusCodes() {
            return Collections.emptyList();
        }

        public List<String> getEntityIds() {
            return Collections.singletonList("E1");
        }
    }

    private static class Controller {
        @S1HardAuthorize(roles = {"gly"}, allowServiceToken = true,
                requireExecGrant = true, execGrantAction = "CHECK_BATCH")
        public String execute(Scope scope) {
            return "ok";
        }

        @S1HardAuthorize(roles = {"gly"}, requireExecGrant = true, execGrantAction = "CHECK_BATCH")
        public String missingScope() {
            return "ok";
        }
    }

    private class Stub {
        private final ProceedingJoinPoint joinPoint;
        private boolean proceedCalled;

        Stub(boolean withScope) throws Throwable {
            this(withScope, null);
        }

        Stub(boolean withScope, RuntimeException failure) throws Throwable {
            Controller controller = new Controller();
            Class<?>[] parameterTypes = withScope ? new Class<?>[]{Scope.class} : new Class<?>[0];
            java.lang.reflect.Method method = Controller.class.getMethod(
                    withScope ? "execute" : "missingScope", parameterTypes);
            MethodSignature signature = mock(MethodSignature.class);
            when(signature.getMethod()).thenReturn(method);
            when(signature.getDeclaringType()).thenReturn(Controller.class);
            joinPoint = mock(ProceedingJoinPoint.class);
            when(joinPoint.getSignature()).thenReturn(signature);
            when(joinPoint.getTarget()).thenReturn(controller);
            when(joinPoint.getArgs()).thenReturn(withScope ? new Object[]{scope} : new Object[0]);
            when(joinPoint.toShortString()).thenReturn("Controller." + method.getName());
            when(joinPoint.proceed()).thenAnswer(invocation -> {
                proceedCalled = true;
                if (failure != null) {
                    throw failure;
                }
                return "ok";
            });
        }
    }
}
