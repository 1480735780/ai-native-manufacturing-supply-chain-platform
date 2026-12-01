package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.dto.S1GrayHoldRequest;
import com.zeroone.star.outgoodsmanage.s1.service.S1GrayHoldService;
import com.zeroone.star.outgoodsmanage.s1.vo.S1GrayHoldVO;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantProperties;
import com.zeroone.star.project.s1.authorize.S1ExecGrantReplayGuard;
import com.zeroone.star.project.s1.authorize.S1ExecGrantVerifier;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 灰区挂起端点级 E2E（真实切面 + 真实验签 + 真实一次性消费 + 真实控制器/服务）
 * </p>
 *
 * <p>
 * 这个测试刻意不用 {@code @SpringBootTest}：那会把 Nacos、MySQL、Redis 全拉起来，
 * 而本用例要证明的是「鉴权链路本身咬合」，不需要真实中间件。
 * 因此这里手工装配真实对象，只有最底层的 JDBC 通道是 mock 的：
 * </p>
 * <ul>
 *     <li>真实：{@link S1HardAuthorizeAspect}（@Around 切面）、{@link S1ExecGrantVerifier}
 *     （HMAC 验签 + 范围比对）、{@link S1ExecGrantReplayGuard}（jti 一次性消费）、
 *     {@link DataSourceTransactionManager}（真实事务上下文）、控制器与服务。</li>
 *     <li>mock：DataSource / Connection / PreparedStatement（只挡数据库本身）。</li>
 * </ul>
 *
 * <p>
 * 票据用 Python 侧 {@code app.s1.exec_grant.S1ExecGrantSigner} 签发的固定向量，
 * 两端共用同一个密钥与同一个字面量，保证跨语言一致性不会悄悄漂移。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1GrayHoldEndpointTest {

    private static final String SECRET = "test-only-s1-exec-grant-secret-32-bytes";
    private static final String KID = "test-current";

    /** Python 侧签发的 GRAY_HOLD 固定向量（iat=1700000000, exp=1700000060） */
    private static final String GRAY_HOLD_TOKEN =
            "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtY3VycmVudCIsInR5cCI6IkpXVCJ9."
                    + "eyJhY3Rpb25fY29kZSI6IkdSQVlfSE9MRCIsImF1ZCI6Indtcy1zMS1leGVjIiwiY3VzX2NvZGVzIjpbIkMwMDEiXSwiZW50aXR5X2lkcyI6WyJFLTEwMDEiXSwiZXhlY3V0aW9uX2lkIjoiZXhlYy1ncmF5LTAwMDEiLCJleHAiOjE3MDAwMDAwNjAsImlhdCI6MTcwMDAwMDAwMCwiaXNzIjoid21zLWFnZW50LXMxIiwianRpIjoianRpLWdyYXktMDAwMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNGY1Y2IxOTdiMmQ4NmE5NjFlOGZmNGJlMzMzNjBjNTYxOGJlOTJmZWVkNjdjZmQzNjQyOWVjMDM4MzdmZjU2MSIsIndhcmVob3VzZSI6IlcwMSJ9."
                    + "4nwi7FNdDWgRDsfWFh4EF9BlxPezLFboNyZ_eQbNbt4";

    /** 固定时钟落在票据的有效窗口内（iat < now < exp） */
    private static final Instant VALID_NOW = Instant.ofEpochSecond(1700000001L);

    private DataSource dataSource;
    private Connection connection;
    private PreparedStatement preparedStatement;
    private S1GrayHoldService service;
    private S1GrayHoldController controller;
    private MockHttpServletRequest httpRequest;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        preparedStatement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        service = spy(new S1GrayHoldService());
        httpRequest = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpRequest));
        controller = buildController(Clock.fixed(VALID_NOW, ZoneOffset.UTC), Arrays.asList("ckjl"));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("合法票据：端点受理并如实标注「已受理未执行」，jti 已一次性消费")
    void acceptsGrayHoldWithValidExecGrant() throws Exception {
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);

        JsonVO<S1GrayHoldVO> response = controller.grayHold(request());

        assertNotNull(response);
        S1GrayHoldVO vo = response.getData();
        assertNotNull(vo);
        assertEquals("GRAY_HOLD", vo.getActionCode());
        assertEquals("W01", vo.getWarehouse());
        assertEquals("WM_TO_DOWN", vo.getEntityType());
        assertEquals(Arrays.asList("E-1001"), vo.getEntityIds());
        assertEquals(Arrays.asList("C001"), vo.getCusCodes());
        assertNotNull(vo.getHoldId());
        assertEquals(64, vo.getHoldId().length());
        assertTrue(vo.getAccepted());
        assertFalse(vo.getExecuted());
        assertEquals("M1a_NO_EXTERNAL_WRITE", vo.getStage());
        assertEquals("exec-gray-0001", vo.getExecutionId());
        assertEquals("jti-gray-0001", vo.getJti());
        verify(service, times(1)).accept(any(), any());
        // 票据必须真的落库（一次性消费），而不是只验签不记账
        verify(preparedStatement, times(1)).executeUpdate();
        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        verify(preparedStatement, atLeastOnce()).setString(anyInt(), textCaptor.capture());
        assertTrue(textCaptor.getAllValues().contains("jti-gray-0001"));
        assertTrue(textCaptor.getAllValues().contains("exec-gray-0001"));
    }

    @Test
    @DisplayName("缺少票据：403，业务方法完全不执行")
    void rejectsMissingExecGrant() throws Exception {
        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("X-S1-Exec-Grant"));
        verify(service, never()).accept(any(), any());
    }

    @Test
    @DisplayName("动作码不符：403（票据是别的动作，不能拿来挂起）")
    void rejectsMismatchedActionCode() throws Exception {
        // CHECK_BATCH 向量：动作码与端点声明的 GRAY_HOLD 不一致
        httpRequest.addHeader("X-S1-Exec-Grant",
                "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtY3VycmVudCIsInR5cCI6IkpXVCJ9."
                        + "eyJhY3Rpb25fY29kZSI6IkNIRUNLX0JBVENIIiwiYXVkIjoid21zLXMxLWV4ZWMiLCJjdXNfY29kZXMiOlsiQzAwMSIsIkMwMDIiXSwiZW50aXR5X2lkcyI6WyJFMSIsIkUyIl0sImV4ZWN1dGlvbl9pZCI6ImV4ZWMtMSIsImV4cCI6MTcwMDAwMDA2MCwiaWF0IjoxNzAwMDAwMDAwLCJpc3MiOiJ3bXMtYWdlbnQtczEiLCJqdGkiOiJqdGktMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNjIwZTRhZjY2NTA1YTA2ZWZlMjRmNDhhYTA1NDY5ZDhkYjQ2YjkwODc5NTQ5NDk2MzUzOTlkNjViZDdiMTM0YSIsIndhcmVob3VzZSI6IlcwMiJ9."
                        + "yRpgQ8G15mfOYwNsQX4-3aCoaKsIYU3atzEeCgv_4Fk");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("action_code"));
        verify(service, never()).accept(any(), any());
    }

    @Test
    @DisplayName("范围不符：403（票据授权 E-1001，请求却要动 E-2002）")
    void rejectsMismatchedScope() throws Exception {
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);
        S1GrayHoldRequest request = request();
        request.setEntityIds(Arrays.asList("E-2002"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("范围"));
        verify(service, never()).accept(any(), any());
    }

    @Test
    @DisplayName("票据过期：403（60 秒窗口已过）")
    void rejectsExpiredExecGrant() throws Exception {
        controller = buildController(Clock.fixed(Instant.ofEpochSecond(1700000100L), ZoneOffset.UTC),
                Arrays.asList("ckjl"));
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("过期"));
        verify(service, never()).accept(any(), any());
    }

    @Test
    @DisplayName("角色不足：403（仓管 cg 不在端点允许角色内）")
    void rejectsInsufficientRole() throws Exception {
        controller = buildController(Clock.fixed(VALID_NOW, ZoneOffset.UTC), Arrays.asList("cg"));
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("硬鉴权拒绝"));
        verify(service, never()).accept(any(), any());
    }

    @Test
    @DisplayName("重放同一票据：403 且业务方法不再执行")
    void rejectsReplayedExecGrant() throws Exception {
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);
        when(preparedStatement.executeUpdate())
                .thenReturn(1)
                .thenThrow(new DuplicateKeyException("Duplicate entry 'jti-gray-0001'"));

        controller.grayHold(request());

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("jti 已被使用"));
        // 关键断言：重放被拦在业务之前，业务方法只执行过一次
        verify(service, times(1)).accept(any(), any());
    }

    @Test
    @DisplayName("服务令牌：允许到达端点，但仍必须携带一次性票据")
    void serviceTokenStillNeedsExecGrant() throws Exception {
        controller = buildController(Clock.fixed(VALID_NOW, ZoneOffset.UTC),
                Arrays.asList("agent_service"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> controller.grayHold(request()));
        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("X-S1-Exec-Grant"));

        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);
        JsonVO<S1GrayHoldVO> response = controller.grayHold(request());
        assertTrue(response.getData().getAccepted());
    }

    @Test
    @DisplayName("缺少已验签票据的服务调用：403（fail-closed）")
    void serviceRefusesWithoutVerifiedClaims() throws Exception {
        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> service.accept(request(), null));
        assertEquals(403, error.getStatus());
    }

    @Test
    @DisplayName("缺少挂起原因：400（参数非法，挂起必须可回放审计）")
    void rejectsMissingReason() throws Exception {
        httpRequest.addHeader("X-S1-Exec-Grant", GRAY_HOLD_TOKEN);
        S1GrayHoldRequest request = request();
        request.setReason("  ");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> controller.grayHold(request));
        assertTrue(error.getMessage().contains("原因"));
        // 说明：票据已在业务方法之前消费，但事务随异常回滚，jti 不会被真正烧掉，
        // 所以这里不需要（也不应该）断言「服务未被调用」——服务是被调用后自己拒绝的。
    }

    private S1GrayHoldRequest request() {
        S1GrayHoldRequest request = new S1GrayHoldRequest();
        request.setWarehouse("W01");
        request.setCusCodes(Arrays.asList("C001"));
        request.setEntityIds(Arrays.asList("E-1001"));
        request.setEntityType("WM_TO_DOWN");
        request.setReason("灰区库存待复核，暂缓发运");
        return request;
    }

    /**
     * 手工装配一条真实链路：控制器 → 切面 → 验签 → 一次性消费 → 事务 → 业务方法。
     */
    private S1GrayHoldController buildController(Clock clock, List<String> roles) throws Exception {
        UserHolder userHolder = mock(UserHolder.class);
        when(userHolder.getCurrentUser()).thenReturn(UserDTO.builder()
                .id("u-1")
                .username("tester")
                .roles(roles)
                .build());
        ReflectionTestUtils.setField(service, "userHolder", userHolder);

        S1GrayHoldController target = new S1GrayHoldController();
        ReflectionTestUtils.setField(target, "s1GrayHoldService", service);

        S1ExecGrantProperties properties = new S1ExecGrantProperties();
        properties.setCurrentKid(KID);
        properties.setCurrentSecret(SECRET);

        S1HardAuthorizeAspect aspect = new S1HardAuthorizeAspect();
        ReflectionTestUtils.setField(aspect, "userHolder", userHolder);
        ReflectionTestUtils.setField(aspect, "execGrantVerifier",
                new S1ExecGrantVerifier(properties, clock));
        ReflectionTestUtils.setField(aspect, "execGrantReplayGuard",
                new S1ExecGrantReplayGuard(dataSource));
        ReflectionTestUtils.setField(aspect, "transactionManager",
                new DataSourceTransactionManager(dataSource));

        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(aspect);
        factory.setProxyTargetClass(true);
        return factory.getProxy();
    }
}
