package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record EvalJudgeSample(
        String questionId,
        EvalGroup group,
        double faithfulness,
        double relevancy,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double completeness
) {}
