package com.ragworkbench.error;

import com.ragworkbench.contract.ApiError;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    @ExceptionHandler(RagException.class)
    ResponseEntity<ApiError> knownError(RagException error) {
        return ResponseEntity.status(error.status()).contentType(MediaType.APPLICATION_JSON).body(new ApiError(error.detail()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpectedError() {
        return ResponseEntity.internalServerError().contentType(MediaType.APPLICATION_JSON).body(internalError());
    }

    @ExceptionHandler({MultipartException.class, jakarta.validation.ConstraintViolationException.class})
    ResponseEntity<ApiError> invalidRequest() {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(invalidError());
    }

    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException error,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return super.handleExceptionInternal(error, new ApiError(new ApiError.Detail("FILE_TOO_LARGE",
                "上传文件不能超过 50 MiB。", false, Map.of())), headers, HttpStatus.PAYLOAD_TOO_LARGE, request);
    }

    @Override
    protected ResponseEntity<Object> handleAsyncRequestNotUsableException(AsyncRequestNotUsableException error,
                                                                          WebRequest request) {
        return null;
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
            payload = invalidError();
        }
        var responseHeaders = new HttpHeaders();
        responseHeaders.putAll(headers);
        responseHeaders.setContentType(MediaType.APPLICATION_JSON);
        return super.handleExceptionInternal(error, payload, responseHeaders, status, request);
    }

    private static ApiError internalError() {
        return new ApiError(new ApiError.Detail("INTERNAL_ERROR", "服务处理失败。", true, Map.of()));
    }

    private static ApiError invalidError() {
        return new ApiError(new ApiError.Detail("INVALID_REQUEST", "请求参数格式不正确。", false, Map.of()));
    }
}
