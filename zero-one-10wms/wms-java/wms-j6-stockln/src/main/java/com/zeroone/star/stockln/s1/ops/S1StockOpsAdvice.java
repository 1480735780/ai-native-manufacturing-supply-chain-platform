package com.zeroone.star.stockln.s1.ops;

import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.zeroone.star.stockln.s1.backfill.S1BackfillController;
import com.zeroone.star.stockln.s1.reconcile.S1ReconcileController;

/**
 * <p>
 * 描述：库存运维端点（期初回填、三方对账）的异常语义。
 * </p>
 *
 * <p>
 * <b>为什么需要：</b>这两个控制器的返回值是「能不能安全地动账本」的判定——
 * 回填会写余额与流水，对账漂移会冻结整个仓。它们抛出的
 * {@code IllegalArgumentException}（仓库编码为空、confirm 未带）与
 * {@code IllegalStateException}（当前状态不允许）原本落进模块的
 * {@code GlobalExceptionHandler}（HTTP 200 + 错误码），运维看到「成功」会以为
 * 「系统认为没事」。依赖不可用时同理：必须 5xx，不能伪装成一次成功判定。
 * </p>
 *
 * <p>
 * 与 {@code S1M3ExceptionAdvice} 分开而不是共用：那一份还带幂等回放与
 * 终态失败的特殊语义，挂在只需通用语义的运维端点上会把响应体形状一起换掉。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = {S1BackfillController.class, S1ReconcileController.class})
public class S1StockOpsAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1StockOpsAdvice.class);

    /**
     * 参数不合法：400。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<JsonVO<Void>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(JsonVO.create(null, HttpStatus.BAD_REQUEST.value(), e.getMessage()));
    }

    /**
     * 状态不允许（未带 confirm、仓已冻结等）：409。
     * <p>参数没错，是当前状态不允许这个动作，改参数重试没用。</p>
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<JsonVO<Void>> handleIllegalState(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(JsonVO.create(null, HttpStatus.CONFLICT.value(), e.getMessage()));
    }

    /**
     * 数据库不可用：503。回填与对账都必须先读到真账，读不到就不该给出任何判定。
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<JsonVO<Void>> handleDataAccess(DataAccessException e) {
        LOGGER.error("[S1StockOps] 数据访问失败：{}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(JsonVO.create(null, HttpStatus.SERVICE_UNAVAILABLE.value(),
                        "库存存储暂不可用：" + e.getMessage()));
    }
}
