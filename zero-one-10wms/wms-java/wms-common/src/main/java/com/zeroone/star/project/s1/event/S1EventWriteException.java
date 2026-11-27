package com.zeroone.star.project.s1.event;

/**
 * <p>
 * 描述：S1 事件写入异常（仅在主事务必须回滚时抛出）
 * </p>
 * <p>
 * 只有两种情况会抛本异常：事件写失败且 {@code s1.event.fail-open=false}，
 * 或回滚 SAVEPOINT 本身失败（连接已断开）。两种情况下主事务都不能继续提交，
 * 因此让它向上传播，由事务管理器统一回滚。
 * </p>
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
public class S1EventWriteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public S1EventWriteException(String message, Throwable cause) {
        super(message, cause);
    }
}
