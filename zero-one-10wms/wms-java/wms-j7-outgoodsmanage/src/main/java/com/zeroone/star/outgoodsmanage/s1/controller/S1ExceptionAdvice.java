package com.zeroone.star.outgoodsmanage.s1.controller;

import com.zeroone.star.outgoodsmanage.s1.S1UnavailableException;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.event.S1EventWriteException;
import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
@RestControllerAdvice(assignableTypes = {S1OutboundOpsController.class, S1GrayHoldController.class})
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
}
