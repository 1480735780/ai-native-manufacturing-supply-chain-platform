package com.zeroone.star.project.s1.ledger;

/**
 * <p>
 * 描述：账本流水里的 7 类业务操作（外加预留/TTL/锁定等内部操作）
 * </p>
 *
 * <p>
 * 与附录 F 的七类操作一一对应，加号后的几项是同一套记账原语在预留与有效期场景下的复用。
 * 名称同时是写进 {@code s1_stock_reservation_ledger.op_type} 的字面量，
 * **不要改名**——改名等于改口径，会和老流水对不上。
 * </p>
 *
 * <p>
 * 桶（{@code storage_bucket}）约束是本枚举最容易被忽略的一条：
 * </p>
 * <ul>
 *     <li>{@code ON_HAND}：在库行，可上架（PUTAWAY）、可分配（ALLOCATE）、可释放（RELEASE）、
 *     可转在途（TRANSFER_OUT），也可做预留/锁定/TTL。</li>
 *     <li>{@code IN_TRANSIT}：下架未回单的在途行，**只允许物理量增减**
 *     （TRANSFER_IN 落到在途桶、TRANSFER_REVERT 撤销、DEDUCT 出库扣减），
 *     绝不允许承载任何预留或占用——在途货还没回单，它不是可分配库存。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public enum S1LedgerOp {

    /** 上架：在库桶物理量增加（与 {@code wm_to_up_goods} 同事务）。 */
    PUTAWAY(true),

    /** 分波次生成待下架任务：占用 {@code allocated_outbound_qty}（与 {@code wm_om_qm_i.bin_sta='N'} 同事务）。 */
    ALLOCATE(true),

    /** 待下架任务被取消：释放 {@code allocated_outbound_qty}（对应 W2 只删 {@code bin_sta='I'}）。 */
    RELEASE(true),

    /** 下架出库：在库桶物理量与占用量同时减少，同时在途桶增加（双边记账）。 */
    TRANSFER_OUT(true),

    /** 下架单落到在途桶：在途桶物理量增加。 */
    TRANSFER_IN(false),

    /** 下架撤回：在途桶物理量减少（硬删未回单记录，账面必须同时回滚）。 */
    TRANSFER_REVERT(false),

    /** 出库确认扣减：在途桶物理量减少（路 A 锚点 = 复核完成写 {@code om_sta} 的那条 SQL）。 */
    DEDUCT(false),

    /** 高门槛渠道预留：{@code reserved_high_qty} 增加，渠道不得为空且不得为 UNKNOWN（不变量 I-5）。 */
    RESERVE_HIGH(true),

    /** 中门槛渠道预留：{@code reserved_mid_qty} 增加，渠道不得为空。 */
    RESERVE_MID(true),

    /** 预留释放：按 {@code reserved_high_qty} 或 {@code reserved_mid_qty} 减少，由命令里的 {@code counter} 指定。 */
    RESERVE_RELEASE(true),

    /** 保质期到期临时锁定：{@code locked_temp_qty} 增加。 */
    TTL_LOCK(true),

    /** 保质期锁定恢复：{@code locked_temp_qty} 减少。 */
    TTL_RESTORE(true),

    /** 灰区/低可信临时锁定：{@code locked_temp_qty} 增加。 */
    LOCK(true),

    /** 临时锁定解除：{@code locked_temp_qty} 减少。 */
    UNLOCK(true),

    /** 对账差异修正：把指定计数器的差异量追加成一条可追溯流水（**不得 UPDATE 旧行**）。 */
    RECONCILE_FIX(true),

    /**
     * 同桶移库（复合操作，会签 A1）：源库位减、目标库位加，两笔在同一事务内落库。
     *
     * <p>本枚举值**不直接落流水**——{@code S1LedgerService.post} 收到它就会展开成
     * {@link #LOCATION_MOVE_OUT} 与 {@link #LOCATION_MOVE_IN} 两条流水，命令里必须带
     * {@code targetKey}。之所以要单独一个复合值，是因为调用方（灰区清货转移、未来的人工移库）
     * 要的是一次原子的"搬家"，而不是自己拼两笔容易漏回滚的记账。</p>
     *
     * <p>与 {@link #TRANSFER_OUT} 的区别：TRANSFER_OUT 是**出库**，实物与占用同时减少、
     * 在途增加；同桶移库只是换了库位，实物总量与占用量都不变。所以移库要求源行
     * **没有任何占用/预留/锁定**——带占用的实物换库位会让占用悬在旧库位上。</p>
     */
    LOCATION_MOVE(true),

    /** 同桶移库的出库位半笔：在库桶物理量减少（源行不得有占用）。 */
    LOCATION_MOVE_OUT(true),

    /** 同桶移库的目标库位半笔：在库桶物理量增加。 */
    LOCATION_MOVE_IN(true);


    private final boolean onHandOnly;

    S1LedgerOp(boolean onHandOnly) {
        this.onHandOnly = onHandOnly;
    }

    /** 该操作是否只允许落在在库桶（ON_HAND）。 */
    public boolean isOnHandOnly() {
        return onHandOnly;
    }

    /** 是否需要渠道（高门槛/中门槛预留类）。 */
    public boolean requiresChannel() {
        return this == RESERVE_HIGH || this == RESERVE_MID;
    }

    /** 该操作是否只允许落在在途桶（IN_TRANSIT）——下架后、回单前的物理量变动。 */
    public boolean isInTransitOnly() {
        return this == TRANSFER_IN || this == TRANSFER_REVERT || this == DEDUCT;
    }

    /** 是否是"一次记账要落两笔流水"的复合操作（目前只有同桶移库）。 */
    public boolean isComposite() {
        return this == LOCATION_MOVE;
    }

    /** 同桶移库展开后的两个半笔。 */
    public static S1LedgerOp[] locationMoveHalves() {
        return new S1LedgerOp[] {LOCATION_MOVE_OUT, LOCATION_MOVE_IN};
    }
}
