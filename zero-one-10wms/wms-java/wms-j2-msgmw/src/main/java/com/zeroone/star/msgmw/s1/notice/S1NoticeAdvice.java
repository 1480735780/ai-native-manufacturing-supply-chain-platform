package com.zeroone.star.msgmw.s1.notice;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyReplayException;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * <p>
 * 描述：CUSTOMER_NOTICE 端点的错误映射。
 * </p>
 *
 * <p>
 * 只挂本片控制器，不去接 {@code S1OutboxController}：那是一套「查询/取消/裁决」的
 * 语义，错误码不同（404/409 的含义都不一样），混在一起会把运维看日志的判断带偏。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = {S1CustomerNoticeController.class, S1OwnerClearanceNoticeController.class})
public class S1NoticeAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1NoticeAdvice.class);

    @ExceptionHandler(S1IdempotencyReplayException.class)
    public ResponseEntity<String> handleReplay(S1IdempotencyReplayException replay) {
        return ResponseEntity.status(200)
                .contentType(new MediaType(MediaType.APPLICATION_JSON, java.nio.charset.StandardCharsets.UTF_8))
                .body(replay.getCachedResponseJson());
    }

    @ExceptionHandler(S1IdempotencyException.class)
    public ResponseEntity<String> handleIdempotency(S1IdempotencyException error) {
        LOGGER.warn("[CUSTOMER_NOTICE] 幂等门闩拒绝：{}", error.getMessage());
        return json(error.getStatus(), error.getCode(), error.getMessage());
    }

    @ExceptionHandler(S1TerminalFailureException.class)
    public ResponseEntity<String> handleTerminal(S1TerminalFailureException error) {
        LOGGER.warn("[CUSTOMER_NOTICE] 终结性失败：code={}，{}", error.getCode(), error.getMessage());
        return json(409, error.getCode(), error.getMessage());
    }

    @ExceptionHandler(S1AuthorizationException.class)
    public ResponseEntity<String> handleAuthorization(S1AuthorizationException error) {
        LOGGER.warn("[CUSTOMER_NOTICE] 鉴权拒绝：{}", error.getMessage());
        return json(403, "FORBIDDEN", error.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> handleIllegalArgument(IllegalArgumentException error) {
        return json(400, "INVALID_REQUEST", error.getMessage());
    }

    private static ResponseEntity<String> json(int status, String code, String message) {
        String body = "{\"code\":\"" + escape(code) + "\",\"message\":\"" + escape(message) + "\"}";
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.APPLICATION_JSON, java.nio.charset.StandardCharsets.UTF_8))
                .body(body);
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
