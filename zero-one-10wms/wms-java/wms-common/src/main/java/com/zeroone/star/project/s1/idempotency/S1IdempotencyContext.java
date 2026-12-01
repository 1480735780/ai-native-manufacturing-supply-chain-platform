package com.zeroone.star.project.s1.idempotency;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * <p>
 * 描述：一次 M3 写调用的幂等上下文（幂等键、服务名、端点、操作人、请求体哈希）
 * </p>
 *
 * <p>
 * 切面在抢门闩之前构造它，并挂到当前 HTTP 请求属性上，
 * 业务方法通过 {@link #current()} 读取，用来回填台账的 {@code actor_id} 与 {@code execution_id}。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public final class S1IdempotencyContext {

    /** 幂等上下文在当前 HTTP 请求属性里的名字。 */
    public static final String ATTRIBUTE = "S1_IDEMPOTENCY_CONTEXT";

    private final String idempotencyKey;

    private final String serviceName;

    private final String endpoint;

    private final String actorId;

    private final String requestHash;

    public S1IdempotencyContext(String idempotencyKey,
                                String serviceName,
                                String endpoint,
                                String actorId,
                                String requestHash) {
        this.idempotencyKey = idempotencyKey;
        this.serviceName = serviceName;
        this.endpoint = endpoint;
        this.actorId = actorId;
        this.requestHash = requestHash;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getServiceName() {
        return serviceName;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getActorId() {
        return actorId;
    }

    public String getRequestHash() {
        return requestHash;
    }

    /**
     * 读取当前请求的幂等上下文。
     *
     * @return 上下文；当前请求没有走 M3 幂等门闩路径时返回 {@code null}
     */
    public static S1IdempotencyContext current() {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return null;
        }
        Object context = attributes.getRequest().getAttribute(ATTRIBUTE);
        return context instanceof S1IdempotencyContext ? (S1IdempotencyContext) context : null;
    }
}
