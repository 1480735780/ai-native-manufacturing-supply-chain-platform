package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyReplayException;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * <p>
 * 描述：TTL_RELEASE 端点的错误映射。
 * </p>
 *
 * <p>
 * 只挂在本片自己的控制器上（{@code assignableTypes}），不去接 j6 其它端点的异常——
 * 一个 advice 管全模块最容易把别人的 400 变成 403。
 * </p>
 *
 * <p>
 * 回放响应必须原样返回首次的 JSON 字符串：再包一层 {@code JsonVO} 会让
 * 「同一请求、同一结果」在字节层面不成立，调用方的签名校验与审计比对就废了。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = {S1TtlReleaseController.class, S1TtlPromoLockController.class, S1TtlRestoreController.class, S1GrayClearanceTransferController.class})
public class S1M3ExceptionAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1M3ExceptionAdvice.class);

    @ExceptionHandler(S1IdempotencyReplayException.class)
    public ResponseEntity<String> handleReplay(S1IdempotencyReplayException replay) {
        return ResponseEntity.status(200)
                .contentType(new MediaType(MediaType.APPLICATION_JSON, java.nio.charset.StandardCharsets.UTF_8))
                .body(replay.getCachedResponseJson());
    }

    @ExceptionHandler(S1IdempotencyException.class)
    public ResponseEntity<String> handleIdempotency(S1IdempotencyException error) {
        LOGGER.warn("[TTL_RELEASE] 幂等门闩拒绝：{}", error.getMessage());
        return json(error.getStatus(), error.getCode(), error.getMessage());
    }

    @ExceptionHandler(S1TerminalFailureException.class)
    public ResponseEntity<String> handleTerminal(S1TerminalFailureException error) {
        LOGGER.warn("[TTL_RELEASE] 终结性失败：code={}，{}", error.getCode(), error.getMessage());
        return json(409, error.getCode(), error.getMessage());
    }

    @ExceptionHandler(S1AuthorizationException.class)
    public ResponseEntity<String> handleAuthorization(S1AuthorizationException error) {
        LOGGER.warn("[TTL_RELEASE] 鉴权拒绝：{}", error.getMessage());
        return json(403, "FORBIDDEN", error.getMessage());
    }

    @ExceptionHandler(S1LedgerViolationException.class)
    public ResponseEntity<String> handleViolation(S1LedgerViolationException error) {
        LOGGER.warn("[TTL_RELEASE] 账本不变量被破坏：{}", error.getMessage());
        return json(422, "LEDGER_INVARIANT_VIOLATED", error.getMessage());
    }

    @ExceptionHandler(S1LedgerDisabledException.class)
    public ResponseEntity<String> handleDisabled(S1LedgerDisabledException error) {
        return json(409, "LEDGER_DISABLED", error.getMessage());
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
