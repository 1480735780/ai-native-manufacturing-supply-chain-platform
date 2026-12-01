package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerCounter;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.TreeSet;

/**
 * TTL_PROMO_LOCK：把可用量临时锁给促销，锁的是 {@code locked_temp_qty}。
 *
 * <p>为什么不复用 {@link S1TtlReleaseService}：释放减的是 {@code reserved_high_qty}，
 * 加锁加的是 {@code locked_temp_qty}。两个字段语义相反，合并成一个“调数量”的服务，
 * 迟早会出现“传错动作码把预留减掉”的线上事故。</p>
 *
 * <p>冻结闸不在这里：{@link S1LedgerService#post} 内部已经把冻结仓拒记写在唯一一处。
 * 本类重复判断只会制造第二个真相。</p>
 */
@Service
public class S1TtlPromoLockService {

    /** 动作码：票据里必须写这一个。 */
    public static final String ACTION_CODE = "TTL_PROMO_LOCK";

    private static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";

    private static final String STAGE_EXECUTED = "M3_EXECUTED";

    /** 可用量不足时的终结性错误码：补货之前重试多少次都一样。 */
    public static final String CODE_EXCEEDS_AVAILABLE = "TTL_PROMO_LOCK_EXCEEDS_AVAILABLE";

    private final S1LedgerService ledgerService;

    private final boolean writeEnabled;

    public S1TtlPromoLockService(S1LedgerService ledgerService,
                                 @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.ledgerService = ledgerService;
        this.writeEnabled = writeEnabled;
    }

    public S1TtlPromoLockVO lock(S1TtlPromoLockRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("TTL_PROMO_LOCK 需要一次性执行票据：没有票据就没有这次加锁");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        if (!writeEnabled) {
            return buildVo(request, claims, 0L, false, false, STAGE_DRY_RUN);
        }
        try {
            S1LedgerResult result = ledgerService.post(toCommand(request));
            return buildVo(request, claims, result.getLedgerId(), result.isReplayed(), true, STAGE_EXECUTED);
        } catch (S1LedgerViolationException violation) {
            if (mentionsAvailable(violation)) {
                throw new S1TerminalFailureException(CODE_EXCEEDS_AVAILABLE,
                        "可用量不足以加促销锁：" + violation.getMessage(), violation);
            }
            throw violation;
        }
    }

    /** 业务幂等键：一行流水只对应一次执行的一步。 */
    public static String bizKey(String executionId, Integer stepSeq) {
        return "TTL_PROMO_LOCK:" + executionId + ":" + stepSeq;
    }

    private S1LedgerCommand toCommand(S1TtlPromoLockRequest request) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(request.getWarehouse().trim())
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(request.getLocationCode().trim())
                .palletId(orEmpty(request.getPalletId()))
                .cusCode(request.getCusCode().trim())
                .goodsId(request.getGoodsId().trim())
                .goodsBatch(orEmpty(request.getGoodsBatch()))
                .proData(orEmpty(request.getProData()))
                .build();
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.LOCK)
                .counter(S1LedgerCounter.LOCKED_TEMP)
                .key(key)
                .qty(request.getQty())
                .baseUnit(request.getBaseUnit().trim())
                .executionId(request.getExecutionId().trim())
                .orderId(request.getExecutionId().trim())
                .operatorId(ACTION_CODE)
                .bizIdemKey(bizKey(request.getExecutionId().trim(), request.getStepSeq()))
                .build();
    }

    private void validate(S1TtlPromoLockRequest request) {
        requireText(request.getWarehouse(), "warehouse");
        requireText(request.getExecutionId(), "executionId");
        requireText(request.getLocationCode(), "locationCode");
        requireText(request.getCusCode(), "cusCode");
        requireText(request.getGoodsId(), "goodsId");
        requireText(request.getBaseUnit(), "baseUnit");
        if (request.getStepSeq() == null) {
            throw new IllegalArgumentException("TTL_PROMO_LOCK 缺少 stepSeq");
        }
        if (request.getQty() == null || request.getQty().signum() <= 0) {
            throw new IllegalArgumentException("TTL_PROMO_LOCK 的加锁数量必须大于 0：" + request.getQty());
        }
    }

    private void verifyClaimsScope(S1TtlPromoLockRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden("票据动作码不匹配：期望 " + ACTION_CODE
                    + "，实际 " + claims.getActionCode());
        }
        if (claims.getWarehouse() != null && !claims.getWarehouse().trim().isEmpty()
                && !claims.getWarehouse().equals(request.getWarehouse().trim())) {
            throw S1AuthorizationException.forbidden("仓库超出票据范围：" + request.getWarehouse());
        }
        if (claims.getCusCodes() != null && !claims.getCusCodes().isEmpty()
                && !new TreeSet<String>(claims.getCusCodes()).contains(request.getCusCode().trim())) {
            throw S1AuthorizationException.forbidden("货主超出票据范围：" + request.getCusCode());
        }
    }

    private S1TtlPromoLockVO buildVo(S1TtlPromoLockRequest request, S1ExecGrantClaims claims, long ledgerId,
                                     boolean replayed, boolean executed, String stage) {
        S1TtlPromoLockVO vo = new S1TtlPromoLockVO();
        vo.setActionCode(ACTION_CODE);
        vo.setExecutionId(request.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setWarehouse(request.getWarehouse());
        vo.setIdempotencyKey(S1IdempotencyKeys.forwardKey(request.getExecutionId(), request.getStepSeq()));
        vo.setBaseUnit(request.getBaseUnit());
        vo.setLockedQty(request.getQty().stripTrailingZeros().toPlainString());
        vo.setLedgerId(ledgerId);
        vo.setReplayed(replayed);
        vo.setExecuted(executed);
        vo.setDryRun(!executed);
        vo.setStage(stage);
        return vo;
    }

    private static boolean mentionsAvailable(S1LedgerViolationException violation) {
        String message = violation.getMessage();
        return message != null && message.contains("available_unallocated_qty");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("TTL_PROMO_LOCK 缺少必填字段：" + field);
        }
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
