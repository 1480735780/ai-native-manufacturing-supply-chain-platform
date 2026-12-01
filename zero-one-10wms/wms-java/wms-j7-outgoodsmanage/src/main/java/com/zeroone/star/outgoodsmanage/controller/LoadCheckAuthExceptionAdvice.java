package com.zeroone.star.outgoodsmanage.controller;

import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.vo.JsonVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import javax.servlet.http.HttpServletResponse;

/**
 * <p>
 * 描述：装车复核写端点的硬鉴权异常处理
 * </p>
 *
 * <p>
 * 为什么单独一个 advice，而不是把 {@code LoadCheckController} 加进 {@code S1ExceptionAdvice}
 * 的 {@code assignableTypes}：S1 那个 advice 同时把 {@code IllegalArgumentException} 映射成 400、
 * {@code IllegalStateException} 映射成 409，把复核端点一起纳进来会顺手改掉这些端点既有的
 * 500 行为（j7 模块内的 {@code GlobalExceptionHandler} 处于注释状态，
 * 现状是抛异常一律落 Spring 默认 500）。本片只让「鉴权失败」这一类变成可判别的 401/403，
 * 其余异常保持原状，不扩大契约变更面。
 * </p>
 *
 * <p>
 * 失败语义必须可判别：前端要靠 401/403 决定「重新登录」还是「没有权限」，
 * 落到 500 会被误判成系统故障而反复重试。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@RestControllerAdvice(assignableTypes = LoadCheckController.class)
public class LoadCheckAuthExceptionAdvice {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoadCheckAuthExceptionAdvice.class);

    /**
     * S1 硬鉴权失败：401 未认证 / 403 无权访问（含服务令牌被物理拒绝）。
     */
    @ExceptionHandler(S1AuthorizationException.class)
    public JsonVO<Void> handleAuthorization(S1AuthorizationException e, HttpServletResponse response) {
        int status = e.getStatus();
        response.setStatus(status);
        LOGGER.warn("[ZC-CHECK-AUTH] 硬鉴权拒绝(status={})：{}", status, e.getMessage());
        return JsonVO.create(null, status, e.getMessage());
    }
}
