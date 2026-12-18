package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record ChatRequest(
        String sessionId,
        String question,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> docIds,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean fastMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableSemanticVerify,
        @JsonInclude(JsonInclude.Include.NON_NULL) String accessRole,
        @JsonInclude(JsonInclude.Include.NON_NULL) String department,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> headingPath,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean bypassCache,
        @JsonInclude(JsonInclude.Include.NON_NULL) ChatMode mode
) {
    public ChatRequest(String sessionId, String question, List<String> docIds, Boolean fastMode,
                       Boolean enableSemanticVerify, String accessRole, String department,
                       List<String> headingPath, Boolean bypassCache) {
        this(sessionId, question, docIds, fastMode, enableSemanticVerify, accessRole, department,
                headingPath, bypassCache, null);
    }
}
