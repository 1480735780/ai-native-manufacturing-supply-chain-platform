package com.zeroone.star.stockln.s1.idempotency;

/**
 * <p>
 * 描述：幂等对账能力当前不可用（表未迁移 / 表不可读）
 * </p>
 *
 * <p>
 * 与"查不到这个键"是两件事：前者是环境问题（HTTP 503），后者是业务事实（{@code NOT_FOUND}）。
 * 混在一起会让调用方把"环境没准备好"当成"这次写没成功"，从而重复下单。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1IdempotencyUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
