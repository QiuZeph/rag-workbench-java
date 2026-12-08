package com.ragworkbench.api;

import com.ragworkbench.contract.EvalGroup;
import com.ragworkbench.error.RagException;

import java.util.List;
import java.util.Optional;

@FunctionalInterface
public interface EvaluationService {
    record Options(String datasetId, List<EvalGroup> groups, Boolean enableJudgeSample) {}
    record Started(String evalJobId) {}

    Started start(Options options);

    default Optional<RagException> failure(String evalJobId) {
        return Optional.empty();
    }
}
