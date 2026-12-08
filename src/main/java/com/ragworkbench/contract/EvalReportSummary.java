package com.ragworkbench.contract;

import java.util.List;

public record EvalReportSummary(
        String id,
        String datasetId,
        long createdAt,
        String corpusVersion,
        String gitSha,
        List<EvalGroup> groups
) {}
