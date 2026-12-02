package com.zeroone.star.message.s1;

import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 发信端点的状态码语义：请求错误 400、通道不可用 503，且响应体里的 code 与 HTTP 状态一致。
 */
class S1MessageAdviceTest {

    private final S1MessageAdvice advice = new S1MessageAdvice();

    @Test
    @DisplayName("参数错误 -> 400，消息原样带出，便于调用方判因")
    void badRequestIs400() {
        ResponseEntity<JsonVO<Void>> response = advice.badRequest(new IllegalArgumentException("接收方不能为空"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(Integer.valueOf(400), response.getBody().getCode());
        assertEquals("接收方不能为空", response.getBody().getMessage());
    }

    @Test
    @DisplayName("通道不可用 -> 503；详细错误只进日志，不回给调用方")
    void unavailableIs503() {
        ResponseEntity<JsonVO<Void>> response = advice.unavailable(
                new S1MessageUnavailableException("短信通道返回 isv.AMOUNT_NOT_ENOUGH"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(Integer.valueOf(503), response.getBody().getCode());
        assertFalse(response.getBody().getMessage().contains("isv.AMOUNT_NOT_ENOUGH"));
    }

    @Test
    @DisplayName("HTTP 状态码与响应体 code 一致（outbox 只看状态码）")
    void statusCodeMatchesBody() {
        assertEquals(advice.badRequest(new IllegalArgumentException("x")).getStatusCode().value(),
                advice.badRequest(new IllegalArgumentException("x")).getBody().getCode().intValue());
        assertEquals(advice.unavailable(new S1MessageUnavailableException("x")).getStatusCode().value(),
                advice.unavailable(new S1MessageUnavailableException("x")).getBody().getCode().intValue());
    }

    @Test
    @DisplayName("advice 只作用于发信控制器，不接管本模块既有的短信/邮件端点")
    void adviceScopeIsTheSendControllerOnly() {
        RestControllerAdvice annotation = S1MessageAdvice.class.getAnnotation(RestControllerAdvice.class);

        assertNotNull(annotation);
        assertEquals(0, annotation.basePackages().length);
        assertEquals(1, annotation.assignableTypes().length);
        assertEquals(S1MessageSendController.class, annotation.assignableTypes()[0]);
    }
}
