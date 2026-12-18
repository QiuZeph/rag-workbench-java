package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record DocumentItem(
        String id,
        String name,
        String ext,
        long bytes,
        String sha256,
        int version,
        DocumentStatus status,
        PipelineType pipelineType,
        @JsonInclude(JsonInclude.Include.ALWAYS) String parser,
        @JsonInclude(JsonInclude.Include.ALWAYS) String chunker,
        @JsonInclude(JsonInclude.Include.ALWAYS) Integer pageCount,
        int chunkCount,
        int needsReviewCount,
        @JsonInclude(JsonInclude.Include.ALWAYS) String errorMsg,
        @JsonInclude(JsonInclude.Include.NON_NULL) String department,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> accessRoles,
        long createdAt,
        long updatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) ReviewMode reviewMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) String qualityStatus,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer qualityIssueCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String approvalSource,
        @JsonInclude(JsonInclude.Include.NON_NULL) String approvedBy,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long approvedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String layoutSnapshotKey,
        @JsonInclude(JsonInclude.Include.NON_NULL) String qualityReportKey
) {
    public DocumentItem(String id, String name, String ext, long bytes, String sha256, int version,
                        DocumentStatus status, PipelineType pipelineType, String parser, String chunker,
                        Integer pageCount, int chunkCount, int needsReviewCount, String errorMsg,
                        String department, List<String> accessRoles, long createdAt, long updatedAt) {
        this(id, name, ext, bytes, sha256, version, status, pipelineType, parser, chunker, pageCount,
                chunkCount, needsReviewCount, errorMsg, department, accessRoles, createdAt, updatedAt,
                null, null, null, null, null, null, null, null);
    }

    public DocumentItem withReviewAndArtifacts(ReviewMode reviewMode, String qualityStatus, Integer qualityIssueCount,
                                               String approvalSource, String approvedBy, Long approvedAt,
                                               String layoutSnapshotKey, String qualityReportKey) {
        return new DocumentItem(id, name, ext, bytes, sha256, version, status, pipelineType, parser, chunker,
                pageCount, chunkCount, needsReviewCount, errorMsg, department, accessRoles, createdAt, updatedAt,
                reviewMode, qualityStatus, qualityIssueCount, approvalSource, approvedBy, approvedAt,
                layoutSnapshotKey, qualityReportKey);
    }
}
