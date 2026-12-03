package com.zeroone.star.project.s2.reservation;

/**
 * 库位预占相关的业务拒绝。
 *
 * <p>继承 {@link IllegalArgumentException}：现有 WMS 控制器（j6/j7）只捕获这一族异常，
 * 别的类型会退化成 500 白页（F-114 已踩过）。</p>
 */
public class S2BinReservationException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final int httpStatus;
    private final String errorCode;

    public S2BinReservationException(int httpStatus, String errorCode, String message) {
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

    public static S2BinReservationException badRequest(String errorCode, String message) {
        return new S2BinReservationException(400, errorCode, message);
    }

    public static S2BinReservationException conflict(String errorCode, String message) {
        return new S2BinReservationException(409, errorCode, message);
    }

    public static S2BinReservationException unavailable(String errorCode, String message) {
        return new S2BinReservationException(503, errorCode, message);
    }
}
