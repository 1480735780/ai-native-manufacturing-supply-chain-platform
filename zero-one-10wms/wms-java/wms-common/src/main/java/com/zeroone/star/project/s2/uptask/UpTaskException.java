package com.zeroone.star.project.s2.uptask;

/**
 * <p>
 * S2 上架作业任务（{@code wm_up_task}）的领域异常。
 * </p>
 *
 * <p>
 * 与 {@code S2DockException} 同理，继承 {@link IllegalArgumentException}：
 * j6/j7 的控制器只把 {@code IllegalArgumentException} 映射成 4xx 提示，
 * 其它异常类型会退化成 500 白页。调用方按 {@link #errorCode()} 分支。
 * </p>
 *
 * @author S2-M0a
 */
public class UpTaskException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final int httpStatus;
    private final String errorCode;

    public UpTaskException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String errorCode() {
        return errorCode;
    }

    public static UpTaskException badRequest(String errorCode, String message) {
        return new UpTaskException(400, errorCode, message);
    }

    public static UpTaskException conflict(String errorCode, String message) {
        return new UpTaskException(409, errorCode, message);
    }

    public static UpTaskException unavailable(String errorCode, String message) {
        return new UpTaskException(503, errorCode, message);
    }
}
