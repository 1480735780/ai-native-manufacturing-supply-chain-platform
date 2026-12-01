package com.zeroone.star.stockln.s1.ledger;

/**
 * <p>
 * 描述：账本口径违规（不可重试，必须人工/对账介入）
 * </p>
 *
 * <p>
 * 抛出场景：数量精度超过 3 位、计量单位与余额行不一致、桶不允许该操作、
 * 计数出现负数、占用量之和超过实物量、高门槛预留用了 {@code UNKNOWN} 渠道。
 * </p>
 *
 * <p>
 * 这类异常**不允许被上层吞掉或改写为成功**：上游业务事务应当整体回滚，
 * 把矛盾暴露给现场；如果现场确实需要修正，只能走对账流程追加
 * {@code RECONCILE_FIX} 流水，不能改历史流水，也不能直接 UPDATE 余额凑数。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1LedgerViolationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1LedgerViolationException(String message) {
        super(message);
    }

    public S1LedgerViolationException(String message, Throwable cause) {
        super(message, cause);
    }
}
