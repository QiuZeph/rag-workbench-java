package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record RetrieveRequest(
        String query,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> docIds,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer topK,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableGlossary,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableHyde,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableRerank,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableParentExpand,
        @JsonInclude(JsonInclude.Include.NON_NULL) String accessRole,
        @JsonInclude(JsonInclude.Include.NON_NULL) String department,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> headingPath,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean bypassCache
) {}
