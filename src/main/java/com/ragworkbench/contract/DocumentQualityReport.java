package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

public record DocumentQualityReport(
        String docId,
        int docVersion,
        String parser,
        String ext,
        String overallStatus,
        int errorCount,
        int reviewCount,
        int warningCount,
        int openReviewCount,
        List<QualityIssue> issues,
        long checkedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String summary
) {
    public static final String STATUS_PASSED = "passed";
    public static final String STATUS_WARNING = "warning";
    public static final String STATUS_REVIEW_REQUIRED = "review_required";
    public static final String STATUS_ERROR = "error";

    public DocumentQualityReport {
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public boolean hasErrors() {
        return errorCount > 0;
    }

    public boolean hasOpenReviewIssues() {
        return openReviewCount > 0;
    }
}
