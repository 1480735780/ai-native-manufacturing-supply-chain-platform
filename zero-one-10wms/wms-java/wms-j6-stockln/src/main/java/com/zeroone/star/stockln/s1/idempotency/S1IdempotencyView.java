package com.zeroone.star.stockln.s1.idempotency;

import java.time.LocalDateTime;

/**
 * <p>
 * 描述：幂等键的只读对账结果（三个服务共用的返回语义）
 * </p>
 *
 * <p>
 * <b>为什么不是"返回一条记录"而是"返回一个判定"：</b>调用方（Python Agent）超时后要回答的是
 * 一个问题——<i>这次写到底成没成，能不能重试？</i>把原始行丢回去，等于把"NOT_FOUND 到底是
 * 已回滚还是仍在途"这种判断推给每个调用方，迟早有人把"没查到"当成"失败"然后重复下单。
 * 所以这里把 {@code found / state / finalState / retryable / retryAdvice} 一次说清。
 * </p>
 *
 * <p>
 * <b>状态语义（严格照设计文档 §6.3 附录 C）：</b>
 * </p>
 * <ul>
 *     <li>{@code SUCCEEDED}：业务已提交，{@code responseJson} 是当初的响应，直接当成功重放；</li>
 *     <li>{@code COMPENSATED}：跨库补偿已把这次执行冲销，同键重试没有意义；</li>
 *     <li>{@code COMMITTED_PENDING_RESP}：门闩已插但事务还没提交完，<b>不是终态</b>，继续重试；</li>
 *     <li>{@code NOT_FOUND}：幂等表与失败表都没有——<b>已回滚 OR 仍在途</b>，带原键 + 新 jti 退避重试，
 *         <b>绝不能判成失败</b>；</li>
 *     <li>{@code FAILED_TERMINAL}：失败表有行，确定性不可重试失败，人工处理；</li>
 *     <li>其它任何库里出现过的状态串：原样带回去 + {@code HUMAN_REVIEW}，
 *         <b>不认识的状态不允许被猜成成功</b>。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1IdempotencyView {

    /** 幂等表与失败表都没有这条键。 */
    public static final String STATE_NOT_FOUND = "NOT_FOUND";
    /** 业务已提交。 */
    public static final String STATE_SUCCEEDED = "SUCCEEDED";
    /** 已被跨库补偿冲销。 */
    public static final String STATE_COMPENSATED = "COMPENSATED";
    /** 门闩已插、事务未提交完，非终态。 */
    public static final String STATE_COMMITTED_PENDING = "COMMITTED_PENDING_RESP";
    /** 确定性不可重试失败（失败表有行）。 */
    public static final String STATE_FAILED_TERMINAL = "FAILED_TERMINAL";

    /** 带原幂等键 + 新 jti 重试（绝不换键）。 */
    public static final String ADVICE_RETRY_SAME_KEY = "RETRY_SAME_KEY";
    /** 直接读 responseJson 当成功重放。 */
    public static final String ADVICE_REPLAY_SUCCEEDED = "REPLAY_SUCCEEDED";
    /** 已补偿，不要重试。 */
    public static final String ADVICE_STOP_COMPENSATED = "STOP_COMPENSATED";
    /** 确定性失败，交人工。 */
    public static final String ADVICE_STOP_FAILED = "STOP_FAILED";
    /** 库里出现了不认识的状态，停下来给人看。 */
    public static final String ADVICE_HUMAN_REVIEW = "HUMAN_REVIEW";

    private String idempotencyKey;
    private boolean found;
    private String state;
    /** 是否可以据此停止重试（SUCCEEDED / COMPENSATED / FAILED_TERMINAL 为真）。 */
    private boolean finalState;
    /** 是否应当带原键重试（NOT_FOUND / COMMITTED_PENDING_RESP 为真）。 */
    private boolean retryable;
    private String retryAdvice;
    private String serviceName;
    private String endpoint;
    private String actorId;
    private String requestHash;
    private String responseJson;
    /** 仅 FAILED_TERMINAL 时有值。 */
    private String failureCode;
    private String failureMessage;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 幂等表与失败表都没有：已回滚 OR 仍在途。 */
    public static S1IdempotencyView notFound(String idempotencyKey) {
        S1IdempotencyView view = new S1IdempotencyView();
        view.idempotencyKey = idempotencyKey;
        view.found = false;
        view.state = STATE_NOT_FOUND;
        view.finalState = false;
        view.retryable = true;
        view.retryAdvice = ADVICE_RETRY_SAME_KEY;
        return view;
    }

    /** 失败表有行：确定性不可重试失败。 */
    public static S1IdempotencyView failedTerminal(String idempotencyKey, S1IdempotencyFailure failure) {
        S1IdempotencyView view = new S1IdempotencyView();
        view.idempotencyKey = idempotencyKey;
        view.found = false;
        view.state = STATE_FAILED_TERMINAL;
        view.finalState = true;
        view.retryable = false;
        view.retryAdvice = ADVICE_STOP_FAILED;
        view.failureCode = failure.getErrorCode();
        view.failureMessage = failure.getErrorMessage();
        view.serviceName = failure.getServiceName();
        view.endpoint = failure.getEndpoint();
        view.createdAt = failure.getCreatedAt();
        return view;
    }

    /**
     * 幂等表有行：按状态给出终态判定。库里的状态串原样保留在 {@code state}，
     * 不认识的串不会被归一到成功或失败。
     */
    public static S1IdempotencyView fromRecord(String idempotencyKey, S1IdempotencyRecord record) {
        S1IdempotencyView view = new S1IdempotencyView();
        view.idempotencyKey = idempotencyKey;
        view.found = true;
        view.serviceName = record.getServiceName();
        view.endpoint = record.getEndpoint();
        view.actorId = record.getActorId();
        view.requestHash = record.getRequestHash();
        view.responseJson = record.getResponseJson();
        view.createdAt = record.getCreatedAt();
        view.updatedAt = record.getUpdatedAt();

        String status = record.getStatus() == null ? "" : record.getStatus().trim();
        view.state = status;
        if (STATE_SUCCEEDED.equals(status)) {
            view.finalState = true;
            view.retryable = false;
            view.retryAdvice = ADVICE_REPLAY_SUCCEEDED;
        } else if (STATE_COMPENSATED.equals(status)) {
            view.finalState = true;
            view.retryable = false;
            view.retryAdvice = ADVICE_STOP_COMPENSATED;
        } else if (STATE_COMMITTED_PENDING.equals(status)) {
            view.finalState = false;
            view.retryable = true;
            view.retryAdvice = ADVICE_RETRY_SAME_KEY;
        } else {
            // 不认识的终态：既不敢说成功，也不敢说失败，交给人。
            view.finalState = false;
            view.retryable = false;
            view.retryAdvice = ADVICE_HUMAN_REVIEW;
        }
        return view;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public boolean isFound() {
        return found;
    }

    public String getState() {
        return state;
    }

    public boolean isFinalState() {
        return finalState;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public String getRetryAdvice() {
        return retryAdvice;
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

    public String getResponseJson() {
        return responseJson;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    @Override
    public String toString() {
        return "S1IdempotencyView{key=" + idempotencyKey + ", found=" + found + ", state=" + state
                + ", advice=" + retryAdvice + '}';
    }
}
