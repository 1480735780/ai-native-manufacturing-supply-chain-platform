package com.zeroone.star.project.s1.event;

import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * <p>
 * 描述：S1 作业人/代报人解析
 * </p>
 *
 * <p>
 * 为什么需要单独解析：{@code wm_ops_state_event} 的样本价值全部押在「谁在什么时候做的」
 * 这两个维度上，一旦 {@code operator_id} 与 {@code proxy_by} 混淆，
 * 个人效率基线（轴三软心跳的相对断崖判据）就会被代报人的操作彻底污染。
 * </p>
 *
 * <p>
 * 口语反复推敲后定稿的字段口径（与最初版本不同，注意事项如下）：
 * </p>
 * <ul>
 *     <li><b>{@code operator_id} 一律取当前登录账号</b>，即「这次状态变更动作的执行者」。
 *     不要试图用业务行上的字段（如 {@code wm_om_qm_i.assign_to}）当作业人：
 *     该列存的是<b>人名</b>，而登录账号是<b>账号</b>，两者直接比较几乎必然不等，
 *     结果就是每一次普通派工都被误判成「代报」，{@code proxy_by} 永远非空，
 *     代报信号彻底失效。</li>
 *     <li><b>{@code proxy_by} 只在显式代报时才落值</b>：由
 *     {@code POST /outbound/s1/ops-start} 显式传入被代报人的账号，
 *     且与当前账号不同才写入；其余所有埋点场景 {@code proxy_by} 必须为 null。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1ActorResolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1ActorResolver.class);

    @Resource
    private UserHolder userHolder;

    /**
     * 当前登录用户，无请求上下文或解析失败时返回 null（不抛异常，避免污染主业务）。
     */
    public UserDTO currentUserOrNull() {
        try {
            return userHolder.getCurrentUser();
        } catch (Exception e) {
            LOGGER.debug("[S1Actor] 解析当前用户失败，按无身份处理：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 当前登录账号标识，优先 username，退化为 id；无身份返回 null。
     */
    public String currentUserKey() {
        UserDTO user = currentUserOrNull();
        if (user == null) {
            return null;
        }
        String username = user.getUsername();
        if (username != null && !username.isEmpty()) {
            return username;
        }
        return user.getId();
    }

    /**
     * 解析代报人：仅当代报对象与被代报人账号不同才返回当前账号，否则返回 null。
     *
     * @param proxiedOperatorId 被代报人的账号（来自请求参数，不是行上的人名）
     * @return 当前登录账号（代报人），或 null 表示不是代报
     */
    public String resolveProxyBy(String proxiedOperatorId) {
        String current = currentUserKey();
        if (current == null) {
            return null;
        }
        if (proxiedOperatorId == null || proxiedOperatorId.trim().isEmpty()) {
            return null;
        }
        return current.equals(proxiedOperatorId.trim()) ? null : current;
    }
}
