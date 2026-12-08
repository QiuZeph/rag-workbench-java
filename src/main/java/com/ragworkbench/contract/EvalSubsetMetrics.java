package com.ragworkbench.contract;

public record EvalSubsetMetrics(
        EvalGroup group,
        EvalSubset subset,
        int n,
        double recallAt10,
        double deltaRecallAt10VsB0
) {}
