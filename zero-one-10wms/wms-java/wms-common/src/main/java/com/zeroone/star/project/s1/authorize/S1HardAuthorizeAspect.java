package com.zeroone.star.project.s1.authorize;

import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * <p>
 * 描述：S1 硬鉴权切面（运行时角色硬校验）
 * </p>
 *
 * <p>
 * 设计要点（见《S1 代码实施设计文档 v2.3-rc1》§2.1 第 1 项）：
 * </p>
 * <ul>
 *     <li>{@code @Order(Ordered.HIGHEST_PRECEDENCE + 10)}：必须严格包裹在 Spring
 *     {@code @Transactional}（默认 {@code Ordered.LOWEST_PRECEDENCE}）外层，
 *     保证鉴权失败时事务尚未开启。</li>
 *     <li>默认只做「身份 + 角色」硬校验；声明 {@code requireExecGrant=true} 时，
 *     在业务执行前追加专用 HMAC 验签、范围哈希比对与一次性 jti 消费。</li>
 *     <li>不修改任何数据库、不刷新网关缓存，与 {@code @ResourcePermission} 的声明式语义完全不同。</li>
 * </ul>
 *
 * <p>
 * 失败语义：抛 {@link S1AuthorizationException}（401/403），
 * 由业务模块的窄范围 advice 转成响应体；未接 advice 时直接 500，绝不静默放行。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class S1HardAuthorizeAspect {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1HardAuthorizeAspect.class);

    /** S1 服务令牌在 JWT authorities 中携带的 token_use 取值前缀 */
    private static final String SERVICE_TOKEN_PREFIX = "agent_";

    /**
     * 已验签的 ExecGrant 授权票据在当前 HTTP 请求属性里的名字。
     * <p>业务方法需要回填 {@code execution_id} / {@code jti}（PRD 要求全链路可回放审计），
     * 却没有理由也不应该自己再去验一遍签名——验签只发生在切面里这一次。
     * 所以切面把验签结果挂在请求属性上，业务方法用
     * {@link #currentExecGrantClaims()} 读取，读不到就按「没有授权」处理（fail-closed）。</p>
     */
    public static final String EXEC_GRANT_CLAIMS_ATTRIBUTE = "S1_EXEC_GRANT_CLAIMS";

    @Resource
    private UserHolder userHolder;

    @Resource
    private S1ExecGrantVerifier execGrantVerifier;

    @Resource
    private S1ExecGrantReplayGuard execGrantReplayGuard;

    @Resource
    private PlatformTransactionManager transactionManager;

    @Around("@annotation(com.zeroone.star.project.s1.authorize.S1HardAuthorize)"
            + " || @within(com.zeroone.star.project.s1.authorize.S1HardAuthorize)")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        S1HardAuthorize authorize = resolveAnnotation(joinPoint);
        if (authorize == null) {
            // 理论上不会发生（切点已限定），保守起见按无注解处理：不拦截但留痕。
            LOGGER.warn("[S1HardAuthorize] 切点命中但未解析到注解，放行：{}", joinPoint.toShortString());
            return joinPoint.proceed();
        }
        verify(joinPoint, authorize);
        if (authorize.requireExecGrant()) {
            S1ExecGrantClaims claims = verifyExecGrant(joinPoint, authorize);
            return executeWithExecGrant(joinPoint, claims);
        }
        return joinPoint.proceed();
    }

    /**
     * 优先取方法级注解，其次取类级注解。
     * <p>不使用 {@code @Around} 的绑定参数写法，避免 {@code @annotation || @within}
     * 组合下切点参数绑定歧义。</p>
     */
    private S1HardAuthorize resolveAnnotation(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        S1HardAuthorize onMethod =
                AnnotatedElementUtils.findMergedAnnotation(method, S1HardAuthorize.class);
        if (onMethod != null) {
            return onMethod;
        }
        Class<?> targetClass = joinPoint.getTarget() == null
                ? signature.getDeclaringType()
                : joinPoint.getTarget().getClass();
        return AnnotatedElementUtils.findMergedAnnotation(targetClass, S1HardAuthorize.class);
    }

    private void verify(ProceedingJoinPoint joinPoint, S1HardAuthorize authorize) {
        UserDTO currentUser;
        try {
            currentUser = userHolder.getCurrentUser();
        } catch (Exception e) {
            throw S1AuthorizationException.unauthenticated(
                    "S1 硬鉴权无法解析当前登录用户：" + e.getMessage());
        }
        if (currentUser == null) {
            throw S1AuthorizationException.unauthenticated(
                    "S1 硬鉴权要求登录态，当前请求没有用户上下文");
        }

        List<String> roles = currentUser.getRoles() == null
                ? Collections.<String>emptyList()
                : currentUser.getRoles();

        if (isServiceToken(roles) && !authorize.allowServiceToken()) {
            LOGGER.warn("[S1HardAuthorize] 拒绝服务令牌访问人类端点：user={}, method={}",
                    currentUser.getUsername(), joinPoint.toShortString());
            throw S1AuthorizationException.forbidden(
                    "S1 硬鉴权拒绝：服务令牌不允许访问该端点");
        }

        // 显式放行的服务令牌到此为止：它的 authorities 是 agent_* 这类令牌标识，
        // 永远不会等于人类角色码（cg/ckjl/s1_ldr…），继续走角色比对必然 403。
        // 角色的取舍交给端点声明本身（roles 是否为空、allowServiceToken 是否为 true）。
        if (isServiceToken(roles)) {
            LOGGER.debug("[S1HardAuthorize] 放行服务令牌：user={}, method={}",
                    currentUser.getUsername(), joinPoint.toShortString());
            return;
        }

        String[] required = authorize.roles();
        if (required.length == 0) {
            return;
        }
        for (String role : required) {
            if (role != null && roles.contains(role)) {
                return;
            }
        }
        LOGGER.warn("[S1HardAuthorize] 角色不足：user={}, roles={}, required={}, method={}",
                currentUser.getUsername(), roles, java.util.Arrays.toString(required),
                joinPoint.toShortString());
        throw S1AuthorizationException.forbidden(
                "S1 硬鉴权拒绝：当前用户角色 " + roles
                        + " 不属于允许角色 " + java.util.Arrays.toString(required));
    }

    private S1ExecGrantClaims verifyExecGrant(ProceedingJoinPoint joinPoint, S1HardAuthorize authorize) {
        if (authorize.execGrantAction() == null || authorize.execGrantAction().trim().isEmpty()) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 端点缺少 action_code 声明");
        }
        S1ExecGrantRequestScope scope = Arrays.stream(joinPoint.getArgs())
                .filter(S1ExecGrantRequestScope.class::isInstance)
                .map(S1ExecGrantRequestScope.class::cast)
                .findFirst()
                .orElseThrow(() -> S1AuthorizationException.forbidden(
                        "S1 ExecGrant 端点请求参数未实现范围契约"));
        if (scope.getWarehouse() == null) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 请求范围缺少 warehouse");
        }
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            throw S1AuthorizationException.forbidden("S1 ExecGrant 缺少 HTTP 请求上下文");
        }
        HttpServletRequest request = attributes.getRequest();
        String token = request.getHeader("X-S1-Exec-Grant");
        return execGrantVerifier.verify(
                token,
                authorize.execGrantAction(),
                scope.getWarehouse(),
                scope.getCusCodes(),
                scope.getEntityIds());
    }

    private Object executeWithExecGrant(ProceedingJoinPoint joinPoint, S1ExecGrantClaims claims) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        return transactionTemplate.execute(status -> {
            execGrantReplayGuard.consume(claims);
            exposeClaims(claims);
            try {
                return joinPoint.proceed();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException("S1 ExecGrant 业务方法执行失败", e);
            }
        });
    }

    /**
     * 把已验签的票据挂到当前请求属性上，供业务方法回填 {@code execution_id} / {@code jti}。
     * <p>挂在业务方法执行之前，因此业务方法一定读得到；读不到说明切面没走过这条路径，
     * 业务方法必须按「无授权」拒绝，而不是当作放行。</p>
     */
    private void exposeClaims(S1ExecGrantClaims claims) {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            // 没有 HTTP 上下文（例如被内部服务直接调用），业务方法自然读不到票据，
            // 会自行按「无授权」拒绝，这里不额外抛错。
            LOGGER.warn("[S1HardAuthorize] 当前请求无 HTTP 上下文，ExecGrant 票据无法暴露给业务方法");
            return;
        }
        attributes.getRequest().setAttribute(EXEC_GRANT_CLAIMS_ATTRIBUTE, claims);
    }

    /**
     * 读取当前请求已验签的 ExecGrant 票据。
     *
     * @return 票据；当前请求没有走 {@code requireExecGrant} 路径时返回 {@code null}
     */
    public static S1ExecGrantClaims currentExecGrantClaims() {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return null;
        }
        Object claims = attributes.getRequest().getAttribute(EXEC_GRANT_CLAIMS_ATTRIBUTE);
        return claims instanceof S1ExecGrantClaims ? (S1ExecGrantClaims) claims : null;
    }

    /**
     * 粗判是否为 S1 服务令牌。
     * <p>M0 阶段只能依据 authorities 中的 token_use 取值判断；M1a 引入三槽令牌后
     * 改为校验 {@code X-Agent-Key-Id} 与 {@code token_use} 的强类型判定。</p>
     */
    private boolean isServiceToken(List<String> roles) {
        for (String role : roles) {
            if (role != null && role.startsWith(SERVICE_TOKEN_PREFIX)) {
                return true;
            }
        }
        return false;
    }
}
