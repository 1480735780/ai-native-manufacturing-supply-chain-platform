package com.zeroone.star.project.s1.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>
 * 描述：账本记账服务——余额与流水在同一事务内落库
 * </p>
 *
 * <p>
 * 一次记账的固定顺序（顺序本身就是锁协议，不要调换）：
 * </p>
 * <ol>
 *     <li>查 {@code biz_idem_key}：命中即返回重放，**不碰余额**；</li>
 *     <li>{@code SELECT ... FOR UPDATE} 锁住这一 8 列组合的余额行（不存在则视为待建行）；</li>
 *     <li>拿到行锁后再查一次幂等键——两个事务都"没查到"时，只有先拿到锁的那个能写，
 *     后到的在这里就能看到对方刚提交的流水；</li>
 *     <li>读到的行若是冻结态（{@code reconcile_status=DRIFT_FROZEN}）则直接拒绝记账
 *     （fail-closed，对账发现数量偏移后账本停止写入，人工处置并解冻后才恢复），
 *     唯一例外是人工确认后的对冲流水 {@link S1LedgerOp#RECONCILE_FIX}；</li>
 *     <li>用 {@link S1LedgerPosting#apply} 算新行并写回（建行或带 version 的 CAS 更新，
 *     建行遇到主键冲突说明并发建行，重试整段）；</li>
 *     <li>最后插流水。流水插冲突意味着别的请求已经记过这笔，
 *     此时本事务已改过余额，**必须整体回滚**由调用方按同一幂等键重试，绝不带着脏余额返回。</li>
 * </ol>
 *
 * <p>
 * 事务边界：本方法自带 {@code @Transactional}，因为"余额 + 流水"必须原子；
 * 上层业务事务（上架、分波次）与本方法同事务时，异常会一起回滚——
 * 这正是需要的：账记不上，业务状态也不许前进。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1LedgerService {

    private static final Logger LOG = LoggerFactory.getLogger(S1LedgerService.class);

    private final S1LedgerMapper mapper;
    private final S1LedgerProperties properties;

    public S1LedgerService(S1LedgerMapper mapper, S1LedgerProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    /**
     * 记一笔账。开关关闭时直接抛 {@link S1LedgerDisabledException}，不查库不写库。
     *
     * @param cmd 记账命令
     * @return 记账结果（{@code replayed=true} 表示这笔之前已经记过）
     * @throws S1LedgerDisabledException 账本未开启
     * @throws S1LedgerViolationException 口径违规或并发冲突导致回滚
     */
    @Transactional(rollbackFor = Exception.class)
    public S1LedgerResult post(S1LedgerCommand cmd) {
        if (cmd == null) {
            throw new S1LedgerViolationException("记账命令不能为空");
        }
        if (!properties.isEnabled()) {
            throw new S1LedgerDisabledException(
                    "账本未开启（s1.ledger.enabled=false），本次不记账：" + cmd.getOp());
        }
        if (cmd.getOp() != null && cmd.getOp().isComposite()) {
            return postMove(cmd);
        }
        return postOne(cmd);
    }

    /**
     * <p>
     * 同桶移库：把一条 {@code LOCATION_MOVE} 命令展开成源库位 OUT、目标库位 IN 两笔流水。
     * </p>
     *
     * <p>
     * 两笔共用调用方同一个事务（本类不再开新事务），任一笔失败整体回滚——
     * 这正是"搬家"要的原子性：不允许出现"源头减了、目标没加"的中间态。
     * 两笔的幂等键由原键加 {@code :OUT} / {@code :IN} 后缀派生，重复提交时两笔都命中重放。
     * </p>
     */
    private S1LedgerResult postMove(S1LedgerCommand cmd) {
        S1LotKey source = cmd.getKey();
        S1LotKey target = cmd.getTargetKey();
        if (source == null || target == null) {
            throw new S1LedgerViolationException("LOCATION_MOVE 必须同时带 key（源库位）与 targetKey（目标库位）：" + cmd);
        }
        if (source.getLocationCode() != null && source.getLocationCode().equals(target.getLocationCode())) {
            throw new S1LedgerViolationException("同桶移库的源库位与目标库位相同：" + source.getLocationCode());
        }
        if (!eq(source.getWarehouseCode(), target.getWarehouseCode())
                || !eq(source.getCusCode(), target.getCusCode())
                || !eq(source.getGoodsId(), target.getGoodsId())
                || !eq(source.getGoodsBatch(), target.getGoodsBatch())
                || !eq(source.getProData(), target.getProData())
                || !eq(source.getPalletId(), target.getPalletId())
                || !eq(source.getStorageBucket(), target.getStorageBucket())) {
            throw new S1LedgerViolationException("同桶移库只允许换库位：仓库/货主/商品/批次/效期/托盘/桶必须一致，源 "
                    + source.toHumanKey() + " / 目标 " + target.toHumanKey());
        }
        S1LedgerResult out = postOne(derive(cmd, S1LedgerOp.LOCATION_MOVE_OUT, source, ":OUT"));
        S1LedgerResult in = postOne(derive(cmd, S1LedgerOp.LOCATION_MOVE_IN, target, ":IN"));
        boolean replayed = out.isReplayed() && in.isReplayed();
        LOG.info("同桶移库完成 {} → {} qty={} {}", source.getLocationCode(), target.getLocationCode(),
                cmd.getQty(), replayed ? "（重放）" : "");
        return replayed
                ? S1LedgerResult.replayed(out.getLedgerId(), cmd.getBizIdemKey())
                : S1LedgerResult.posted(out.getLedgerId(), cmd.getBizIdemKey());
    }

    private static S1LedgerCommand derive(S1LedgerCommand cmd, S1LedgerOp op, S1LotKey key, String suffix) {
        return S1LedgerCommand.builder()
                .op(op)
                .key(key)
                .qty(cmd.getQty())
                .baseUnit(cmd.getBaseUnit())
                .channelCode(cmd.getChannelCode())
                .counter(cmd.getCounter())
                .executionId(cmd.getExecutionId())
                .orderId(cmd.getOrderId())
                .operatorId(cmd.getOperatorId())
                .bizIdemKey(cmd.getBizIdemKey() + suffix)
                .build();
    }

    private static boolean eq(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private S1LedgerResult postOne(S1LedgerCommand cmd) {
        String operator = resolveOperator(cmd);
        int maxAttempts = Math.max(1, properties.getMaxOptimisticRetries());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            S1LedgerRecord existing = mapper.selectLedgerByBizKey(cmd.getBizIdemKey());
            if (existing != null) {
                LOG.debug("账本重放 bizIdemKey={} ledgerId={}", cmd.getBizIdemKey(), existing.getLedgerId());
                return S1LedgerResult.replayed(existing.getLedgerId(), cmd.getBizIdemKey());
            }

            S1LotBalanceRow current = mapper.selectForUpdate(cmd.getKey());
            existing = mapper.selectLedgerByBizKey(cmd.getBizIdemKey());
            if (existing != null) {
                return S1LedgerResult.replayed(existing.getLedgerId(), cmd.getBizIdemKey());
            }
            assertNotFrozen(current, cmd);

            S1LotBalanceRow next = S1LedgerPosting.apply(current, cmd);
            if (current == null) {
                try {
                    mapper.insertBalance(next);
                } catch (DuplicateKeyException ex) {
                    LOG.warn("并发建余额行，重试 attempt={} key={}", attempt, cmd.getKey().toHumanKey());
                    continue;
                }
            } else {
                next.setVersion(current.getVersion() + 1);
                int updated = mapper.updateByVersion(next, current.getVersion());
                if (updated == 0) {
                    LOG.warn("余额行版本冲突，重试 attempt={} key={}", attempt, cmd.getKey().toHumanKey());
                    continue;
                }
            }

            S1LedgerRecord record = S1LedgerRecord.of(cmd, operator);
            try {
                mapper.insertLedger(record);
            } catch (DuplicateKeyException ex) {
                // 余额已在本事务内改过，不能吞掉：整体回滚，让调用方按同一幂等键重试
                throw new S1LedgerViolationException(
                        "幂等键并发冲突，事务已整体回滚，请按同一 bizIdemKey 重试：" + cmd.getBizIdemKey(), ex);
            }
            LOG.info("账本记账成功 op={} key={} qty={} {} ledgerId={}",
                    cmd.getOp(), cmd.getKey().toHumanKey(), cmd.getQty(), cmd.getBaseUnit(),
                    record.getLedgerId());
            return S1LedgerResult.posted(record.getLedgerId(), cmd.getBizIdemKey());
        }
        throw new S1LedgerViolationException("记账并发冲突重试 " + maxAttempts + " 次仍未成功：" + cmd);
    }

    private String resolveOperator(S1LedgerCommand cmd) {
        String operator = cmd.getOperatorId();
        if (operator == null || operator.trim().isEmpty()) {
            return properties.getDefaultOperator();
        }
        return operator;
    }

    /**
     * <p>
     * fail-closed：冻结行（{@code reconcile_status=DRIFT_FROZEN}）拒绝记账。
     * </p>
     *
     * <p>
     * M2 冻结清单 §6.1 定的是「数量 0 容忍」——一旦对账发现偏移就冻结该余额行，
     * <b>账本必须停止写入</b>，否则冻结形同虚设：一边冻结一边还能加量，
     * 人工处置完的差异会被新的记账再次冲掉。
     * </p>
     *
     * <p>
     * 唯一的例外是 {@link S1LedgerOp#RECONCILE_FIX}：它是人工确认后的对冲流水，
     * 正是「处置冻结行」的唯一出口（由对账服务在人工确认后发起）。
     * </p>
     */
    private void assertNotFrozen(S1LotBalanceRow current, S1LedgerCommand cmd) {
        if (current == null || !S1ReconcileStatus.isFrozen(current.getReconcileStatus())) {
            return;
        }
        if (S1LedgerOp.RECONCILE_FIX == cmd.getOp()) {
            return;
        }
        throw new S1LedgerViolationException(
                "该余额行已冻结（reconcile_status=DRIFT_FROZEN），账本写入被拒绝，需人工处置并解冻后再写："
                        + cmd.getKey().toHumanKey());
    }
}
