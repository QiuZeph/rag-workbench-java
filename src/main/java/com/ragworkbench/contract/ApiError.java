package com.ragworkbench.contract;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record ApiError(Detail error) {
    public record Detail(String code, String message, boolean retryable, Map<String, Object> details) {
        public Detail {
            details = details == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        }
    }
}
