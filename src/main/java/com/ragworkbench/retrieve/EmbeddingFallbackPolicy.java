package com.ragworkbench.retrieve;

import com.ragworkbench.error.RagException;

final class EmbeddingFallbackPolicy {
    record RecoverableFailure(String reason, String errorCode, Integer upstreamStatus) {}

    private EmbeddingFallbackPolicy() {}

    static RecoverableFailure classifyRecoverable(Throwable error) {
        if (!(error instanceof RagException rag) || rag.detail() == null || !rag.detail().retryable()) {
            return null;
        }
        String code = rag.detail().code();
        if ("PROVIDER_TIMEOUT".equals(code)) {
            return new RecoverableFailure("provider_timeout", code, null);
        }
        if ("PROVIDER_IO_ERROR".equals(code)) {
            return new RecoverableFailure("provider_io_error", code, null);
        }
        if ("PROVIDER_HTTP_ERROR".equals(code)) {
            var details = rag.detail().details();
            Object rawStatus = details == null ? null : details.get("upstreamStatus");
            if (!(rawStatus instanceof Number number)) {
                return null;
            }
            int status = number.intValue();
            if (status == 408) {
                return new RecoverableFailure("provider_http_408", code, status);
            }
            if (status == 429) {
                return new RecoverableFailure("provider_http_429", code, status);
            }
            if (status >= 500 && status <= 599) {
                return new RecoverableFailure("provider_http_5xx", code, status);
            }
        }
        return null;
    }
}
