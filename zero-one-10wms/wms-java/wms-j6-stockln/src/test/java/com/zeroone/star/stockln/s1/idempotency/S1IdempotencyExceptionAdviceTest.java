package com.zeroone.star.stockln.s1.idempotency;

import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：校验幂等端点的异常语义（400 / 503），以及这份 advice 只挂幂等控制器。
 * </p>
 *
 * <p>
 * 这些断言锁的是<b>契约</b>而不是实现：调用方靠 400 判断「键写错了」、
 * 靠 503 判断「幂等表没建、去找运维」；两者若退化成 500 或 200，
 * 调用方的重试与告警都会做错。j7 侧同一语义已是 400/503。
 * </p>
 */
class S1IdempotencyExceptionAdviceTest {

    private final S1IdempotencyExceptionAdvice advice = new S1IdempotencyExceptionAdvice();

    @Test
    @DisplayName("键为空或超长：400，并把原文带回")
    void illegalArgumentBecomesBadRequest() {
        ResponseEntity<JsonVO<Void>> response =
                advice.handleIllegalArgument(new IllegalArgumentException("幂等键不能为空"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        JsonVO<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(400, body.getCode());
        assertEquals("幂等键不能为空", body.getMessage());
    }

    @Test
    @DisplayName("幂等表未迁移：503，而不是让调用方以为键没写过")
    void unavailableBecomesServiceUnavailable() {
        ResponseEntity<JsonVO<Void>> response = advice.handleUnavailable(
                new S1IdempotencyUnavailableException("幂等表不存在", new IllegalStateException("table missing")));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        JsonVO<Void> body = response.getBody();
        assertNotNull(body);
        assertEquals(503, body.getCode());
        assertEquals("幂等表不存在", body.getMessage());
    }

    @Test
    @DisplayName("HTTP 状态码与 body code 一致，避免一处改了一处没改")
    void statusCodeMatchesBodyCode() {
        assertEquals(advice.handleIllegalArgument(new IllegalArgumentException("x")).getStatusCode().value(),
                advice.handleIllegalArgument(new IllegalArgumentException("x")).getBody().getCode());
        assertEquals(advice.handleUnavailable(new S1IdempotencyUnavailableException("y", null)).getStatusCode().value(),
                advice.handleUnavailable(new S1IdempotencyUnavailableException("y", null)).getBody().getCode());
    }

    @Test
    @DisplayName("advice 只挂幂等控制器：挂宽了会顺手改掉别人 500 的既有契约")
    void adviceScopeIsOnlyTheIdempotencyController() {
        org.springframework.web.bind.annotation.RestControllerAdvice marker = S1IdempotencyExceptionAdvice.class
                .getAnnotation(org.springframework.web.bind.annotation.RestControllerAdvice.class);

        assertNotNull(marker, "缺少 @RestControllerAdvice");
        // assignableTypes 与 basePackages 互斥，本类必须用前者
        assertEquals(0, marker.basePackages().length);
        assertEquals(1, marker.assignableTypes().length);
        assertSame(S1IdempotencyController.class, marker.assignableTypes()[0]);
    }

    @Test
    @DisplayName("幂等表不可读不得吞成 200：那条路径上没有任何判定可信")
    void unavailableIsNeverTwoHundred() {
        int status = advice.handleUnavailable(new S1IdempotencyUnavailableException("boom", null))
                .getStatusCode().value();

        assertTrue(status >= 500, "依赖不可用必须是 5xx，实际 " + status);
    }

    @Test
    @DisplayName("数据库连接中断：503，而不是伪装成「键没写过」")
    void dataAccessFailureBecomesServiceUnavailable() {
        ResponseEntity<JsonVO<Void>> response =
                advice.handleDataAccess(new DataAccessResourceFailureException("connection refused"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(503, response.getBody().getCode());
        assertTrue(response.getBody().getMessage().startsWith("幂等存储暂不可用"),
                "message 应说明是存储不可用，实际：" + response.getBody().getMessage());
    }
}
