package com.zeroone.star.msgmw.s1.outbox;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.zeroone.star.project.vo.JsonVO;

/**
 * <p>把 Outbox 的三种"业务失败"翻成明确的状态码：404 行不存在、409 状态冲突、400 入参不合法。</p>
 *
 * <p>{@code assignableTypes} 钉死在 {@link S1OutboxController} 上：本模块还有一个全局
 * {@code GlobalExceptionHandler}，不加限定会互相抢异常。</p>
 */
@RestControllerAdvice(assignableTypes = S1OutboxController.class)
public class S1OutboxAdvice {

    @ExceptionHandler(S1OutboxNotFoundException.class)
    public ResponseEntity<JsonVO<Void>> handleNotFound(S1OutboxNotFoundException ex) {
        return ResponseEntity.status(404).body(JsonVO.create(null, 40401, ex.getMessage()));
    }

    @ExceptionHandler(S1OutboxConflictException.class)
    public ResponseEntity<JsonVO<Void>> handleConflict(S1OutboxConflictException ex) {
        return ResponseEntity.status(409).body(JsonVO.create(null, 40901, ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<JsonVO<Void>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(400).body(JsonVO.create(null, 40001, ex.getMessage()));
    }
}
