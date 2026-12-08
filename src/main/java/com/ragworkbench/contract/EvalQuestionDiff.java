package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record EvalQuestionDiff(
        String questionId,
        String query,
        EvalGroup group,
        List<String> retrievedIds,
        List<String> goldChunkIds,
        double recallAt10,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double docRecallAt10,
        double deltaRecallAt10VsB0,
        double latencyMs,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean refused
) {}
