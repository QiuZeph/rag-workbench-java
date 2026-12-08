package com.ragworkbench.api;

import com.ragworkbench.contract.EvalGroup;

import java.util.List;

@FunctionalInterface
public interface EvaluationService {
    record Options(String datasetId, List<EvalGroup> groups, Boolean enableJudgeSample) {}
    record Started(String evalJobId) {}

    Started start(Options options);
}
