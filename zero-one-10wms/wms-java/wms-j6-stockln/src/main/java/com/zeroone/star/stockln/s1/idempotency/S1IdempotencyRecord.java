package com.zeroone.star.stockln.s1.idempotency;

import java.time.LocalDateTime;

/**
 * <p>
 * 描述：{@code s1_idempotency_record} 的一行
 * </p>
 *
 * <p>
 * 字段与 DDL 一一对应（{@code documents/02、项目需求/数据库/migrate_s1_m3_exec_safety.sql}）。
 * 这里只是搬运，不做任何判定——状态的语义解释全部集中在 {@link S1IdempotencyView#fromRecord}，
 * 免得"某个地方把未知状态当成成功"这种错误散落在各处。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyRecord {

    /** 正向 {@code {exec_id}:{step_seq}}，补偿 {@code comp:{exec_id}:{step_seq}}。 */
    private String idempotencyKey;
    /** j6 | j7 | msgmw。 */
    private String serviceName;
    private String endpoint;
    /** 审批人 ID / SYSTEM_AUTO / SYSTEM_FALLBACK。 */
    private String actorId;
    /** 请求体 Canonical JSON 的 SHA-256，用于判断"同键不同请求"。 */
    private String requestHash;
    /** COMMITTED_PENDING_RESP | SUCCEEDED | COMPENSATED（原样搬运，不在这一层归一化）。 */
    private String status;
    private String responseJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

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

    public String getActorId() {
        return actorId;
    }

    public void setActorId(String actorId) {
        this.actorId = actorId;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public void setRequestHash(String requestHash) {
        this.requestHash = requestHash;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getResponseJson() {
        return responseJson;
    }

    public void setResponseJson(String responseJson) {
        this.responseJson = responseJson;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    @Override
    public String toString() {
        return "S1IdempotencyRecord{key=" + idempotencyKey + ", service=" + serviceName
                + ", status=" + status + ", actor=" + actorId + '}';
    }
}
