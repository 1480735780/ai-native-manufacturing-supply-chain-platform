package com.zeroone.star.stockln.s1.ledger;

/**
 * <p>
 * 描述：账本功能未开启（{@code s1.ledger.enabled=false}，默认状态）
 * </p>
 *
 * <p>
 * 冻结会签（2026-11-30）要求账本"代码可合入、运行默认关闭"。
 * 关闭状态下 {@link S1LedgerService#post} 第一行就抛本异常，
 * **不查库、不写库**，因此调用方即使已经埋好钩子，主流程也不会被拖慢或被账本口径绑住。
 * </p>
 *
 * <p>
 * 务必要把这个异常和 {@link S1LedgerViolationException} 分开看：
 * 前者是"开关没开"，属预期状态；后者是"账记不上"，属真实故障。
 * 钩子里常见的写法是 <b>只捕获本异常并降级为只记日志</b>，
 * 让口径违规照常向上抛、照常回滚业务事务。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1LedgerDisabledException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1LedgerDisabledException(String message) {
        super(message);
    }
}
