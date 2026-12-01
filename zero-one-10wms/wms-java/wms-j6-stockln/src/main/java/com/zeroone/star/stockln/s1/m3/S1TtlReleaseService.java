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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.TreeSet;

/**
 * <p>
 * 描述：TTL_RELEASE —— 有效期到期时释放高门槛渠道预留（M3 首个 j6 侧真实写端点）。
 * </p>
 *
 * <p>
 * <b>为什么这一笔必须走账本：</b>有效期到期后货还在库里，但「已经许给某个渠道」的那部分
 * 额度必须收回来，否则可用量永远被占着，波次分配只能越分越少。释放量与预留量的关系是
 * <b>一条不变量</b>（{@code reserved_high_qty >= release_qty}），只有账本内核能保证——
 * 余额行在 {@code SELECT ... FOR UPDATE} 下算出 {@code reserved_high_qty - release_qty >= 0}，
 * 不满足就整笔回滚。
 * </p>
 *
 * <p>
 * <b>冻结闸不在这里：</b>{@link S1LedgerService#post} 自己会拒绝冻结仓（{@code reconcile_status}
 * 不是 {@code OK}）的记账，并允许 {@code RECONCILE_FIX} 这唯一例外。在服务里再查一次
 * 等于把同一条规则写两遍，两处迟早不一致。
 * </p>
 *
 * <p>
 * <b>默认 dry_run：</b>{@code s1.m3.write-enabled=false} 时仍然完整校验票据范围、
 * 拼出记账命令、算出释放量，但**不写账本**。改 true 是 M3 逐动作评审的放行动作，不是代码动作。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1TtlReleaseService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1TtlReleaseService.class);

    /** 动作码：同时用于票据验签与审计日志。 */
    public static final String ACTION_CODE = "TTL_RELEASE";

    /** 业务幂等键前缀：与流水表 {@code biz_idem_key} 一一对应。 */
    static final String BIZ_KEY_PREFIX = "TTL_RELEASE:";

    static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";
    static final String STAGE_EXECUTED = "M3_EXECUTED";

    static final String CODE_EXCEEDS_RESERVED = "TTL_RELEASE_EXCEEDS_RESERVED";

    private final S1LedgerService ledgerService;
    private final boolean writeEnabled;

    public S1TtlReleaseService(S1LedgerService ledgerService,
                               @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.ledgerService = ledgerService;
        this.writeEnabled = writeEnabled;
    }

    /**
     * 释放一笔高门槛预留。
     *
     * @param request 请求体（库位、批次、数量、单位）
     * @param claims  已验签票据；为 null 表示没有授权，一律拒绝
     * @return 结果视图；dry-run 时 {@code executed=false}
     */
    public S1TtlReleaseVO release(S1TtlReleaseRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("TTL_RELEASE 缺少已验签票据，拒绝执行");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        String bizKey = bizKey(request.getExecutionId(), request.getStepSeq());
        if (!writeEnabled) {
            LOGGER.info("[TTL_RELEASE] dry-run：仓库={}，执行={}，批次键={}，数量={} {}",
                    request.getWarehouse(), request.getExecutionId(), bizKey, request.getQty(), request.getBaseUnit());
            return buildVo(request, claims, bizKey, 0L, false, false, STAGE_DRY_RUN,
                    "M3 未放行（s1.m3.write-enabled=false），本次只演练不记账");
        }

        S1LedgerResult result;
        try {
            result = ledgerService.post(toCommand(request));
        } catch (S1LedgerViolationException violation) {
            if (mentionsReservedHigh(violation)) {
                throw new S1TerminalFailureException(CODE_EXCEEDS_RESERVED,
                        "释放数量超过当前预留量：" + violation.getMessage());
            }
            throw violation;
        }
        LOGGER.info("[TTL_RELEASE] 已记账：仓库={}，执行={}，流水={}，重放={}",
                request.getWarehouse(), request.getExecutionId(), result.getLedgerId(), result.isReplayed());
        return buildVo(request, claims, bizKey, result.getLedgerId(), result.isReplayed(), true, STAGE_EXECUTED,
                result.isReplayed() ? "该笔释放此前已记账，本次为重放" : "已释放预留");
    }

    /**
     * 拼装记账命令。与 PUTAWAY / ALLOCATE 的钩子同源：8 列主键、单位与数量不做任何兜底。
     *
     * @param request 已校验的请求
     * @return 账本命令
     */
    static S1LedgerCommand toCommand(S1TtlReleaseRequest request) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(request.getWarehouse())
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(request.getLocationCode())
                .palletId(orEmpty(request.getPalletId()))
                .cusCode(request.getCusCode())
                .goodsId(request.getGoodsId())
                .goodsBatch(orEmpty(request.getGoodsBatch()))
                .proData(orEmpty(request.getProData()))
                .build();
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.RESERVE_RELEASE)
                .counter(S1LedgerCounter.RESERVED_HIGH)
                .key(key)
                .qty(request.getQty())
                .baseUnit(request.getBaseUnit())
                .executionId(request.getExecutionId())
                .orderId(request.getExecutionId())
                .operatorId(ACTION_CODE)
                .bizIdemKey(bizKey(request.getExecutionId(), request.getStepSeq()))
                .build();
    }

    /** 业务幂等键：一次执行的同一步只释放一次。 */
    static String bizKey(String executionId, Integer stepSeq) {
        return BIZ_KEY_PREFIX + executionId + ":" + stepSeq;
    }

    static boolean mentionsReservedHigh(S1LedgerViolationException violation) {
        String message = violation.getMessage();
        return message != null && message.contains("reserved_high_qty");
    }

    private static void validate(S1TtlReleaseRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("TTL_RELEASE 请求体不能为空");
        }
        requireText(request.getWarehouse(), "仓库编码");
        requireText(request.getExecutionId(), "执行 ID");
        if (request.getStepSeq() == null) {
            throw new IllegalArgumentException("TTL_RELEASE 缺少 stepSeq");
        }
        requireText(request.getLocationCode(), "库位编码");
        requireText(request.getCusCode(), "货主编码");
        requireText(request.getGoodsId(), "商品编码");
        requireText(request.getBaseUnit(), "计量单位");
        BigDecimal qty = request.getQty();
        if (qty == null) {
            throw new IllegalArgumentException("TTL_RELEASE 缺少释放数量");
        }
        if (qty.signum() <= 0) {
            throw new IllegalArgumentException("释放数量必须大于 0：" + qty);
        }
    }

    private static void verifyClaimsScope(S1TtlReleaseRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden(
                    "票据动作码 " + claims.getActionCode() + " 与端点动作码 " + ACTION_CODE + " 不一致");
        }
        if (!request.getWarehouse().equals(claims.getWarehouse())) {
            throw S1AuthorizationException.forbidden(
                    "仓库 " + request.getWarehouse() + " 不在票据范围 " + claims.getWarehouse() + " 内");
        }
        List<String> cusCodes = claims.getCusCodes();
        if (cusCodes != null && !cusCodes.isEmpty() && !new TreeSet<String>(cusCodes).contains(request.getCusCode())) {
            throw S1AuthorizationException.forbidden(
                    "货主 " + request.getCusCode() + " 不在票据范围 " + cusCodes + " 内");
        }
    }

    private static S1TtlReleaseVO buildVo(S1TtlReleaseRequest request, S1ExecGrantClaims claims, String bizKey,
                                          long ledgerId, boolean replayed, boolean executed, String stage,
                                          String message) {
        S1TtlReleaseVO vo = new S1TtlReleaseVO();
        vo.setActionCode(ACTION_CODE);
        vo.setExecutionId(request.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setWarehouse(request.getWarehouse());
        vo.setIdempotencyKey(S1IdempotencyKeys.forwardKey(request.getExecutionId(), request.getStepSeq()));
        vo.setBaseUnit(request.getBaseUnit());
        vo.setReleasedQty(request.getQty().toPlainString());
        vo.setStage(stage);
        vo.setMessage(message + "（流水键 " + bizKey + "）");
        vo.setLedgerId(ledgerId);
        vo.setReplayed(replayed);
        vo.setExecuted(executed);
        vo.setDryRun(!executed);
        return vo;
    }

    private static void requireText(String value, String label) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("TTL_RELEASE 缺少" + label);
        }
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
