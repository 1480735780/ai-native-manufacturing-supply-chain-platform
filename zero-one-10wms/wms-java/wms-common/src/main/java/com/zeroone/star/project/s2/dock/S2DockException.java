package com.zeroone.star.project.s2.dock;

/**
 * <p>
 * 场景 A0（月台）在锁锚、归一与压台判定上的可预期失败。
 * </p>
 *
 * <p>
 * 继承 {@link IllegalArgumentException} 是刻意选择：j7 的 {@code WmPlatIoController}
 * 目前只捕获 {@code IllegalArgumentException} 并转成 {@code JsonVO.fail}，
 * 若改抛受检或全新异常类型，月台录入会退化成 500 白页。
 * 携带 {@link #httpStatus()} 与 {@link #errorCode()} 是为了后续补窄范围
 * {@code @RestControllerAdvice} 时不必再改抛点。
 * </p>
 *
 * @author S2-A0
 */
public class S2DockException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final int httpStatus;
    private final String errorCode;

    public S2DockException(int httpStatus, String errorCode, String message) {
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

    /** 400：调用方给的月台键无法归一（空、未知）。 */
    public static S2DockException badRequest(String errorCode, String message) {
        return new S2DockException(400, errorCode, message);
    }

    /** 409：键有歧义，或该月台在目标时段已被未释放的占用压住。 */
    public static S2DockException conflict(String errorCode, String message) {
        return new S2DockException(409, errorCode, message);
    }

    /** 503：锁锚表或月台主数据不可用，属于能力缺失而非请求错误。 */
    public static S2DockException unavailable(String errorCode, String message) {
        return new S2DockException(503, errorCode, message);
    }
}
