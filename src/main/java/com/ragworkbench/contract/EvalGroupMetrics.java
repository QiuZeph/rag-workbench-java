package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record EvalGroupMetrics(
        EvalGroup group,
        String label,
        int n,
        double recallAt5,
        double recallAt10,
        double precisionAt5,
        double mrr,
        double ndcgAt10,
        double hitRateAt10,
        double p50LatencyMs,
        double avgCitations,
        double noCitationRate,
        double deltaRecallAt10VsB0,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double refusalAccuracy,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double judgeFaithfulness,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double judgeRelevancy,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double judgeCompleteness
) {}
