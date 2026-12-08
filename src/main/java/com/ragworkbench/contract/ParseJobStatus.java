package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record ParseJobStatus(
        String jobId,
        String docId,
        JobType type,
        JobState state,
        JobStage stage,
        int progress,
        String message,
        int retryCount,
        @JsonInclude(JsonInclude.Include.ALWAYS) Long startedAt,
        @JsonInclude(JsonInclude.Include.ALWAYS) Long finishedAt
) {}
