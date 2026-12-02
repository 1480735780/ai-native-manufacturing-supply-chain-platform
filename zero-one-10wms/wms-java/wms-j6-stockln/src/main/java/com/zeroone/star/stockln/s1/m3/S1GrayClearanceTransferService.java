package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.TreeSet;

/**
 * 灰区清货转移（GRAY_CLEARANCE_TRANSFER）。
 *
 * <p>账本语义（会签 A1 之后）：同桶移库 {@code LOCATION_MOVE_OUT} 让源库位实物减少、
 * {@code LOCATION_MOVE_IN} 让目标库位实物增加，**两笔都不动占用/预留/锁定**。
 * 因此移库要求源行是"干净"的实物——带占用的货必须先释放占用再搬，
 * 否则占用会悬在旧库位上。两笔都在同一个事务里，第二笔失败则第一笔回滚。</p>
 */
@Service
public class S1GrayClearanceTransferService {

    public static final String ACTION_CODE = "GRAY_CLEARANCE_TRANSFER";
    public static final String BIZ_KEY_PREFIX = "GRAY_CLEARANCE_TRANSFER:";
    public static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";
    public static final String STAGE_EXECUTED = "M3_EXECUTED";
    public static final String CODE_EXCEEDS_PHYSICAL = "GRAY_CLEARANCE_TRANSFER_EXCEEDS_PHYSICAL";
    public static final String CODE_SAME_LOCATION = "GRAY_CLEARANCE_TRANSFER_SAME_LOCATION";

    private final S1LedgerService ledgerService;
    private final boolean writeEnabled;

    public S1GrayClearanceTransferService(
            S1LedgerService ledgerService,
            @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.ledgerService = ledgerService;
        this.writeEnabled = writeEnabled;
    }

    @Transactional(rollbackFor = Exception.class)
    public S1GrayClearanceTransferVO transfer(S1GrayClearanceTransferRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("GRAY_CLEARANCE_TRANSFER 需要 ExecGrant 票据");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        String forwardKey = S1IdempotencyKeys.forwardKey(request.getExecutionId(), request.getStepSeq());
        if (!writeEnabled) {
            return buildVo(request, claims, forwardKey, null, false, false, STAGE_DRY_RUN, BigDecimal.ZERO);
        }

        S1LedgerResult outResult;
        try {
            outResult = ledgerService.post(outCommand(request));
        } catch (S1LedgerViolationException ex) {
            if (mentionsPhysical(ex)) {
                throw new S1TerminalFailureException(CODE_EXCEEDS_PHYSICAL,
                        "源库位实物不足或占用不足，不能转移：" + ex.getMessage(), ex);
            }
            throw ex;
        }
        S1LedgerResult inResult = ledgerService.post(inCommand(request));

        boolean replayed = outResult.isReplayed() && inResult.isReplayed();
        return buildVo(request, claims, forwardKey, String.valueOf(outResult.getLedgerId()), replayed, true, STAGE_EXECUTED, request.getQty());
    }

    static void validate(S1GrayClearanceTransferRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        requireText(request.getWarehouse(), "仓库");
        requireText(request.getExecutionId(), "执行号");
        requireText(request.getFromLocationCode(), "源库位");
        requireText(request.getToLocationCode(), "目标库位");
        requireText(request.getCusCode(), "货主");
        requireText(request.getGoodsId(), "商品");
        requireText(request.getBaseUnit(), "基本单位");
        requireText(request.getReason(), "原因");
        if (request.getFromLocationCode().equals(request.getToLocationCode())) {
            throw new IllegalArgumentException(CODE_SAME_LOCATION + "：源库位与目标库位相同");
        }
        BigDecimal qty = request.getQty();
        if (qty == null || qty.signum() <= 0) {
            throw new IllegalArgumentException("转移数量必须大于 0");
        }
    }

    static void verifyClaimsScope(S1GrayClearanceTransferRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden("票据动作码不符：" + claims.getActionCode());
        }
        if (!request.getWarehouse().equals(claims.getWarehouse())) {
            throw S1AuthorizationException.forbidden("票据仓库范围不符：" + claims.getWarehouse());
        }
        List<String> cusCodes = claims.getCusCodes();
        if (cusCodes != null && !cusCodes.isEmpty()
                && !new TreeSet<>(cusCodes).contains(request.getCusCode())) {
            throw S1AuthorizationException.forbidden("票据货主范围不含：" + request.getCusCode());
        }
    }

    static S1LedgerCommand outCommand(S1GrayClearanceTransferRequest request) {
        return command(request, request.getFromLocationCode(), S1LedgerOp.LOCATION_MOVE_OUT, "out");
    }

    static S1LedgerCommand inCommand(S1GrayClearanceTransferRequest request) {
        return command(request, request.getToLocationCode(), S1LedgerOp.LOCATION_MOVE_IN, "in");
    }

    private static S1LedgerCommand command(S1GrayClearanceTransferRequest request, String location,
                                           S1LedgerOp op, String side) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(request.getWarehouse())
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(location)
                .palletId(request.getPalletId())
                .cusCode(request.getCusCode())
                .goodsId(request.getGoodsId())
                .goodsBatch(request.getGoodsBatch())
                .proData(request.getProData())
                .build();
        return S1LedgerCommand.builder()
                .op(op)
                .key(key)
                .qty(request.getQty())
                .baseUnit(request.getBaseUnit())
                .executionId(request.getExecutionId())
                .orderId(request.getExecutionId())
                .operatorId(ACTION_CODE)
                .bizIdemKey(bizKey(request.getExecutionId(), request.getStepSeq(), side))
                .build();
    }

    public static String bizKey(String executionId, Integer stepSeq, String side) {
        return BIZ_KEY_PREFIX + executionId + ":" + stepSeq + ":" + side;
    }

    static boolean mentionsPhysical(S1LedgerViolationException ex) {
        String message = ex.getMessage() == null ? "" : ex.getMessage();
        return message.contains("physical_qty") || message.contains("allocated_outbound_qty")
                || message.contains("占用合计");
    }

    private static String requireText(String value, String label) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(label + " 不能为空");
        }
        return value.trim();
    }

    private S1GrayClearanceTransferVO buildVo(S1GrayClearanceTransferRequest request, S1ExecGrantClaims claims,
                                              String forwardKey, String outLedgerId, boolean replayed,
                                              boolean executed, String stage, BigDecimal movedQty) {
        S1GrayClearanceTransferVO vo = new S1GrayClearanceTransferVO();
        vo.setActionCode(ACTION_CODE);
        vo.setExecutionId(request.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setWarehouse(request.getWarehouse());
        vo.setIdempotencyKey(forwardKey);
        vo.setBaseUnit(request.getBaseUnit());
        vo.setMovedQty(movedQty);
        vo.setFromLocationCode(request.getFromLocationCode());
        vo.setToLocationCode(request.getToLocationCode());
        vo.setStage(stage);
        vo.setLedgerId(outLedgerId);
        vo.setReplayed(replayed);
        vo.setExecuted(executed);
        vo.setDryRun(!executed);
        vo.setMessage(executed ? "已转移" : "演练：未写入账本");
        return vo;
    }
}
