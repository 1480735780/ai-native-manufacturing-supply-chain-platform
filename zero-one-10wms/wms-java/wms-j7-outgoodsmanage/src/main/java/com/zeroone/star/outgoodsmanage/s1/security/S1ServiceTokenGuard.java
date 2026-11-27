package com.zeroone.star.outgoodsmanage.s1.security;

import cn.hutool.core.convert.Convert;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import com.zeroone.star.project.components.jwt.JwtComponent;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.event.S1EventProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <p>
 * 描述：S1 只读数据面（{@code GET /outbound/s1/ops-snapshot}）的调用方强校验（M0）
 * </p>
 *
 * <p>
 * 为什么 M0 就要做，而不是等 M1a 的 {@code S1ExecGrantVerifier}：
 * 该端点会被 wms-agent 用<b>服务令牌</b>拉取，它是巡检的唯一数据来源；
 * 如果只靠网关的 {@code service-token-paths} 精确白名单，那么任何一枚服务令牌
 * （包括未来的写槽令牌）都能读到任意仓的水位，仓库范围形同虚设。
 * 因此这里独立做两道校验，且不依赖 M1a 的授权票据：
 * </p>
 *
 * <ol>
 *   <li><b>类型校验</b>：验签通过后必须能识别出调用方类型。服务令牌要求
 *       {@code token_use} 等于约定值（默认 {@code agent_service}）；人类令牌要求
 *       {@code authorities} 命中约定的人类角色（默认 {@code insp_read}）。两者都不满足即 403。</li>
 *   <li><b>仓库范围校验</b>：服务令牌必须带非空 {@code warehouse_scope} 且包含本次请求的仓库；
 *       人类令牌没有范围声明，只允许读部署仓（{@code s1.event.warehouse}）——
 *       多仓实例化后排期随 M1a 的范围表一起放开，此处不假装支持。</li>
 * </ol>
 *
 * <p>
 * <b>验签口径</b>：直接复用 {@link JwtComponent#defaultRsaVerify(String)}（与
 * {@link UserHolder} 同一把 {@code classpath:public.pem}），不信任任何请求头里的用户 JSON。
 * 网关虽然已经验过一次签，但下游不能把「网关已经验过」当作授权依据——
 * 网关的 {@code unregistered-allow-paths} / audit 模式都可能放行到本服务。
 * </p>
 *
 * <p>
 * <b>为什么不用 {@code UserHolder.getCurrentUser()} 取角色</b>：它在拿不到
 * {@code user} 头时会回落验签，但返回的 {@code UserDTO} 丢掉了 {@code token_use} 与
 * {@code warehouse_scope} 两个声明，无法支撑上面的范围校验。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1ServiceTokenGuard {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1ServiceTokenGuard.class);

    private static final String CLAIM_TOKEN_USE = "token_use";
    private static final String CLAIM_WAREHOUSE_SCOPE = "warehouse_scope";
    private static final String CLAIM_AUTHORITIES = "authorities";
    private static final String CLAIM_USER_NAME = "user_name";
    private static final String CLAIM_SUB = "sub";

    private static final String DEFAULT_WAREHOUSE = "W01";

    private final UserHolder userHolder;
    private final JwtComponent jwtComponent;
    private final S1EventProperties eventProperties;

    /** 约定为服务令牌的 {@code token_use} 值，与网关 {@code service-token-value} 保持一致。 */
    private final String expectedTokenUse;

    /** 允许读取水位的付人类角色（小写比较，逗号分隔）。 */
    private final List<String> humanRoles;

    public S1ServiceTokenGuard(UserHolder userHolder,
                               JwtComponent jwtComponent,
                               S1EventProperties eventProperties,
                               @Value("${s1.service-token.token-use:agent_service}") String expectedTokenUse,
                               @Value("${s1.snapshot.human-roles:insp_read}") String humanRoles) {
        this.userHolder = userHolder;
        this.jwtComponent = jwtComponent;
        this.eventProperties = eventProperties;
        this.expectedTokenUse = StrUtil.isBlank(expectedTokenUse) ? "agent_service" : expectedTokenUse.trim();
        this.humanRoles = parseRoles(humanRoles);
    }

    /**
     * 校验本次请求是否有权读取该仓的作业水位。
     *
     * @param requestedWarehouseCode 请求参数指定的仓库；为空时回落到 {@code s1.event.warehouse}
     * @return 解析结果（含实际生效仓库）
     * @throws S1AuthorizationException 未登录 / 凭证无效（401），或类型、仓库范围不符（403）
     */
    public S1ServiceTokenScope verify(String requestedWarehouseCode) {
        String token = userHolder.getCurrentToken();
        if (StrUtil.isBlank(token)) {
            throw S1AuthorizationException.unauthenticated("缺少 Authorization: Bearer 凭证");
        }

        JSONObject claims;
        try {
            claims = new JSONObject(jwtComponent.defaultRsaVerify(token));
        } catch (Exception e) {
            LOGGER.debug("s1 snapshot: jwt verify failed, reason={}", e.getClass().getSimpleName());
            throw S1AuthorizationException.unauthenticated("凭证无效或已过期");
        }

        String resolvedWarehouse = resolveWarehouse(requestedWarehouseCode);
        String subject = firstNonBlank(claims.getStr(CLAIM_USER_NAME), claims.getStr(CLAIM_SUB));
        String tokenUse = claims.getStr(CLAIM_TOKEN_USE);

        if (StrUtil.isNotBlank(tokenUse) && expectedTokenUse.equals(tokenUse)) {
            List<String> scope = toList(claims.get(CLAIM_WAREHOUSE_SCOPE));
            if (scope.isEmpty()) {
                // 不带范围声明就不给读：否则「有令牌即可读全仓」与其说是校验，不如说是摆设
                throw S1AuthorizationException.forbidden(
                        "服务令牌缺少仓库范围声明（warehouse_scope），拒绝读取 S1 作业水位");
            }
            if (!containsIgnoreCase(scope, resolvedWarehouse)) {
                throw S1AuthorizationException.forbidden("超出服务令牌仓库范围：请求 " + resolvedWarehouse
                        + "，令牌范围 " + scope);
            }
            return S1ServiceTokenScope.builder()
                    .subject(subject)
                    .tokenUse(tokenUse)
                    .serviceToken(true)
                    .warehouses(scope)
                    .resolvedWarehouse(resolvedWarehouse)
                    .roles(Collections.<String>emptyList())
                    .build();
        }

        // 人类令牌分支：这里的角色校验是纵深防御，网关已按 AUTH:RESOURCE_ROLES 校过一遍
        List<String> roles = toList(claims.get(CLAIM_AUTHORITIES));
        if (!matchAnyRole(roles)) {
            throw S1AuthorizationException.forbidden("当前用户角色 " + roles
                    + " 不属于允许读取 S1 作业水位的角色 " + humanRoles);
        }
        String deploymentWarehouse = deploymentWarehouse();
        if (!deploymentWarehouse.equalsIgnoreCase(resolvedWarehouse)) {
            // 人类令牌没有仓库范围声明，无法证明其有权读别的仓；宁可拒绝也不猜
            throw S1AuthorizationException.forbidden("人类账号仅允许读取本仓（" + deploymentWarehouse
                    + "）作业水位，收到：" + resolvedWarehouse);
        }
        return S1ServiceTokenScope.builder()
                .subject(subject)
                .tokenUse(tokenUse)
                .serviceToken(false)
                .warehouses(Collections.<String>emptyList())
                .resolvedWarehouse(resolvedWarehouse)
                .roles(roles)
                .build();
    }

    private String resolveWarehouse(String requestedWarehouseCode) {
        String trimmed = StrUtil.trimToNull(requestedWarehouseCode);
        return trimmed == null ? deploymentWarehouse() : trimmed;
    }

    private String deploymentWarehouse() {
        String configured = eventProperties.getWarehouse();
        return StrUtil.isBlank(configured) ? DEFAULT_WAREHOUSE : configured.trim();
    }

    private boolean matchAnyRole(List<String> roles) {
        for (String required : humanRoles) {
            if (containsIgnoreCase(roles, required)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsIgnoreCase(List<String> candidates, String expected) {
        if (candidates == null || expected == null) {
            return false;
        }
        for (String candidate : candidates) {
            if (candidate != null && expected.trim().equalsIgnoreCase(candidate.trim())) {
                return true;
            }
        }
        return false;
    }

    private List<String> toList(Object raw) {
        if (raw == null) {
            return Collections.emptyList();
        }
        List<String> values;
        try {
            values = Convert.toList(String.class, raw);
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        if (values == null) {
            return Collections.emptyList();
        }
        List<String> cleaned = new ArrayList<>(values.size());
        for (String value : values) {
            if (StrUtil.isNotBlank(value)) {
                cleaned.add(value.trim());
            }
        }
        return cleaned;
    }

    private List<String> parseRoles(String raw) {
        if (StrUtil.isBlank(raw)) {
            return Collections.singletonList("insp_read");
        }
        List<String> parsed = new ArrayList<>();
        for (String piece : raw.split(",")) {
            String trimmed = StrUtil.trimToNull(piece);
            if (trimmed != null) {
                parsed.add(trimmed.toLowerCase(java.util.Locale.ROOT));
            }
        }
        return parsed.isEmpty() ? Collections.singletonList("insp_read") : Collections.unmodifiableList(parsed);
    }

    private String firstNonBlank(String first, String second) {
        return StrUtil.isBlank(first) ? second : first;
    }
}
