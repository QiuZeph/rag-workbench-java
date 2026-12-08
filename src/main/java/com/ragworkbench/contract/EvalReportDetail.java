package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record EvalReportDetail(
        String id,
        String datasetId,
        long createdAt,
        String corpusVersion,
        String gitSha,
        List<EvalGroup> groups,
        List<EvalGroupMetrics> metrics,
        List<EvalQuestionDiff> questions,
        EvalModels models,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<EvalJudgeSample> judgeSamples,
        @JsonInclude(JsonInclude.Include.NON_NULL) String datasetVersion,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<EvalSubsetMetrics> subsets
) {}
