package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

public record QualityIssue(
        String id,
        String code,
        QualitySeverity severity,
        String docId,
        int docVersion,
        @JsonInclude(JsonInclude.Include.NON_NULL) String blockId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String chunkId,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer page,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Double> bbox,
        String reason,
        @JsonInclude(JsonInclude.Include.NON_NULL) String actualValue,
        @JsonInclude(JsonInclude.Include.NON_NULL) String threshold,
        String suggestion,
        String status
) {
    public static final String STATUS_OPEN = "open";
    public static final String STATUS_RESOLVED = "resolved";
    public static final String STATUS_ACKNOWLEDGED = "acknowledged";

    public QualityIssue {
        bbox = bbox == null ? null : List.copyOf(bbox);
        status = status == null || status.isBlank() ? STATUS_OPEN : status;
    }

    public QualityIssue withStatus(String nextStatus) {
        return new QualityIssue(id, code, severity, docId, docVersion, blockId, chunkId, page, bbox,
                reason, actualValue, threshold, suggestion, nextStatus);
    }
}
