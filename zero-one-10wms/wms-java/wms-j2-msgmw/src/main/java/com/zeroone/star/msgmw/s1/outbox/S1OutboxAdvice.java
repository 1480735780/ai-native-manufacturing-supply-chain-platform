package com.zeroone.star.msgmw.s1.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.zeroone.star.project.vo.JsonVO;

/**
 * <p>把 Outbox 的失败翻成明确的状态码：404 行不存在、409 状态冲突、400 入参不合法、
 * 503 依赖不可用。</p>
 *
 * <p>{@code assignableTypes} 钉死在 {@link S1OutboxController} 上：本模块还有一个全局
 * {@code GlobalExceptionHandler}，不加限定会互相抢异常。</p>
 *
 * <p><b>为什么补 503：</b>数据库断开、SQL 超时时抛出的是 Spring 的 {@code DataAccessException}，
 * 原来落进模块的 {@code Exception} 兜底，HTTP 200 + 错误码。可 Outbox 的 detail/cancel/resolve-manual
 * 是人工恢复台的入口——运维看到 200 会以为「操作成功或行不存在」，实际是「根本没读到库」，
 * 于是把一次数据库抖动记成一次人工裁决。基础设施不可用必须是 5xx。</p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = S1OutboxController.class)
public class S1OutboxAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1OutboxAdvice.class);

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

    /**
     * 数据库不可用：503。人工恢复台不能把「没读到库」显示成「裁决成功」。
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<JsonVO<Void>> handleDataAccess(DataAccessException ex) {
        LOGGER.error("[S1Outbox] 数据访问失败：{}", ex.getMessage(), ex);
        return ResponseEntity.status(503)
                .body(JsonVO.create(null, 50301, "Outbox 存储暂不可用：" + ex.getMessage()));
    }
}
