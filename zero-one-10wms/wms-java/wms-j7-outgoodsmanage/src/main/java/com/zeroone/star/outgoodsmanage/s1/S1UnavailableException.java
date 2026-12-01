package com.zeroone.star.outgoodsmanage.s1;

/**
 * <p>
 * 描述：S1 依赖不可用异常
 * </p>
 *
 * <p>
 * 用于「服务本身没写错，但依赖此刻不可用」的情形，例如流水表尚未执行迁移脚本、
 * 数据库连接被掐断。与 {@code IllegalStateException}（业务状态不满足前置条件，属于 409）
 * 明确区分开，避免前端把「基础设施没准备好」误显示成「你的操作有冲突」。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1UnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1UnavailableException(String message) {
        super(message);
    }

    public S1UnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
