package com.zeroone.star.project.s1.ledger;

/**
 * <p>
 * 描述：记账结果（区分"真的记了一笔"与"这是一次重放"）
 * </p>
 *
 * <p>
 * 调用方必须能区分这两种情况：重放意味着业务动作之前已经成功过，
 * 此时**不要**再推进业务状态、不要再发消息，也不要把它当成新的完成事件。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1LedgerResult {

    private final long ledgerId;
    private final String bizIdemKey;
    private final boolean replayed;

    private S1LedgerResult(long ledgerId, String bizIdemKey, boolean replayed) {
        this.ledgerId = ledgerId;
        this.bizIdemKey = bizIdemKey;
        this.replayed = replayed;
    }

    public static S1LedgerResult posted(long ledgerId, String bizIdemKey) {
        return new S1LedgerResult(ledgerId, bizIdemKey, false);
    }

    public static S1LedgerResult replayed(long ledgerId, String bizIdemKey) {
        return new S1LedgerResult(ledgerId, bizIdemKey, true);
    }

    public long getLedgerId() {
        return ledgerId;
    }

    public String getBizIdemKey() {
        return bizIdemKey;
    }

    public boolean isReplayed() {
        return replayed;
    }

    @Override
    public String toString() {
        return "S1LedgerResult{ledgerId=" + ledgerId + ", bizIdemKey=" + bizIdemKey
                + ", replayed=" + replayed + '}';
    }
}
