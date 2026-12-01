package com.zeroone.star.project.s1.ledger;

/**
 * <p>
 * 描述：账本对账状态（{@code s1_stock_lot_balance.reconcile_status}）的取值与状态机
 * </p>
 *
 * <p>
 * 状态机（M2 冻结清单 §6.4「熔断 + 解冻需连续 2 次全 OK」）：
 * </p>
 * <pre>
 *   OK ──(检测到数量漂移)──&gt; DRIFT_FROZEN ──(人工确认)──&gt; UNFREEZE_PENDING
 *                                                            │
 *                                        (第 1 次对账 OK)  ↓
 *                                                       UNFREEZE_VERIFYING
 *                                                            │
 *                                        (第 2 次对账 OK)  ↓
 *                                                             OK
 * </pre>
 *
 * <p>
 * 语义：
 * </p>
 * <ul>
 *     <li>{@link #OK}：账本与业务真账一致，记账正常放行。</li>
 *     <li>{@link #DRIFT_FROZEN}：检测到数量漂移（D3 数量 0 容忍），
 *     该余额行<b>拒绝任何记账</b>（fail-closed），必须人工处置并确认后才能进入解冻流程。</li>
 *     <li>{@link #UNFREEZE_PENDING}：人工已确认「差异已处置」，等待第一次对账 OK。</li>
 *     <li>{@link #UNFREEZE_VERIFYING}：已连续一次对账 OK，还需再一次 OK 才真正解冻。</li>
 * </ul>
 *
 * <p>
 * 连续次数用状态本身表达而不是额外计数列：{@code reconcile_status} 是
 * {@code VARCHAR(16)}，两个中间态各 14~16 字符，放得下；这样解冻滞回
 * 不需要改账本表结构（账本表尚未在任何环境落库，DDL 保持冻结状态）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1ReconcileStatus {

    /** 对账一致，记账放行。 */
    public static final String OK = "OK";

    /** 漂移冻结：账本写入被拒绝，等人工处置。 */
    public static final String DRIFT_FROZEN = "DRIFT_FROZEN";

    /** 人工已确认，等待第一次对账 OK。 */
    public static final String UNFREEZE_PENDING = "UNFREEZE_PENDING";

    /** 已连续一次对账 OK，等待第二次对账 OK。 */
    public static final String UNFREEZE_VERIFYING = "UNFREEZE_VERIFYING";

    /** 解冻需要的连续 OK 次数（M2 冻结清单 §6.4）。 */
    public static final int UNFREEZE_OK_STREAK_REQUIRED = 2;

    private S1ReconcileStatus() {
    }

    /** 是否处于「拒绝记账」的冻结态。 */
    public static boolean isFrozen(String reconcileStatus) {
        return DRIFT_FROZEN.equals(reconcileStatus);
    }

    /** 是否处于「人工已确认、等待连续 OK 验证」的中间态。 */
    public static boolean isUnfreezing(String reconcileStatus) {
        return UNFREEZE_PENDING.equals(reconcileStatus) || UNFREEZE_VERIFYING.equals(reconcileStatus);
    }
}
