package com.zeroone.star.stockln.s1.idempotency;

import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * <p>
 * 描述：S1 幂等对账端点的异常语义（j6 侧）。
 * </p>
 *
 * <p>
 * <b>为什么单独加一份 advice：</b>本模块原有的 {@code S1M3ExceptionAdvice} 用
 * {@code assignableTypes} 只挂在 4 个 M3 控制器上，{@code S1IdempotencyController}
 * 不在其中；幂等端点抛出的 {@code IllegalArgumentException}（键为空/超长）与
 * {@code S1IdempotencyUnavailableException}（幂等表未迁移）会落到模块的
 * {@code GlobalExceptionHandler} 的 {@code Exception} 兜底分支——调用方拿到的是
 * 「服务出错」，区分不出「参数错了」和「表没建」。j7 侧同一语义是 400/503，
 * 三个服务暴露同一个契约，不能有两个答案。
 * </p>
 *
 * <p>
 * <b>为什么用 ResponseEntity 而不是改 {@code HttpServletResponse}：</b>
 * 状态码与 body 在同一处产生，测试不需要 servlet 容器替身。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = S1IdempotencyController.class)
public class S1IdempotencyExceptionAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1IdempotencyExceptionAdvice.class);

    /**
     * 请求参数不合法（键为空、超过 128 字符）：400。
     * <p>改参数就能成功，不是服务故障，也不是幂等命中的 409/422。</p>
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<JsonVO<Void>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(JsonVO.create(null, HttpStatus.BAD_REQUEST.value(), e.getMessage()));
    }

    /**
     * 幂等表不存在或不可读（迁移未执行）：503。
     * <p>
     * 这时「查不到键」与「表没建」无法区分，端点本来就拒绝返回任何判定；
     * 用 503 告诉调用方去找运维跑迁移，而不是让调用方以为「键没写过」。
     * </p>
     */
    @ExceptionHandler(S1IdempotencyUnavailableException.class)
    public ResponseEntity<JsonVO<Void>> handleUnavailable(S1IdempotencyUnavailableException e) {
        LOGGER.error("[S1Idempotency] 幂等表不可读：{}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(JsonVO.create(null, HttpStatus.SERVICE_UNAVAILABLE.value(), e.getMessage()));
    }

    /**
     * 数据库连接中断、SQL 超时等 Spring 数据访问异常：503。
     * <p>
     * 原来这类异常落进模块的 {@code Exception} 兜底，HTTP 200 + 错误码，
     * 调用方会当成「服务已应答、就是查不到」，于是把「基础设施不可用」
     * 当成「键没写过」继续往下走。幂等查询的回答是布防决策依据，
     * 不能拿一个伪装成成功的空结果。
     * </p>
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<JsonVO<Void>> handleDataAccess(DataAccessException e) {
        LOGGER.error("[S1Idempotency] 数据访问失败：{}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(JsonVO.create(null, HttpStatus.SERVICE_UNAVAILABLE.value(), "幂等存储暂不可用：" + e.getMessage()));
    }
}
