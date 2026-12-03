package com.zeroone.star.project.s2.reloc;

/**
 * 移库草稿的受控失败：携带 HTTP 状态与稳定错误码，让上层能把 409 / 404 / 503 分开处理。
 *
 * <p>继承 {@code IllegalArgumentException} 而不是受检异常：j6 的控制器只捕获这一族，
 * 换成受检异常会退化成 500 白页（F-114 的教训）。</p>
 */
public class S2RelocException extends IllegalArgumentException {

    private final int httpStatus;
    private final String errorCode;

    public S2RelocException(int httpStatus, String errorCode, String message) {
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

    public static S2RelocException badRequest(String errorCode, String message) {
        return new S2RelocException(400, errorCode, message);
    }

    public static S2RelocException notFound(String message) {
        return new S2RelocException(404, "RELOCATION_DRAFT_NOT_FOUND", message);
    }

    public static S2RelocException conflict(String errorCode, String message) {
        return new S2RelocException(409, errorCode, message);
    }

    public static S2RelocException unavailable(String message) {
        return new S2RelocException(503, "RELOCATION_DRAFT_UNAVAILABLE", message);
    }
}
