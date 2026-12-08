package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record DocumentItem(
        String id,
        String name,
        String ext,
        long bytes,
        String sha256,
        int version,
        DocumentStatus status,
        PipelineType pipelineType,
        @JsonInclude(JsonInclude.Include.ALWAYS) String parser,
        @JsonInclude(JsonInclude.Include.ALWAYS) String chunker,
        @JsonInclude(JsonInclude.Include.ALWAYS) Integer pageCount,
        int chunkCount,
        int needsReviewCount,
        @JsonInclude(JsonInclude.Include.ALWAYS) String errorMsg,
        @JsonInclude(JsonInclude.Include.NON_NULL) String department,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> accessRoles,
        long createdAt,
        long updatedAt
) {}
