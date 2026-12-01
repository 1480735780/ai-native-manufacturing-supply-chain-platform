package com.zeroone.star.outgoodsmanage.s1.service;

import com.zeroone.star.outgoodsmanage.s1.dto.S1GrayHoldRequest;
import com.zeroone.star.outgoodsmanage.s1.vo.S1GrayHoldVO;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.event.S1CanonicalJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <p>
 * 描述：S1 灰区挂起受理服务（M1a 阶段只受理、不执行外部写）
 * </p>
 *
 * <p>
 * 为什么 M1a 只受理不执行：
 * 《S1 代码实施设计文档 v2.3-rc1》附录 D 明确「M1a 兜底（无外部写）」，
 * 挂起真实改写发运状态属于 M3 要逐动作安全评审后才放行的范围；
 * 因此本服务<b>不写任何业务主表，也不写 {@code wm_ops_state_event}</b>——
 * 写事件流水会让「最近事件数」信号失真，也会让审计看起来像是动作真的执行过了。
 * 受理结果通过 {@code accepted}/{@code executed} 两个字段如实区分。
 * </p>
 *
 * <p>
 * 为什么还要再比一次范围：
 * 切面已经比对过「请求范围 vs 票据范围」，这里再比一次是纵深防御：
 * 若将来端点被改成从别处取范围（例如从路径参数取），本层仍能挡住
 * 「票据授权 A 单、实际动 B 单」这类越权。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1GrayHoldService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1GrayHoldService.class);

    /** 动作码：与端点 {@code @S1HardAuthorize(execGrantAction = ...)} 保持一致 */
    public static final String ACTION_CODE = "GRAY_HOLD";

    /** M1a 阶段执行阶段标记：已受理但未执行外部写 */
    public static final String STAGE_NO_EXTERNAL_WRITE = "M1a_NO_EXTERNAL_WRITE";

    /** 允许被灰区挂起的实体类型（与 S1 出库快照已支持的实体类型保持一致） */
    private static final Set<String> SUPPORTED_ENTITY_TYPES =
            new HashSet<>(Arrays.asList("WM_OM_QM_I", "WM_TO_DOWN"));

    @Resource
    private UserHolder userHolder;

    /**
     * 受理一次灰区挂起请求。
     *
     * @param request 已通过鉴权与票据校验的请求
     * @param claims  切面验签后的票据；为空即视为无授权
     * @return 受理结果
     */
    public S1GrayHoldVO accept(S1GrayHoldRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            // fail-closed：没有经过切面验签的票据，一律拒绝，绝不按「有授权」放行。
            throw S1AuthorizationException.forbidden("S1 灰区挂起缺少已验签的 ExecGrant 授权");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        List<String> entityIds = normalized(request.getEntityIds());
        List<String> cusCodes = normalized(request.getCusCodes());
        String holdId = computeHoldId(request, cusCodes, entityIds);

        S1GrayHoldVO vo = new S1GrayHoldVO();
        vo.setActionCode(ACTION_CODE);
        vo.setWarehouse(request.getWarehouse());
        vo.setEntityType(request.getEntityType());
        vo.setEntityIds(entityIds);
        vo.setCusCodes(cusCodes);
        vo.setHoldId(holdId);
        vo.setAccepted(Boolean.TRUE);
        vo.setExecuted(Boolean.FALSE);
        vo.setStage(STAGE_NO_EXTERNAL_WRITE);
        vo.setReason(request.getReason());
        vo.setExecutionId(claims.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setMessage("已受理：M1a 阶段不执行外部写，真实挂起随 M3 逐动作安全评审放行");

        LOGGER.info("[S1GrayHold] 已受理灰区挂起：warehouse={}, entityType={}, entityIds={}, "
                        + "executionId={}, jti={}, operator={}, executed=false",
                request.getWarehouse(), request.getEntityType(), entityIds,
                claims.getExecutionId(), claims.getJti(), currentOperator());
        return vo;
    }

    private void validate(S1GrayHoldRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("S1 灰区挂起请求不能为空");
        }
        if (!StringUtils.hasText(request.getWarehouse())) {
            throw new IllegalArgumentException("S1 灰区挂起缺少仓库");
        }
        if (!StringUtils.hasText(request.getEntityType())
                || !SUPPORTED_ENTITY_TYPES.contains(request.getEntityType())) {
            throw new IllegalArgumentException(
                    "S1 灰区挂起实体类型不在支持范围：" + request.getEntityType());
        }
        if (request.getEntityIds() == null || request.getEntityIds().isEmpty()) {
            throw new IllegalArgumentException("S1 灰区挂起缺少受影响实体主键");
        }
        if (request.getCusCodes() == null) {
            throw new IllegalArgumentException("S1 灰区挂起缺少货主范围");
        }
        if (!StringUtils.hasText(request.getReason())) {
            throw new IllegalArgumentException("S1 灰区挂起缺少原因，挂起必须可回放审计");
        }
    }

    /**
     * 纵深防御：再次确认票据的范围与本次请求一致。
     */
    private void verifyClaimsScope(S1GrayHoldRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden(
                    "S1 ExecGrant 动作码与端点声明不一致：" + claims.getActionCode());
        }
        if (!request.getWarehouse().equals(claims.getWarehouse())) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 仓库范围与请求不一致");
        }
        if (!new TreeSet<>(normalized(request.getCusCodes()))
                .equals(new TreeSet<>(normalized(claims.getCusCodes())))) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 货主范围与请求不一致");
        }
        if (!new TreeSet<>(normalized(request.getEntityIds()))
                .equals(new TreeSet<>(normalized(claims.getEntityIds())))) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 实体范围与请求不一致");
        }
    }

    /**
     * 计算挂起单号：目标范围的稳定哈希。
     * <p>用仓库 + 货主 + 实体主键 + 实体类型四要素，
     * 避免「同主键不同实体类型」撞成同一个挂起单号（M3 对账时的幂等键）。</p>
     */
    private String computeHoldId(S1GrayHoldRequest request, List<String> cusCodes,
                                 List<String> entityIds) {
        TreeMap<String, Object> scope = new TreeMap<>();
        scope.put("warehouse", request.getWarehouse());
        scope.put("cusCodes", cusCodes);
        scope.put("entityIds", entityIds);
        scope.put("entityType", request.getEntityType());
        return S1CanonicalJson.sha256Hex(S1CanonicalJson.canonicalize(scope));
    }

    /**
     * 排序去重后的编码列表；null 视为空集合，保证哈希与比对口径一致。
     */
    private List<String> normalized(Collection<String> values) {
        if (values == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(new TreeSet<>(values));
    }

    private String currentOperator() {
        try {
            UserDTO currentUser = userHolder.getCurrentUser();
            return currentUser == null ? "unknown" : currentUser.getUsername();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
