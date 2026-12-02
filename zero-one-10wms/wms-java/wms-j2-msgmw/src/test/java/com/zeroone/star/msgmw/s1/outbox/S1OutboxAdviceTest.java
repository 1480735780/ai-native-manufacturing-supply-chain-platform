package com.zeroone.star.msgmw.s1.outbox;

import com.zeroone.star.project.vo.JsonVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：Outbox 人工恢复台的错误语义（404/409/400/503）与作用域。
 * </p>
 *
 * <p>
 * 这些断言保护的是运维的判断：404 是「这行不存在」、409 是「状态不允许」、
 * 400 是「参数错」、503 是「库没读到」。任何一条退化成 200，
 * 恢复台就会把一次数据库抖动记成一次人工裁决。
 * </p>
 */
class S1OutboxAdviceTest {

    private final S1OutboxAdvice advice = new S1OutboxAdvice();

    @Test
    @DisplayName("行不存在：404 + 40401")
    void notFound() {
        ResponseEntity<JsonVO<Void>> r = advice.handleNotFound(new S1OutboxNotFoundException("no such row"));

        assertEquals(404, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(40401, r.getBody().getCode());
        assertEquals("no such row", r.getBody().getMessage());
    }

    @Test
    @DisplayName("状态冲突：409 + 40901")
    void conflict() {
        ResponseEntity<JsonVO<Void>> r = advice.handleConflict(new S1OutboxConflictException("not manual-check"));

        assertEquals(409, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(40901, r.getBody().getCode());
    }

    @Test
    @DisplayName("入参不合法：400 + 40001")
    void badRequest() {
        ResponseEntity<JsonVO<Void>> r = advice.handleBadRequest(new IllegalArgumentException("manual_evidence 必填"));

        assertEquals(400, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(40001, r.getBody().getCode());
        assertEquals("manual_evidence 必填", r.getBody().getMessage());
    }

    @Test
    @DisplayName("数据库不可用：503，不得伪装成 200 的成功裁决")
    void dataAccessIsServiceUnavailable() {
        ResponseEntity<JsonVO<Void>> r = advice.handleDataAccess(new DataAccessResourceFailureException("connect timeout"));

        assertEquals(503, r.getStatusCodeValue());
        assertNotNull(r.getBody());
        assertEquals(50301, r.getBody().getCode());
        assertTrue(r.getBody().getMessage().startsWith("Outbox 存储暂不可用"));
    }

    @Test
    @DisplayName("advice 只挂 Outbox 控制器：挂宽了会和模块全局处理器抢异常")
    void adviceScopeIsOnlyTheOutboxController() {
        org.springframework.web.bind.annotation.RestControllerAdvice marker = S1OutboxAdvice.class
                .getAnnotation(org.springframework.web.bind.annotation.RestControllerAdvice.class);

        assertNotNull(marker, "缺少 @RestControllerAdvice");
        assertEquals(0, marker.basePackages().length);
        assertEquals(1, marker.assignableTypes().length);
        assertSame(S1OutboxController.class, marker.assignableTypes()[0]);
    }
}
