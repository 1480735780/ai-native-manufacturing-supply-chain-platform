package com.zeroone.star.outgoodsmanage.s1.exec;

import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCallRequest;
import com.zeroone.star.outgoodsmanage.s1.dto.S1OutsourceCompensateRequest;
import com.zeroone.star.outgoodsmanage.s1.mapper.S1OutsourceDispatchMapper;
import com.zeroone.star.outgoodsmanage.s1.vo.S1OutsourceCallVO;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.event.S1CanonicalJson;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyContext;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyCoordinator;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <p>
 * 描述：S1 外包派工（M3 首个真实写端点）与它的补偿
 * </p>
 *
 * <p>
 * 为什么用 OUTSOURCE_CALL 做 M3 的第一个写端点：设计文档 §6.5 把它明确划给
 * {@code wms-j7-outgoodsmanage} 且「不动 C++ 计费」，落点是本侧新表
 * {@code s1_outsource_dispatch}。写它不需要猜任何 legacy 业务表的状态值语义
 * （GRAY_HOLD 要猜 {@code wm_om_notice_h} / {@code wm_to_down_goods} 的挂起状态取值），
 * 而补偿就是一条 {@code DISPATCHED → CANCELLED} 的可逆更新。
 * 换句话说：这个动作的<b>失败后果有界</b>，适合当第一个被协议测试打穿靶子。
 * </p>
 *
 * <p>
 * 三个必须由本类保证、切面保证不了的语义：
 * </p>
 * <ol>
 *     <li><b>fail-closed</b>：拿不到已验签的票据（{@code claims == null}）一律拒绝，
 *     不按「内部调用所以放行」处理。</li>
 *     <li><b>范围纵深防御</b>：切面已经比过票据与请求，这里再比一次，
 *     防的是将来端点改成从别处取范围（例如从路径参数）。</li>
 *     <li><b>状态条件补偿</b>：补偿是 {@code WHERE status='DISPATCHED'} 的条件更新，
 *     不是按主键直接改。受影响 0 行时分两种情况——本来就已 CANCELLED 视为幂等成功，
 *     其它状态一律终态失败，绝不硬改。</li>
 * </ol>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1OutsourceCallService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1OutsourceCallService.class);

    /** 动作码：与端点 {@code @S1HardAuthorize(execGrantAction = ...)} 保持一致。 */
    public static final String ACTION_CODE = "OUTSOURCE_CALL";

    /** 派工单号前缀（+ 36 位哈希 = 40，与 {@code dispatch_id VARCHAR(40)} 对齐）。 */
    public static final String DISPATCH_ID_PREFIX = "OSD-";

    public static final String STATUS_DISPATCHED = "DISPATCHED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    /** dry_run 分支的展示态：只表示「计划成立」，不代表表里有一行。 */
    public static final String STATUS_PLANNED = "PLANNED";

    public static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";
    public static final String STAGE_EXECUTED = "M3_EXECUTED";

    /** 幂等键里 {@code dispatch_id} 哈希取的字符数。 */
    private static final int DISPATCH_ID_HASH_LENGTH = 36;

    @Resource
    private S1OutsourceDispatchMapper dispatchMapper;

    @Resource
    private S1M3Properties m3Properties;

    /** 幂等编排器：补偿时用它拿到门闩，把正向记录置 {@code COMPENSATED}。 */
    @Resource
    private S1IdempotencyCoordinator idempotencyCoordinator;

    /**
     * 派工（正向）。
     *
     * @param request 已通过切面验签的请求；同时是范围与幂等两份契约的载体
     * @param claims  切面验签后的票据；为空即视为无授权
     * @return 派工结果
     */
    public S1OutsourceCallVO dispatch(S1OutsourceCallRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("S1 外包派工缺少已验签的 ExecGrant 授权");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        BigDecimal estimatedCost = computeEstimatedCost(request);
        String dispatchId = computeDispatchId(request, claims);
        S1IdempotencyContext context = S1IdempotencyContext.current();
        String idempotencyKey = context == null ? null : context.getIdempotencyKey();

        if (!m3Properties.isLiveAllowed(ACTION_CODE)) {
            LOGGER.info("[S1Outsource] dry_run 受理：mode={}, warehouse={}, waveId={}, executionId={}, jti={}, dispatchId={}",
                    m3Properties.describeMode(ACTION_CODE),
                    request.getWarehouse(), request.getWaveId(), claims.getExecutionId(),
                    claims.getJti(), dispatchId);
            return buildVo(request, claims, dispatchId, estimatedCost, STATUS_PLANNED,
                    Boolean.FALSE, Boolean.TRUE, STAGE_DRY_RUN, idempotencyKey,
                    "已受理：" + m3Properties.describeMode(ACTION_CODE) + "，未写任何业务表");
        }

        S1OutsourceDispatchRow row = new S1OutsourceDispatchRow();
        row.setDispatchId(dispatchId);
        row.setExecutionId(claims.getExecutionId());
        row.setWarehouseCode(request.getWarehouse());
        row.setWaveId(request.getWaveId());
        row.setHeadcount(request.getHeadcount());
        row.setDurationHours(request.getDurationHours());
        row.setUnitPrice(request.getUnitPrice());
        row.setEstimatedCost(estimatedCost);
        row.setStatus(STATUS_DISPATCHED);
        row.setCreatedBy(resolveActor(context));
        try {
            dispatchMapper.insert(row);
        } catch (DuplicateKeyException e) {
            // 两个唯一键都可能撞：uk_outsource_exec（同一次执行重复派工）
            // 或 dispatch_id 主键（同一范围重复派工）。两种都不是可重试状态。
            S1OutsourceDispatchRow existing =
                    dispatchMapper.selectByExecutionId(claims.getExecutionId());
            throw new S1TerminalFailureException("OUTSOURCE_ALREADY_DISPATCHED",
                    "该执行已存在派工记录，拒绝重复派工：executionId=" + claims.getExecutionId()
                            + (existing == null ? "" : "，dispatchId=" + existing.getDispatchId()
                            + "，status=" + existing.getStatus()), e);
        }

        LOGGER.info("[S1Outsource] 已派工：dispatchId={}, executionId={}, waveId={}, headcount={}, cost={}",
                dispatchId, claims.getExecutionId(), request.getWaveId(),
                request.getHeadcount(), estimatedCost);
        return buildVo(request, claims, dispatchId, estimatedCost, STATUS_DISPATCHED,
                Boolean.TRUE, Boolean.FALSE, STAGE_EXECUTED, idempotencyKey, "已派工并落库");
    }

    /**
     * 补偿（撤销一张仍在途的派工）。
     *
     * @param request 补偿请求
     * @param claims  切面验签后的票据
     * @return 补偿结果；{@code executed=false} 表示本次没有真正改状态（dry_run，或本就已经撤销）
     */
    public S1OutsourceCallVO compensate(S1OutsourceCompensateRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("S1 外包派工补偿缺少已验签的 ExecGrant 授权");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        S1IdempotencyContext context = S1IdempotencyContext.current();
        String idempotencyKey = context == null ? null : context.getIdempotencyKey();

        if (!m3Properties.isLiveAllowed(ACTION_CODE)) {
            LOGGER.info("[S1Outsource] dry_run 补偿受理：mode={}, dispatchId={}, executionId={}, jti={}",
                    m3Properties.describeMode(ACTION_CODE),
                    request.getDispatchId(), claims.getExecutionId(), claims.getJti());
            return buildCompensationVo(request, claims, STATUS_PLANNED, Boolean.FALSE, Boolean.TRUE,
                    STAGE_DRY_RUN, idempotencyKey,
                    "已受理：" + m3Properties.describeMode(ACTION_CODE) + "，未撤销任何派工");
        }
        S1OutsourceDispatchRow existing = dispatchMapper.selectByDispatchId(request.getDispatchId());
        if (existing == null) {
            // 派工单不存在 ⇒ 无从补偿。这是不可重试的判定：重试一万次也不会出现。
            throw new S1TerminalFailureException("OUTSOURCE_DISPATCH_NOT_FOUND",
                    "待补偿的派工单不存在：dispatchId=" + request.getDispatchId());
        }
        if (!request.getWarehouse().equals(existing.getWarehouseCode())) {
            throw S1AuthorizationException.forbidden(
                    "派工单不属于本次授权仓库：dispatchId=" + request.getDispatchId()
                            + "，单据仓库=" + existing.getWarehouseCode());
        }

        int affected = dispatchMapper.cancel(request.getDispatchId());
        boolean executed;
        if (affected == 1) {
            executed = true;
        } else if (STATUS_CANCELLED.equals(existing.getStatus())) {
            // 已经撤销过：幂等成功，不当失败。
            executed = false;
        } else {
            throw new S1TerminalFailureException("OUTSOURCE_DISPATCH_NOT_CANCELLABLE",
                    "派工单当前状态不可撤销：dispatchId=" + request.getDispatchId()
                            + "，status=" + existing.getStatus());
        }

        markForwardCompensated(claims, request.getStepSeq());

        LOGGER.info("[S1Outsource] 已补偿：dispatchId={}, executionId={}, affected={}",
                request.getDispatchId(), claims.getExecutionId(), affected);
        return buildCompensationVo(request, claims, STATUS_CANCELLED, executed, Boolean.FALSE,
                STAGE_EXECUTED, idempotencyKey,
                executed ? "已撤销派工并把正向幂等记录置 COMPENSATED"
                        : "派工此前已撤销，本次按幂等成功返回");
    }

    /**
     * 把正向幂等记录同步置 {@code COMPENSATED}（设计文档 §6.3：补偿事务内同步完成）。
     *
     * <p>必须与本方法的撤销更新在<b>同一个事务</b>里：切面的 TransactionTemplate
     * 包住整个业务调用，因此这里不需要自己开事务。</p>
     *
     * <p>正向记录不存在（例如这次派工当初走的是 dry_run、或早先已补偿过）不是错误：
     * {@code markCompensated} 返回 false，只记一条 WARN。若在这里抛异常，
     * 一次合法的补偿就会因为「很久以前没有正向记录」而永远失败。</p>
     */
    private void markForwardCompensated(S1ExecGrantClaims claims, Integer stepSeq) {
        if (stepSeq == null) {
            return;
        }
        String forwardKey = S1IdempotencyKeys.forwardKey(claims.getExecutionId(), stepSeq);
        if (idempotencyCoordinator == null) {
            LOGGER.warn("[S1Outsource] 补偿缺少幂等门闩，未回写正向记录：forwardKey={}", forwardKey);
            return;
        }
        boolean marked = idempotencyCoordinator.getGate().markCompensated(forwardKey);
        if (!marked) {
            LOGGER.warn("[S1Outsource] 正向幂等记录未置 COMPENSATED（不存在或非 SUCCEEDED）：forwardKey={}",
                    forwardKey);
        }
    }

    private BigDecimal computeEstimatedCost(S1OutsourceCallRequest request) {
        return request.getUnitPrice()
                .multiply(BigDecimal.valueOf(request.getHeadcount().longValue()))
                .multiply(request.getDurationHours())
                .setScale(2, BigDecimal.ROUND_HALF_UP);
    }

    /**
     * 派工单号 = 前缀 + 目标范围稳定哈希前 36 位。
     * <p>用哈希而不是序列号：同一笔派工在任何重试里算出的单号都一样，
     * 撞主键时能立刻看出「是同一笔重复提交」。范围里带 executionId，
     * 保证不同执行即使波次相同也不会共用单号。</p>
     */
    private String computeDispatchId(S1OutsourceCallRequest request, S1ExecGrantClaims claims) {
        TreeMap<String, Object> scope = new TreeMap<>();
        scope.put("executionId", claims.getExecutionId());
        scope.put("warehouse", request.getWarehouse());
        scope.put("waveId", request.getWaveId());
        scope.put("entityIds", normalized(request.getEntityIds()));
        scope.put("cusCodes", normalized(request.getCusCodes()));
        String hash = S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(scope));
        return DISPATCH_ID_PREFIX + hash.substring(0, DISPATCH_ID_HASH_LENGTH);
    }

    private void validate(S1OutsourceCallRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("S1 外包派工请求不能为空");
        }
        validateScope(request.getWarehouse(), request.getCusCodes(), request.getEntityIds());
        if (!StringUtils.hasText(request.getWaveId())) {
            throw new IllegalArgumentException("S1 外包派工缺少波次号");
        }
        if (request.getHeadcount() == null || request.getHeadcount() <= 0) {
            throw new IllegalArgumentException("S1 外包派工人数必须为正数");
        }
        if (request.getHeadcount() > m3Properties.getMaxHeadcount()) {
            throw new IllegalArgumentException("S1 外包派工人数超过上限 "
                    + m3Properties.getMaxHeadcount() + "：" + request.getHeadcount());
        }
        if (request.getDurationHours() == null
                || request.getDurationHours().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("S1 外包派工时长必须为正数");
        }
        if (request.getDurationHours().compareTo(m3Properties.getMaxDurationHours()) > 0) {
            throw new IllegalArgumentException("S1 外包派工时长超过上限 "
                    + m3Properties.getMaxDurationHours() + "：" + request.getDurationHours());
        }
        if (request.getUnitPrice() == null || request.getUnitPrice().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("S1 外包派工单价必须为正数");
        }
        if (request.getUnitPrice().compareTo(m3Properties.getMaxUnitPrice()) > 0) {
            throw new IllegalArgumentException("S1 外包派工单价超过上限 "
                    + m3Properties.getMaxUnitPrice() + "：" + request.getUnitPrice());
        }
        if (!StringUtils.hasText(request.getReason())) {
            throw new IllegalArgumentException("S1 外包派工缺少原因，派工必须可回放审计");
        }
    }

    private void validate(S1OutsourceCompensateRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("S1 外包派工补偿请求不能为空");
        }
        validateScope(request.getWarehouse(), request.getCusCodes(), request.getEntityIds());
        if (!StringUtils.hasText(request.getDispatchId())) {
            throw new IllegalArgumentException("S1 外包派工补偿缺少派工单号");
        }
        if (!StringUtils.hasText(request.getReason())) {
            throw new IllegalArgumentException("S1 外包派工补偿缺少原因，撤销必须可回放审计");
        }
    }

    private void validateScope(String warehouse, List<String> cusCodes, List<String> entityIds) {
        if (!StringUtils.hasText(warehouse)) {
            throw new IllegalArgumentException("S1 外包派工缺少仓库");
        }
        if (cusCodes == null) {
            throw new IllegalArgumentException("S1 外包派工缺少货主范围");
        }
        if (entityIds == null || entityIds.isEmpty()) {
            throw new IllegalArgumentException("S1 外包派工缺少受影响实体主键");
        }
    }

    private void verifyClaimsScope(S1OutsourceCallRequest request, S1ExecGrantClaims claims) {
        verifyClaimsScope(request.getWarehouse(), request.getCusCodes(), request.getEntityIds(), claims);
    }

    private void verifyClaimsScope(S1OutsourceCompensateRequest request, S1ExecGrantClaims claims) {
        verifyClaimsScope(request.getWarehouse(), request.getCusCodes(), request.getEntityIds(), claims);
    }

    /**
     * 纵深防御：再次确认票据的范围与本次请求一致。
     * <p>切面已经比过一次，这里比的是「业务层看到的范围」与「票据里的范围」，
     * 防的是将来端点改了取范围的来源。</p>
     */
    private void verifyClaimsScope(String warehouse, List<String> cusCodes, List<String> entityIds,
                                   S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden(
                    "S1 ExecGrant 动作码与端点声明不一致：" + claims.getActionCode());
        }
        if (!warehouse.equals(claims.getWarehouse())) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 仓库范围与请求不一致");
        }
        if (!new TreeSet<>(normalized(cusCodes)).equals(new TreeSet<>(normalized(claims.getCusCodes())))) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 货主范围与请求不一致");
        }
        if (!new TreeSet<>(normalized(entityIds)).equals(new TreeSet<>(normalized(claims.getEntityIds())))) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 实体范围与请求不一致");
        }
    }

    private S1OutsourceCallVO buildVo(S1OutsourceCallRequest request, S1ExecGrantClaims claims,
                                      String dispatchId, BigDecimal estimatedCost, String status,
                                      Boolean executed, Boolean dryRun, String stage,
                                      String idempotencyKey, String message) {
        S1OutsourceCallVO vo = new S1OutsourceCallVO();
        vo.setActionCode(ACTION_CODE);
        vo.setWarehouse(request.getWarehouse());
        vo.setWaveId(request.getWaveId());
        vo.setDispatchId(dispatchId);
        vo.setExecutionId(claims.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setHeadcount(request.getHeadcount());
        vo.setDurationHours(request.getDurationHours());
        vo.setUnitPrice(request.getUnitPrice());
        vo.setEstimatedCost(estimatedCost);
        vo.setStatus(status);
        vo.setAccepted(Boolean.TRUE);
        vo.setExecuted(executed);
        vo.setDryRun(dryRun);
        vo.setStage(stage);
        vo.setIdempotencyKey(idempotencyKey);
        vo.setMessage(message);
        return vo;
    }

    private S1OutsourceCallVO buildCompensationVo(S1OutsourceCompensateRequest request,
                                                  S1ExecGrantClaims claims, String status,
                                                  Boolean executed, Boolean dryRun, String stage,
                                                  String idempotencyKey, String message) {
        S1OutsourceCallVO vo = new S1OutsourceCallVO();
        vo.setActionCode(ACTION_CODE);
        vo.setWarehouse(request.getWarehouse());
        vo.setDispatchId(request.getDispatchId());
        vo.setExecutionId(claims.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setStatus(status);
        vo.setAccepted(Boolean.TRUE);
        vo.setExecuted(executed);
        vo.setDryRun(dryRun);
        vo.setStage(stage);
        vo.setIdempotencyKey(idempotencyKey);
        vo.setMessage(message);
        return vo;
    }

    /**
     * 操作人写进 {@code created_by}：优先取幂等上下文里的 actor（切面解析过的人账号），
     * 服务令牌场景拿不到人账号则记 {@code SYSTEM_AUTO}——空串会让事后追责断链。
     */
    private String resolveActor(S1IdempotencyContext context) {
        if (context != null && StringUtils.hasText(context.getActorId())) {
            return context.getActorId();
        }
        return "SYSTEM_AUTO";
    }

    private List<String> normalized(Collection<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(new TreeSet<>(values));
    }

    /** 供测试与排障使用：当前开关是否允许真写。 */
    public boolean isWriteEnabled() {
        return m3Properties.isWriteEnabled();
    }

    /** 供测试断言：本次请求体的业务指纹（与幂等门闩算出的 request_hash 同源）。 */
    public static Map<String, Object> scopeOf(S1OutsourceCallRequest request) {
        return request.idempotencyScope();
    }
}
