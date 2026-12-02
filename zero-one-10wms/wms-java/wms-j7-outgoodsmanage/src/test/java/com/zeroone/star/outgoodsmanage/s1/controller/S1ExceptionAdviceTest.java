package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.S1UnavailableException;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.event.S1EventWriteException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyReplayException;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * j7 S1 异常 advice 的状态码契约。
 *
 * <p>
 * 这里锁的是「同一类失败在四个模块里说同一种话」：j2、j6、j7 的运维端点都必须是
 * 400 参数错、409 状态冲突、503 依赖不可用、200 幂等回放。少一条 handler，
 * Spring 就会把它兜成 500 页面，调用方再也分不清该重试还是该改参数（F-088 / F-089 的由来）。
 * </p>
 */
class S1ExceptionAdviceTest {

    private final S1ExceptionAdvice advice = new S1ExceptionAdvice();

    private static MockHttpServletResponse fresh() {
        return new MockHttpServletResponse();
    }

    @Test
    @DisplayName("参数错：400，消息原样透传")
    void illegalArgumentIs400() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleIllegalArgument(new IllegalArgumentException("仓库编码不能为空"), response);

        assertEquals(400, response.getStatus());
        assertEquals(400, body.getCode());
        assertEquals("仓库编码不能为空", body.getMessage());
    }

    @Test
    @DisplayName("状态冲突：409，与 400 分开（改参数重试没用）")
    void illegalStateIs409() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleIllegalState(new IllegalStateException("任务已确认下架"), response);

        assertEquals(409, response.getStatus());
        assertEquals(409, body.getCode());
    }

    @Test
    @DisplayName("业务侧判定依赖不可用：503")
    void unavailableIs503() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleUnavailable(new S1UnavailableException("s1 流水表未迁移"), response);

        assertEquals(503, response.getStatus());
        assertEquals(503, body.getCode());
    }

    @Test
    @DisplayName("JDBC 抛出的依赖异常：503，且响应体不回传 SQL 片段")
    void dataAccessIs503WithoutLeakingSql() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleDataAccess(
                new DataAccessResourceFailureException(
                        "Communications link failure; SELECT * FROM wm_om_notice_h WHERE cus_code = 'C001'"),
                response);

        assertEquals(503, response.getStatus());
        assertEquals(503, body.getCode());
        assertEquals("数据库不可用，请稍后重试", body.getMessage());
        assertFalse(String.valueOf(body.getMessage()).contains("SELECT"),
                "响应体不得包含 SQL：调用方不需要知道表结构");
    }

    @Test
    @DisplayName("超时类依赖异常同样是 503，不是 500")
    void queryTimeoutIsAlso503() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleDataAccess(new QueryTimeoutException("lock wait timeout exceeded"), response);

        assertEquals(503, response.getStatus());
        assertEquals(503, body.getCode());
    }

    @Test
    @DisplayName("流水写入失败：503（主事务已回滚，调用方应重试）")
    void eventWriteIs503() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleEventWrite(
                new S1EventWriteException("保存点无法回滚", new RuntimeException("rollback failed")), response);

        assertEquals(503, response.getStatus());
        assertEquals(503, body.getCode());
    }

    @Test
    @DisplayName("幂等命中：200，缓存响应体字节不变地回放")
    void replayIs200WithCachedBody() {
        MockHttpServletResponse response = fresh();
        String cached = "{\"code\":200,\"message\":\"success\",\"data\":{\"planId\":\"P-1\"}}";

        String body = advice.handleIdempotencyReplay(new S1IdempotencyReplayException(cached), response);

        assertEquals(200, response.getStatus());
        assertEquals(cached, body);
        assertTrue(String.valueOf(response.getContentType()).contains("application/json"),
                "回放必须声明 JSON，否则前端按文本处理");
    }

    @Test
    @DisplayName("幂等协议信号：状态码取异常自带的（409 撞键在途 / 422 哈希不一致）")
    void idempotencyKeepsItsOwnStatus() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleIdempotency(
                new S1IdempotencyException(409, "IDEMPOTENCY_IN_FLIGHT", "同键请求仍在执行中"), response);

        assertEquals(409, response.getStatus());
        assertEquals(409, body.getCode());
        assertTrue(String.valueOf(body.getMessage()).contains("IDEMPOTENCY_IN_FLIGHT"));
    }

    @Test
    @DisplayName("业务终态失败：409 + 错误码前缀，调用方应停止重试")
    void terminalFailureIs409WithCode() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleTerminalFailure(
                new S1TerminalFailureException("S1_QUANTITY_EXCEEDED", "超出可执行数量"), response);

        assertEquals(409, response.getStatus());
        assertTrue(String.valueOf(body.getMessage()).startsWith("S1_QUANTITY_EXCEEDED："));
    }

    @Test
    @DisplayName("硬鉴权：状态码取异常自带的（401 未登录 / 403 无角色）")
    void authorizationKeepsItsOwnStatus() {
        MockHttpServletResponse response = fresh();
        JsonVO<Void> body = advice.handleAuthorization(
                new S1AuthorizationException(403, "S1 硬鉴权拒绝：当前用户无 s1_sup 角色"), response);

        assertEquals(403, response.getStatus());
        assertEquals(403, body.getCode());
    }

    @Test
    @DisplayName("作用域只挂三个 S1 写端点控制器，不顺手接管 j7 其他接口")
    void scopeIsPinnedToS1Controllers() {
        RestControllerAdvice annotation = S1ExceptionAdvice.class.getAnnotation(RestControllerAdvice.class);
        assertNotNull(annotation);

        Set<Class<?>> expected = new HashSet<>(Arrays.asList(
                S1OutboundOpsController.class, S1GrayHoldController.class, S1OutsourceCallController.class));
        Set<Class<?>> actual = new HashSet<>(Arrays.asList(annotation.assignableTypes()));

        assertEquals(expected, actual);
        assertEquals(0, annotation.basePackages().length,
                "按包扫描会把 j7 其他端点的 500 行为一起改掉");
    }
}
