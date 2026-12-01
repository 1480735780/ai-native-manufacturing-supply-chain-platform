package com.zeroone.star.project.s1.idempotency;

import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;

/**
 * <p>
 * 描述：S1 M3 幂等协议的编排器（把门闩、上下文、响应缓存串起来）
 * </p>
 *
 * <p>
 * 单独成类而不是把逻辑塞进切面，是因为这部分协议本身值得被单独测：
 * 键怎么算、哈希怎么算、响应怎么缓存、失败怎么记账，都与 AOP 无关。
 * 切面只负责「在正确的锁序位置调用它」。
 * </p>
 *
 * <p>
 * <b>它只服务于 M3 写端点</b>。M2 的常规业务钩子（PUTAWAY / ALLOCATE / DEDUCT）
 * 走 {@code s1_stock_reservation_ledger.biz_idem_key}，两套幂等表互不通用。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1IdempotencyCoordinator {

    private final S1IdempotencyGate gate;

    /**
     * Spring 容器里的 {@code ObjectMapper}（与 MVC 的消息转换器同源，保证缓存的响应体
     * 与首次真实响应序列化结果一致）。容器里没有时退化为普通 {@code ObjectMapper}。
     */
    private final ObjectMapper objectMapper;

    public S1IdempotencyCoordinator(S1IdempotencyGate gate) {
        this(gate, null);
    }

    @Autowired
    public S1IdempotencyCoordinator(S1IdempotencyGate gate, ObjectProvider<ObjectMapper> mapperProvider) {
        this.gate = gate;
        this.objectMapper = mapperProvider == null ? null : mapperProvider.getIfAvailable();
    }

    public S1IdempotencyGate getGate() {
        return gate;
    }

    /**
     * 构造幂等上下文。
     *
     * @param serviceName  写进 {@code service_name}（如 j6 / j7 / msgmw）
     * @param keyMode      幂等键模式：空 = 正向键 {@code {exec}:{step}}；{@code COMP} = 补偿键
     * @param claims       已验签的 ExecGrant 票据（提供 {@code execution_id}）
     * @param scope        请求体里的幂等范围（提供 {@code step_seq} 与请求体字段）
     * @param endpoint     端点标识（方法 + 路径），用于失败账本与排障
     * @param actorId      操作人标识（人账号 ID 或系统标识）
     */
    public S1IdempotencyContext buildContext(String serviceName,
                                              String keyMode,
                                              S1ExecGrantClaims claims,
                                              S1IdempotencyRequestScope scope,
                                              String endpoint,
                                              String actorId) {
        if (claims == null) {
            throw new IllegalArgumentException("S1 幂等上下文缺少 ExecGrant 票据");
        }
        if (scope == null) {
            throw new IllegalArgumentException("S1 幂等上下文缺少请求范围契约");
        }
        String key = S1IdempotencyKeys.key(claims.getExecutionId(), scope.idempotencyStepSeq(), keyMode);
        Map<String, Object> body = scope.idempotencyScope();
        String requestHash = S1IdempotencyKeys.requestHash(body);
        return new S1IdempotencyContext(key, serviceName, endpoint, actorId, requestHash);
    }

    /** 抢占门闩（必须在业务事务内调用）。 */
    public S1IdempotencyDecision acquire(S1IdempotencyContext context) {
        return gate.acquire(context);
    }

    /**
     * 业务成功后把门闩推进到 {@code SUCCEEDED} 并缓存响应体。
     * <p>必须在与业务写<b>同一个事务</b>里调用，否则回放会拿到「已成功但没有响应体」的行。</p>
     */
    public void complete(S1IdempotencyContext context, Object businessResult) {
        gate.complete(context, serialize(businessResult));
    }

    /**
     * 把业务返回值序列化成可回放的响应 JSON。
     * <p>序列化失败必须让事务回滚：如果缓存不了响应体，这笔执行就<b>不能</b>算成功，
     * 否则下一次同键重试会拿到一个空响应。</p>
     */
    public String serialize(Object businessResult) {
        if (businessResult == null) {
            return null;
        }
        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
        try {
            return mapper.writeValueAsString(businessResult);
        } catch (Exception e) {
            throw new S1IdempotencyException(503, "IDEMPOTENCY_SERIALIZE_FAILED",
                    "S1 幂等响应序列化失败，本次执行不予提交：" + e.getMessage(), e);
        }
    }

    /**
     * 记录一次不可重试的业务终态失败（独立事务，不随业务回滚消失）。
     */
    public void logFailure(S1IdempotencyContext context, String errorCode, String errorMessage) {
        gate.logFailure(context, errorCode, errorMessage);
    }
}
