package com.zeroone.star.stockln.s1.idempotency;

import com.zeroone.star.project.vo.JsonVO;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * <p>
 * 描述：幂等对账端点的错误映射（只作用于本端点）
 * </p>
 *
 * <p>
 * 用 {@code assignableTypes} 把影响面钉死在这一个 Controller 上：j6 里还有入库、上架、
 * 对账等一堆端点，给它们顺手换掉全局异常处理是另一件事，不该在本切片里发生。
 * </p>
 *
 * <p>
 * 状态码语义：503 = 能力当前不可用（表没迁移，重试也没用，要 DBA）；400 = 调用方给的键不合法。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = S1IdempotencyController.class)
public class S1IdempotencyAdvice {

    /** 能力不可用：迁移没跑或表读不了。 */
    public static final int CODE_UNAVAILABLE = 50301;
    /** 参数不合法：键为空或超长。 */
    public static final int CODE_BAD_REQUEST = 40001;

    @ExceptionHandler(S1IdempotencyUnavailableException.class)
    public ResponseEntity<JsonVO<S1IdempotencyView>> handleUnavailable(S1IdempotencyUnavailableException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(JsonVO.create(null, CODE_UNAVAILABLE, ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<JsonVO<S1IdempotencyView>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(JsonVO.create(null, CODE_BAD_REQUEST, ex.getMessage()));
    }
}
