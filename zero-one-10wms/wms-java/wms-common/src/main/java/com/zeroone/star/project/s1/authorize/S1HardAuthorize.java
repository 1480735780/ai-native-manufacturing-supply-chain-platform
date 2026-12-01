package com.zeroone.star.project.s1.authorize;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <p>
 * 描述：S1 硬鉴权注解（运行时真正生效的强制鉴权）
 * </p>
 *
 * <p>
 * 与 {@link com.zeroone.star.project.security.ResourcePermission} 的关键区别：
 * {@code @ResourcePermission} 只是<b>声明</b>，本身不会修改数据库、刷新网关缓存或放行接口，
 * 它依赖 oauth2 侧资源表 + 网关侧 Redis 映射生效；而本注解由 {@link S1HardAuthorizeAspect}
 * 在<b>方法调用时</b>基于当前登录用户的实际角色做硬校验，校验不通过直接抛出
 * {@link S1AuthorizationException}，不依赖任何外部缓存。
 * </p>
 *
 * <p>
 * 生效顺序：切面标注 {@code @Order(Ordered.HIGHEST_PRECEDENCE + 10)}，
 * 严格包裹在 Spring {@code @Transactional}（默认 {@code Ordered.LOWEST_PRECEDENCE}）之外，
 * 即鉴权失败时事务根本不会被开启，不会产生半开事务。
 * </p>
 *
 * <p>
 * 注意：Spring AOP 基于代理，同一个类内部用 {@code this.method()} 自调用不会经过切面，
 * 若需要硬鉴权必须从代理对象外部调用（跨 Bean 调用或注入自身代理）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface S1HardAuthorize {

    /**
     * 允许访问的角色编码（{@code t_s_role.rolecode}，例如 cg / ckjl / gly / s1_ldr）。
     * <p>留空表示「只要求登录态」，不做角色限制。</p>
     * <p>命中任意一个即放行，属于「或」语义。</p>
     */
    String[] roles() default {};

    /**
     * 是否允许 S1 服务令牌（agent_service / agent_auto_exec / agent_fallback_exec）访问。
     * <p>默认 false：面向人的 S1 端点必须物理拒绝服务令牌，避免 Agent 自己以服务身份
     * 调用人类审批入口。</p>
     * <p>置为 true 表示「本端点是给 Agent 调的机器端点」：判定通过后不再比对
     * {@link #roles()}，因为服务令牌的 authorities 是 agent_* 这类令牌标识，
     * 永远不会等于人类角色码。此时 {@code roles} 对人仍然生效，对服务令牌不生效。</p>
     */
    boolean allowServiceToken() default false;

    /**
     * 是否要求一次性 S1 ExecGrant。开启后必须同时声明 {@link #execGrantAction()}，
     * 且方法参数中至少有一个 {@link S1ExecGrantRequestScope}。
     */
    boolean requireExecGrant() default false;

    /** ExecGrant 绑定的原子动作编码；requireExecGrant=true 时必填。 */
    String execGrantAction() default "";

    /**
     * 用途说明，仅用于日志与排障，不参与鉴权判定。
     */
    String desc() default "";
}
