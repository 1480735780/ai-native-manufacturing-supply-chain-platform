package com.zeroone.star.msgmw.s1.notice;

import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * 描述：CUSTOMER_NOTICE（客户到货/异常通知）的请求体。
 * </p>
 *
 * <p>
 * 幂等指纹里放「通知谁、哪一波、哪个模板、载荷」，不放 reason：叙述不是身份。
 * 载荷进了指纹是故意的——同一次执行同一个步骤却改了通知内容，属于调用方 bug，
 * 应当被 422 拦下，而不是让第一个版本悄悄生效。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1CustomerNoticeRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope {

    private String executionId;

    private Integer stepSeq;

    private String warehouse;

    private String cusCode;

    /** 波次号：24h 去重键的组成部分（同一客户同一波次同一模板每天只发一次）。 */
    private String waveId;

    /** SMS | EMAIL | IN_APP。 */
    private String channel;

    /** 模板编码，例如 ARRIVAL_NOTICE。 */
    private String templateCode;

    /** 模板变量，序列化后进 payload_json。 */
    private Map<String, Object> payload;

    private String reason;

    public String getExecutionId() {
        return executionId;
    }

    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    public Integer getStepSeq() {
        return stepSeq;
    }

    public void setStepSeq(Integer stepSeq) {
        this.stepSeq = stepSeq;
    }

    @Override
    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }

    public String getCusCode() {
        return cusCode;
    }

    public void setCusCode(String cusCode) {
        this.cusCode = cusCode;
    }

    public String getWaveId() {
        return waveId;
    }

    public void setWaveId(String waveId) {
        this.waveId = waveId;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getTemplateCode() {
        return templateCode;
    }

    public void setTemplateCode(String templateCode) {
        this.templateCode = templateCode;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    @Override
    public List<String> getCusCodes() {
        return cusCode == null ? Collections.<String>emptyList() : Collections.singletonList(cusCode);
    }

    @Override
    public List<String> getEntityIds() {
        return executionId == null ? Collections.<String>emptyList() : Collections.singletonList(executionId);
    }

    @Override
    public int idempotencyStepSeq() {
        if (stepSeq == null) {
            throw new IllegalArgumentException("CUSTOMER_NOTICE 缺少 stepSeq：幂等键 {execution_id}:{step_seq} 需要请求体显式给出");
        }
        return stepSeq;
    }

    @Override
    public Map<String, Object> idempotencyScope() {
        Map<String, Object> scope = new LinkedHashMap<String, Object>();
        scope.put("executionId", executionId);
        scope.put("warehouse", warehouse);
        scope.put("cusCode", cusCode);
        scope.put("waveId", waveId);
        scope.put("channel", channel);
        scope.put("templateCode", templateCode);
        scope.put("payload", payload);
        return scope;
    }
}
