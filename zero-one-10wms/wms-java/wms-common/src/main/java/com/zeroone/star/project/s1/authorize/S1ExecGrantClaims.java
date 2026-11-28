package com.zeroone.star.project.s1.authorize;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 已验签的 S1 执行授权事实。列表在构造时复制为不可变视图，避免验签后被调用方篡改。
 */
public final class S1ExecGrantClaims {

    private final String executionId;
    private final String actionCode;
    private final String warehouse;
    private final List<String> cusCodes;
    private final List<String> entityIds;
    private final String targetScopeHash;
    private final String jti;
    private final long iat;
    private final long exp;

    public S1ExecGrantClaims(
            String executionId,
            String actionCode,
            String warehouse,
            List<String> cusCodes,
            List<String> entityIds,
            String targetScopeHash,
            String jti,
            long iat,
            long exp) {
        this.executionId = executionId;
        this.actionCode = actionCode;
        this.warehouse = warehouse;
        this.cusCodes = Collections.unmodifiableList(new ArrayList<>(cusCodes));
        this.entityIds = Collections.unmodifiableList(new ArrayList<>(entityIds));
        this.targetScopeHash = targetScopeHash;
        this.jti = jti;
        this.iat = iat;
        this.exp = exp;
    }

    public String getExecutionId() {
        return executionId;
    }

    public String getActionCode() {
        return actionCode;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public List<String> getCusCodes() {
        return cusCodes;
    }

    public List<String> getEntityIds() {
        return entityIds;
    }

    public String getTargetScopeHash() {
        return targetScopeHash;
    }

    public String getJti() {
        return jti;
    }

    public long getIat() {
        return iat;
    }

    public long getExp() {
        return exp;
    }
}
