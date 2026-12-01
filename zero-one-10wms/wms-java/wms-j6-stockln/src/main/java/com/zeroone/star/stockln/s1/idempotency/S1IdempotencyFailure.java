package com.zeroone.star.stockln.s1.idempotency;

import java.time.LocalDateTime;

/**
 * <p>
 * 描述：{@code s1_idempotency_failure_log} 的一行
 * </p>
 *
 * <p>
 * 这张表存在的理由：业务抛出确定性不可重试异常时主事务回滚，幂等表里的门闩行也随之消失，
 * 凭证就没了。所以失败另记一笔在**外层独立事务**里，不随业务回滚消失。
 * 只读对账端点据此把"查无此行"分成两种：
 * </p>
 * <ul>
 *     <li>幂等表没有、失败表也没有 → {@code NOT_FOUND}（已回滚 OR 仍在途，必须重试）；</li>
 *     <li>幂等表没有、失败表有 → {@code FAILED_TERMINAL}（确定性失败，不要重试）。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyFailure {

    private String idempotencyKey;
    private String serviceName;
    private String endpoint;
    private String errorCode;
    private String errorMessage;
    private LocalDateTime createdAt;

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "S1IdempotencyFailure{key=" + idempotencyKey + ", error=" + errorCode
                + ", message=" + errorMessage + '}';
    }
}
