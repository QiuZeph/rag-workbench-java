package com.ragworkbench.error;

import com.ragworkbench.contract.ApiError;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

import java.util.Map;

public class RagException extends RuntimeException {
    private final HttpStatusCode status;
    private final ApiError.Detail detail;

    public RagException(String code, String message) {
        this(code, message, HttpStatus.BAD_REQUEST, false, Map.of());
    }

    public RagException(String code, String message, HttpStatusCode status,
                        boolean retryable, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.detail = new ApiError.Detail(code, message, retryable, details);
    }

    public static RagException notFound(String resource) {
        return new RagException("NOT_FOUND", "找不到" + resource + "。", HttpStatus.NOT_FOUND, false, Map.of());
    }

    public HttpStatusCode status() {
        return status;
    }

    public ApiError.Detail detail() {
        return detail;
    }
}
