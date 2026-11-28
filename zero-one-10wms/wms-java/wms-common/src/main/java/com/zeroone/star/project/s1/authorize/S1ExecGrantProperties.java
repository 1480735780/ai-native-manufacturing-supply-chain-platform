package com.zeroone.star.project.s1.authorize;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * S1 ExecGrant 密钥配置。密钥只从容器环境变量读取，不提供默认值、不落库、不下发前端。
 */
@Component
public class S1ExecGrantProperties {

    @Value("${S1_EXEC_GRANT_CURRENT_KID:}")
    private String currentKid;

    @Value("${S1_EXEC_GRANT_CURRENT_SECRET:}")
    private String currentSecret;

    @Value("${S1_EXEC_GRANT_PREVIOUS_KID:}")
    private String previousKid;

    @Value("${S1_EXEC_GRANT_PREVIOUS_SECRET:}")
    private String previousSecret;

    public String getCurrentKid() {
        return currentKid;
    }

    public void setCurrentKid(String currentKid) {
        this.currentKid = currentKid;
    }

    public String getCurrentSecret() {
        return currentSecret;
    }

    public void setCurrentSecret(String currentSecret) {
        this.currentSecret = currentSecret;
    }

    public String getPreviousKid() {
        return previousKid;
    }

    public void setPreviousKid(String previousKid) {
        this.previousKid = previousKid;
    }

    public String getPreviousSecret() {
        return previousSecret;
    }

    public void setPreviousSecret(String previousSecret) {
        this.previousSecret = previousSecret;
    }
}
