package com.ragworkbench.contract;

import java.util.List;

public record EvalReportSummary(
        String id,
        String datasetId,
        long createdAt,
        String corpusVersion,
        String gitSha,
        List<EvalGroup> groups
) {
    public static EvalReportSummary from(EvalReportDetail report) {
        var groups = report.groups();
        return new EvalReportSummary(report.id(), report.datasetId(), report.createdAt(),
                report.corpusVersion(), report.gitSha(), groups == null ? null : List.copyOf(groups));
    }
}
