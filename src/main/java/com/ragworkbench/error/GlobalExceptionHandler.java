package com.ragworkbench.error;

import com.ragworkbench.contract.ApiError;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    @ExceptionHandler(RagException.class)
    ResponseEntity<ApiError> knownError(RagException error) {
        return ResponseEntity.status(error.status()).body(new ApiError(error.detail()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpectedError() {
        return ResponseEntity.internalServerError().body(internalError());
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception error, Object body, HttpHeaders headers,
                                                              HttpStatusCode status, WebRequest request) {
        ApiError payload;
        if (status.isSameCodeAs(HttpStatus.NOT_FOUND)) {
            payload = new ApiError(RagException.notFound("接口").detail());
        } else if (status.is5xxServerError()) {
            payload = internalError();
        } else {
            payload = new ApiError(new ApiError.Detail("INVALID_REQUEST", "请求参数格式不正确。", false, Map.of()));
        }
        return super.handleExceptionInternal(error, payload, headers, status, request);
    }

    private static ApiError internalError() {
        return new ApiError(new ApiError.Detail("INTERNAL_ERROR", "服务处理失败。", true, Map.of()));
    }
}
