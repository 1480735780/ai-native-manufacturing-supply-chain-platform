package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerCounter;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.TreeSet;

/**
 * <p>
 * 描述：TTL_RESTORE——把促销锁住的可用量还回去。
 * </p>
 *
 * <p>
 * F-067 加了 {@code locked_temp_qty}，但没有任何端点能减它。没有减法，任何一次促销锁都是
 * 永久占用：账本会显示「有货但永远锁着」，人只能去手工改库。本类补的就是这条逆向路径，
 * 与 {@code TTL_PROMO_LOCK} 成对存在。
 * </p>
 *
 * <p>
 * {@code reserved_high_qty} 不在本类的射程内——减预留是 {@code TTL_RELEASE} 的事，
 * 两个字段语义相反，绝不共用一个服务。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1TtlRestoreService {

    /** 动作码：票据里必须写这一个。 */
    public static final String ACTION_CODE = "TTL_RESTORE";

    /** 归还数量超过当前锁定量时的终结码。 */
    public static final String CODE_EXCEEDS_LOCKED = "TTL_RESTORE_EXCEEDS_LOCKED";

    private static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";

    private static final String STAGE_EXECUTED = "M3_EXECUTED";

    private final S1LedgerService ledgerService;

    private final boolean writeEnabled;

    public S1TtlRestoreService(S1LedgerService ledgerService,
                               @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.ledgerService = ledgerService;
        this.writeEnabled = writeEnabled;
    }

    public S1TtlRestoreVO restore(S1TtlRestoreRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("TTL_RESTORE 需要一次性执行票据：没有票据就没有这次归还");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        if (!writeEnabled) {
            return buildVo(request, claims, 0L, false, false, STAGE_DRY_RUN);
        }

        S1LedgerResult result;
        try {
            result = ledgerService.post(toCommand(request));
        } catch (S1LedgerViolationException violation) {
            if (mentionsLocked(violation)) {
                throw new S1TerminalFailureException(CODE_EXCEEDS_LOCKED,
                        "归还数量超过当前锁定量，补货或重新加锁前重试不会成功：" + violation.getMessage(), violation);
            }
            throw violation;
        }
        return buildVo(request, claims, result.getLedgerId(), result.isReplayed(), true, STAGE_EXECUTED);
    }

    /** 业务幂等键：一次执行的一步只归还一次。 */
    public static String bizKey(String executionId, Integer stepSeq) {
        return ACTION_CODE + ":" + executionId + ":" + stepSeq;
    }

    private S1LedgerCommand toCommand(S1TtlRestoreRequest request) {
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.TTL_RESTORE)
                .counter(S1LedgerCounter.LOCKED_TEMP)
                .key(S1LotKey.builder()
                        .warehouseCode(request.getWarehouse())
                        .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                        .locationCode(request.getLocationCode())
                        .palletId(orEmpty(request.getPalletId()))
                        .cusCode(request.getCusCode())
                        .goodsId(request.getGoodsId())
                        .goodsBatch(orEmpty(request.getGoodsBatch()))
                        .proData(orEmpty(request.getProData()))
                        .build())
                .qty(request.getQty())
                .baseUnit(request.getBaseUnit())
                .executionId(request.getExecutionId())
                .orderId(request.getExecutionId())
                .operatorId(ACTION_CODE)
                .bizIdemKey(bizKey(request.getExecutionId(), request.getStepSeq()))
                .build();
    }

    private void validate(S1TtlRestoreRequest request) {
        requireText(request.getWarehouse(), "warehouse");
        requireText(request.getExecutionId(), "executionId");
        requireText(request.getLocationCode(), "locationCode");
        requireText(request.getCusCode(), "cusCode");
        requireText(request.getGoodsId(), "goodsId");
        requireText(request.getBaseUnit(), "baseUnit");
        if (request.getStepSeq() == null) {
            throw new IllegalArgumentException("TTL_RESTORE 缺少 stepSeq");
        }
        if (request.getQty() == null || request.getQty().signum() <= 0) {
            throw new IllegalArgumentException("TTL_RESTORE 的 qty 必须大于 0");
        }
    }

    private void verifyClaimsScope(S1TtlRestoreRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden("票据动作码不匹配：期望 " + ACTION_CODE
                    + "，实际 " + claims.getActionCode());
        }
        if (claims.getWarehouse() != null && !claims.getWarehouse().trim().isEmpty()
                && !claims.getWarehouse().equals(request.getWarehouse())) {
            throw S1AuthorizationException.forbidden("仓库超出票据范围：" + request.getWarehouse());
        }
        if (claims.getCusCodes() != null && !claims.getCusCodes().isEmpty()
                && !new TreeSet<String>(claims.getCusCodes()).contains(request.getCusCode())) {
            throw S1AuthorizationException.forbidden("货主超出票据范围：" + request.getCusCode());
        }
    }

    private S1TtlRestoreVO buildVo(S1TtlRestoreRequest request, S1ExecGrantClaims claims, long ledgerId,
                                   boolean replayed, boolean executed, String stage) {
        S1TtlRestoreVO vo = new S1TtlRestoreVO();
        vo.setActionCode(ACTION_CODE);
        vo.setExecutionId(request.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setWarehouse(request.getWarehouse());
        vo.setIdempotencyKey(S1IdempotencyKeys.forwardKey(request.getExecutionId(), request.getStepSeq()));
        vo.setBaseUnit(request.getBaseUnit());
        vo.setReleasedQty(request.getQty().stripTrailingZeros().toPlainString());
        vo.setStage(stage);
        vo.setLedgerId(ledgerId);
        vo.setReplayed(replayed);
        vo.setExecuted(executed);
        vo.setDryRun(!executed);
        return vo;
    }

    private static boolean mentionsLocked(S1LedgerViolationException violation) {
        return violation.getMessage() != null && violation.getMessage().contains("locked_temp_qty");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("TTL_RESTORE 缺少必填字段：" + field);
        }
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
