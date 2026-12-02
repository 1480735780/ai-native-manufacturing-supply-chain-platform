package com.zeroone.star.message.s1;

import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * <p>发信端点的异常翻译：请求错误 400、通道不可用 503。</p>
 *
 * <p>只作用于 {@link S1MessageSendController}，不接管本模块既有的短信/邮件端点
 * ——那些端点的成功码与失败语义有自己的调用方（前端页面），不能在改 S1 的时候顺手改掉。</p>
 */
@RestControllerAdvice(assignableTypes = S1MessageSendController.class)
public class S1MessageAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1MessageAdvice.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<JsonVO<Void>> badRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(JsonVO.create(null, HttpStatus.BAD_REQUEST.value(), ex.getMessage()));
    }

    @ExceptionHandler(S1MessageUnavailableException.class)
    public ResponseEntity<JsonVO<Void>> unavailable(S1MessageUnavailableException ex) {
        LOGGER.error("[S1Message] 发信通道不可用：{}", ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(JsonVO.create(null, HttpStatus.SERVICE_UNAVAILABLE.value(), "发信通道不可用，请稍后重试"));
    }
}
