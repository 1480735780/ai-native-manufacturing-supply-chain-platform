package com.zeroone.star.outgoodsmanage.controller;

import com.zeroone.star.outgoodsmanage.service.ILoadCheckService;
import com.zeroone.star.outgoodsmanage.service.IWmToDownGoodsService;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;
import com.zeroone.star.project.dto.j7.zccheck.OneClickReviewDTO;
import com.zeroone.star.project.query.j7.zccheck.ZcCheckQuery;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
import com.zeroone.star.project.security.ResourcePermission;
import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：装车复核写端点的后端鉴权加固测试（真实切面 + 真实控制器）
 * </p>
 *
 * <p>
 * 设计文档 v2.3-rc1 §6.5 第 3 条要求给 {@code /zc-check/batch-check} 与
 * {@code /zc-check/modify-review-by-list} 补齐 {@code @ResourcePermission} 与
 * {@code @S1HardAuthorize}，目的是「彻底防止绕过前端直调复核写接口」。
 * 这个测试要证明的就是：加了声明之后，绕过前端直接打接口确实拿不到业务执行。
 * </p>
 *
 * <p>
 * 同样刻意不用 {@code @SpringBootTest}：这里手工装配真实切面与真实控制器，
 * 只把「当前登录用户」和两个业务服务换成 mock，避免拉起 Nacos/MySQL/Redis。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class LoadCheckAuthorizationTest {

    private ILoadCheckService loadCheckService;
    private IWmToDownGoodsService wmToDownGoodsService;
    private UserHolder userHolder;
    private LoadCheckController proxy;

    @BeforeEach
    void setUp() throws Exception {
        loadCheckService = mock(ILoadCheckService.class);
        wmToDownGoodsService = mock(IWmToDownGoodsService.class);
        userHolder = mock(UserHolder.class);

        S1HardAuthorizeAspect aspect = new S1HardAuthorizeAspect();
        ReflectionTestUtils.setField(aspect, "userHolder", userHolder);

        LoadCheckController target = new LoadCheckController();
        ReflectionTestUtils.setField(target, "iService", loadCheckService);
        ReflectionTestUtils.setField(target, "wmToDownGoodsService", wmToDownGoodsService);

        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    private void currentUserRoles(String... roles) throws Exception {
        UserDTO user = UserDTO.builder()
                .id("u-1")
                .username("tester")
                .roles(roles == null ? null : Arrays.asList(roles))
                .build();
        when(userHolder.getCurrentUser()).thenReturn(user);
    }

    private List<CheckDTO> sampleBatch() {
        return Collections.singletonList(new CheckDTO());
    }

    @Test
    @DisplayName("未登录：401 且业务方法一次都没被调用")
    void rejectsAnonymousCaller() throws Exception {
        when(userHolder.getCurrentUser()).thenReturn(null);

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> proxy.checkModify(sampleBatch()));

        assertEquals(401, error.getStatus());
        verify(loadCheckService, never()).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("角色不足：403 且业务方法一次都没被调用")
    void rejectsCallerWithoutAllowedRole() throws Exception {
        currentUserRoles("other_role");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> proxy.checkModify(sampleBatch()));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("硬鉴权拒绝"));
        verify(loadCheckService, never()).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("角色命中 cg：放行并执行一次批量复核")
    void allowsWarehouseOperator() throws Exception {
        currentUserRoles("cg");

        JsonVO<List<CheckDTO>> response = proxy.checkModify(sampleBatch());

        assertNotNull(response);
        verify(loadCheckService, times(1)).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("角色命中 s1_ldr：放行（班组长是设计文档允许的角色之一）")
    void allowsS1Leader() throws Exception {
        currentUserRoles("s1_ldr");

        proxy.checkModify(sampleBatch());

        verify(loadCheckService, times(1)).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("角色命中 gly：放行")
    void allowsManager() throws Exception {
        currentUserRoles("gly");

        proxy.checkModify(sampleBatch());

        verify(loadCheckService, times(1)).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("服务令牌：403 物理拒绝，Agent 不能以机器身份替人复核")
    void rejectsServiceToken() throws Exception {
        currentUserRoles("agent_service");

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> proxy.checkModify(sampleBatch()));

        assertEquals(403, error.getStatus());
        assertTrue(error.getMessage().contains("服务令牌"));
        verify(loadCheckService, never()).updateBatchCheck(anyList());
    }

    @Test
    @DisplayName("一键复核：角色不足同样被拦下")
    void protectsOneClickReview() throws Exception {
        currentUserRoles("other_role");
        OneClickReviewDTO request = new OneClickReviewDTO();
        request.setOmNoticeIds(Arrays.asList("N-1", "N-2"));

        S1AuthorizationException error = assertThrows(S1AuthorizationException.class,
                () -> proxy.oneClickReview(request));

        assertEquals(403, error.getStatus());
        verify(loadCheckService, never()).oneClickReview(anyList());
    }

    @Test
    @DisplayName("一键复核：角色命中时放行并执行一次")
    void allowsOneClickReviewForAllowedRole() throws Exception {
        currentUserRoles("cg");
        OneClickReviewDTO request = new OneClickReviewDTO();
        request.setOmNoticeIds(Arrays.asList("N-1", "N-2"));

        proxy.oneClickReview(request);

        verify(loadCheckService, times(1)).oneClickReview(anyList());
    }

    @Test
    @DisplayName("只读端点 query-all 不在加固范围：不被 S1 硬鉴权拦截")
    void leavesReadEndpointUntouched() throws Exception {
        currentUserRoles("other_role");

        proxy.queryAll(new ZcCheckQuery());

        verify(wmToDownGoodsService, times(1)).queryAll(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("两个写端点的声明齐备：声明式角色与硬鉴权角色一致，且不放行服务令牌")
    void declaresPermissionsOnWriteEndpoints() throws Exception {
        ResourcePermission batchPermission = LoadCheckController.class
                .getMethod("checkModify", List.class)
                .getAnnotation(ResourcePermission.class);
        S1HardAuthorize batchAuthorize = LoadCheckController.class
                .getMethod("checkModify", List.class)
                .getAnnotation(S1HardAuthorize.class);
        ResourcePermission oneClickPermission = LoadCheckController.class
                .getMethod("oneClickReview", OneClickReviewDTO.class)
                .getAnnotation(ResourcePermission.class);
        S1HardAuthorize oneClickAuthorize = LoadCheckController.class
                .getMethod("oneClickReview", OneClickReviewDTO.class)
                .getAnnotation(S1HardAuthorize.class);

        assertNotNull(batchPermission);
        assertNotNull(batchAuthorize);
        assertNotNull(oneClickPermission);
        assertNotNull(oneClickAuthorize);

        List<String> expected = Arrays.asList("s1_ldr", "cg", "gly");
        assertEquals(expected, Arrays.asList(batchPermission.roles()));
        assertEquals(expected, Arrays.asList(batchAuthorize.roles()));
        assertEquals(expected, Arrays.asList(oneClickPermission.roles()));
        assertEquals(expected, Arrays.asList(oneClickAuthorize.roles()));

        assertFalse(batchAuthorize.allowServiceToken());
        assertFalse(oneClickAuthorize.allowServiceToken());
        assertFalse(batchAuthorize.requireExecGrant());
        assertFalse(oneClickAuthorize.requireExecGrant());
    }

    @Test
    @DisplayName("鉴权失败可判别：advice 把 401/403 映射成响应状态与业务码")
    void adviceMapsAuthorizationFailureToStatus() {
        LoadCheckAuthExceptionAdvice advice = new LoadCheckAuthExceptionAdvice();

        MockHttpServletResponse unauthorized = new MockHttpServletResponse();
        JsonVO<Void> body = advice.handleAuthorization(
                S1AuthorizationException.unauthenticated("没有登录态"), unauthorized);
        assertEquals(401, unauthorized.getStatus());
        assertEquals(401, body.getCode());
        assertNotNull(body.getMessage());

        MockHttpServletResponse forbidden = new MockHttpServletResponse();
        JsonVO<Void> forbiddenBody = advice.handleAuthorization(
                S1AuthorizationException.forbidden("角色不足"), forbidden);
        assertEquals(403, forbidden.getStatus());
        assertEquals(403, forbiddenBody.getCode());
        assertNull(forbiddenBody.getData());
    }
}
