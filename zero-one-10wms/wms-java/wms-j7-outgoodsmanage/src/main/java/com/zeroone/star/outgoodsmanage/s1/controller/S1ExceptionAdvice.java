package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.S1UnavailableException;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.event.S1EventWriteException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyReplayException;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import javax.servlet.http.HttpServletResponse;

/**
 * <p>
 * 描述：S1 出库流水面专用异常处理
 * </p>
 *
 * <p>
 * 为什么不复用模块内既有的 {@code GlobalExceptionHandler}：那个类在本模块里
 * 被注释掉了（{@code //@RestControllerAdvice}），因此 j7 抛异常目前会落到
 * Spring 默认的 500 页面。S1 的端点需要<b>可判别</b>的状态码——
 * 鉴权失败、参数错、状态冲突、依赖不可用必须各自分开，
 * 否则前端无法决定「重试」「改参数」还是「报运维」。
 * </p>
 *
 * <p>
 * 用 {@code assignableTypes} 把作用域限定在 S1 控制器上，
 * 不改动 j7 其他端点现有的 500 行为，避免顺手改变既有接口契约。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = {S1OutboundOpsController.class, S1GrayHoldController.class,
        S1OutsourceCallController.class})
public class S1ExceptionAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1ExceptionAdvice.class);

    /**
     * S1 硬鉴权失败：401 未认证 / 403 无权访问。
     */
    @ExceptionHandler(S1AuthorizationException.class)
    public JsonVO<Void> handleAuthorization(S1AuthorizationException e, HttpServletResponse response) {
        int status = e.getStatus();
        response.setStatus(status);
        LOGGER.warn("[S1Auth] 硬鉴权拒绝(status={})：{}", status, e.getMessage());
        return JsonVO.create(null, status, e.getMessage());
    }

    /**
     * 请求参数不合法：400。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public JsonVO<Void> handleIllegalArgument(IllegalArgumentException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        return JsonVO.create(null, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
    }

    /**
     * 业务状态不满足前置条件（如任务已确认下架）：409。
     * <p>与 400 区分开：参数没错，是当前状态不允许这个动作，改参数重试没用。</p>
     */
    @ExceptionHandler(IllegalStateException.class)
    public JsonVO<Void> handleIllegalState(IllegalStateException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_CONFLICT);
        return JsonVO.create(null, HttpServletResponse.SC_CONFLICT, e.getMessage());
    }

    /**
     * 依赖不可用（流水表未迁移、数据库断开）：503。
     */
    @ExceptionHandler(S1UnavailableException.class)
    public JsonVO<Void> handleUnavailable(S1UnavailableException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        LOGGER.error("[S1] 依赖不可用：{}", e.getMessage(), e);
        return JsonVO.create(null, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage());
    }

    /**
     * 数据库访问失败：503。
     *
     * <p>
     * 与 {@link S1UnavailableException} 的区别只在「谁先发现」：那个是业务代码自己判定
     * 「依赖没准备好」（表未迁移、开关未开），这个是 JDBC 已经抛出来了（连接断、超时、
     * 锁等待超限）。对调用方而言两者都是「现在做不了、过会儿重试」，因此同为 503。
     * </p>
     *
     * <p>
     * 不回传 {@code e.getMessage()}：Spring 的 {@code DataAccessException} 消息里常带
     * SQL 片段与表名，写进响应体等于把库结构送给调用方。原始异常只进日志。
     * </p>
     *
     * <p>
     * 与 j2 / j6 的口径对齐（F-088）：任何模块的运维端点都不该用 500 或 200 表示
     * 「库连不上」。j7 此前缺这一条，DataAccessException 会落到 Spring 默认的 500 页面，
     * 前端拿不到可判别的错误体。
     * </p>
     */
    @ExceptionHandler(DataAccessException.class)
    public JsonVO<Void> handleDataAccess(DataAccessException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        LOGGER.error("[S1] 数据库访问失败：{}", e.getMessage(), e);
        return JsonVO.create(null, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "数据库不可用，请稍后重试");
    }

    /**
     * 流水写入无法回滚保存点，主事务必须整体回滚：503。
     * <p>
     * 这类失败意味着「连接已断」，主业务也随之中断，对客户端而言等同于服务不可用，
     * 因此不伪装成 500 内部的成功，直接让调用方重试。
     * </p>
     */
    @ExceptionHandler(S1EventWriteException.class)
    public JsonVO<Void> handleEventWrite(S1EventWriteException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        LOGGER.error("[S1] 流水写入失败，主事务已回滚：{}", e.getMessage(), e);
        return JsonVO.create(null, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage());
    }

    /**
     * 幂等命中：把首次执行时缓存的响应体<b>原样</b>吐回去，状态码 200。
     *
     * <p>为什么用异常而不用返回值：缓存的是当初那个业务 {@code JsonVO}（例如
     * {@code {"code":200,"data":{...}}}）的完整 JSON 文本。若在 advice 里再包一层
     * {@code JsonVO}，回放响应就与首次响应的字节不同——调用方做坏一次重试就拿到
     * 两种形态的响应体，日志里同一笔业务看起来像两笔。</p>
     *
     * <p>回放不是失败：不写 {@code s1_idempotency_failure_log}，也不再消费 jti
     * （jti 的防重放由首次那次消费保证；这里再消费会把「回放」变成 403）。</p>
     */
    @ExceptionHandler(S1IdempotencyReplayException.class)
    public String handleIdempotencyReplay(S1IdempotencyReplayException e, HttpServletResponse response) {
        String cached = e.getCachedResponseJson();
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        LOGGER.info("[S1Idempotency] 命中已成功记录，回放缓存响应（长度={}）",
                cached == null ? 0 : cached.length());
        return cached;
    }

    /**
     * 幂等协议信号：409 撞键在途 / 422 哈希不一致 / 503 表不可用。
     *
     * <p>状态码取异常自带的 {@code status} 而不是固定值：这三类失败对调用方
     * 意味着完全不同的动作（等一等重试 / 别改参数 / 找运维跑迁移），
     * 混成一个码就没人能自动处理了。</p>
     */
    @ExceptionHandler(S1IdempotencyException.class)
    public JsonVO<Void> handleIdempotency(S1IdempotencyException e, HttpServletResponse response) {
        response.setStatus(e.getStatus());
        LOGGER.warn("[S1Idempotency] 幂等协议拒绝(status={}, code={})：{}",
                e.getStatus(), e.getCode(), e.getMessage());
        return JsonVO.create(null, e.getStatus(), e.getCode() + "：" + e.getMessage());
    }

    /**
     * 不可重试的业务终态失败：409，并带错误码。
     *
     * <p>这类失败已经由切面在外层独立事务写进 {@code s1_idempotency_failure_log}，
     * 调用方拿到 409 后应当停止重试、转人工；再重试只会一遍遍地撞同一行日志。</p>
     */
    @ExceptionHandler(S1TerminalFailureException.class)
    public JsonVO<Void> handleTerminalFailure(S1TerminalFailureException e, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_CONFLICT);
        LOGGER.error("[S1] 业务终态失败(code={})：{}", e.getCode(), e.getMessage());
        return JsonVO.create(null, HttpServletResponse.SC_CONFLICT, e.getCode() + "：" + e.getMessage());
    }
}
