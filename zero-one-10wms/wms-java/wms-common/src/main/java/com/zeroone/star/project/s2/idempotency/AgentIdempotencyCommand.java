package com.zeroone.star.project.s2.idempotency;

/**
 * <p>一次可重试命令的幂等描述。门闩只认这四个字段，不认业务 DTO。</p>
 *
 * <p>{@code requestHash} 是 Canonical JSON 的 SHA-256（hex），必须在调用方算好再传进来：
 * 门闩拿不到原始请求体，也不应该去理解业务字段顺序。同一个 key 配了不同 hash
 * 就是「同键不同体」，属于客户端 bug，直接 422，绝不能当成重放放行。</p>
 *
 * @author S2
 * @version 1.0.0
 */
public final class AgentIdempotencyCommand {

    /** 默认台账保留 30 天，到期迁归档表。 */
    public static final int DEFAULT_TTL_DAYS = 30;

    private final String scenarioCode;
    private final String idempotencyKey;
    private final String commandName;
    private final String requestHash;
    private final int ttlDays;

    private AgentIdempotencyCommand(String scenarioCode, String idempotencyKey,
                                    String commandName, String requestHash, int ttlDays) {
        this.scenarioCode = requireText(scenarioCode, "scenarioCode");
        this.idempotencyKey = requireText(idempotencyKey, "idempotencyKey");
        this.commandName = requireText(commandName, "commandName");
        this.requestHash = requireText(requestHash, "requestHash");
        this.ttlDays = ttlDays > 0 ? ttlDays : DEFAULT_TTL_DAYS;
    }

    public static AgentIdempotencyCommand of(String scenarioCode, String idempotencyKey,
                                             String commandName, String requestHash) {
        return new AgentIdempotencyCommand(scenarioCode, idempotencyKey, commandName,
                requestHash, DEFAULT_TTL_DAYS);
    }

    public static AgentIdempotencyCommand of(String scenarioCode, String idempotencyKey,
                                             String commandName, String requestHash, int ttlDays) {
        return new AgentIdempotencyCommand(scenarioCode, idempotencyKey, commandName,
                requestHash, ttlDays);
    }

    private static String requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("幂等命令字段不能为空: " + field);
        }
        return value;
    }

    public String getScenarioCode() {
        return scenarioCode;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getCommandName() {
        return commandName;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public int getTtlDays() {
        return ttlDays;
    }
}
