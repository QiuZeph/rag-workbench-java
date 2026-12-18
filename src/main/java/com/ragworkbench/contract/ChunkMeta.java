package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record ChunkMeta(
        @JsonInclude(JsonInclude.Include.NON_NULL) String parser,
        @JsonInclude(JsonInclude.Include.NON_NULL) PipelineType pipelineType,
        @JsonInclude(JsonInclude.Include.NON_NULL) String clauseNo,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer tableRows,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> tableSpanPages,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean tableHeaderDeduped,
        @JsonInclude(JsonInclude.Include.NON_NULL) String tableHtml,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean ocrFixed,
        @JsonInclude(JsonInclude.Include.NON_NULL) String ocrDiffSummary,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean lowConfidence,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> sourceBlockIds,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> qualityIssueCodes,
        @JsonInclude(JsonInclude.Include.NON_NULL) String qualitySeverity,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sheetName,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowStart,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowEnd
) {
    public ChunkMeta(String parser, PipelineType pipelineType, String clauseNo, Integer tableRows,
                     List<Integer> tableSpanPages, Boolean tableHeaderDeduped, String tableHtml,
                     Boolean ocrFixed, String ocrDiffSummary, Boolean lowConfidence) {
        this(parser, pipelineType, clauseNo, tableRows, tableSpanPages, tableHeaderDeduped, tableHtml,
                ocrFixed, ocrDiffSummary, lowConfidence, null, null, null, null, null, null);
    }

    public ChunkMeta withQuality(List<String> issueCodes, String severity) {
        return new ChunkMeta(parser, pipelineType, clauseNo, tableRows, tableSpanPages, tableHeaderDeduped,
                tableHtml, ocrFixed, ocrDiffSummary, lowConfidence, sourceBlockIds,
                issueCodes == null || issueCodes.isEmpty() ? null : List.copyOf(issueCodes),
                severity, sheetName, rowStart, rowEnd);
    }

    public ChunkMeta withSourceBlocks(List<String> blockIds) {
        return new ChunkMeta(parser, pipelineType, clauseNo, tableRows, tableSpanPages, tableHeaderDeduped,
                tableHtml, ocrFixed, ocrDiffSummary, lowConfidence,
                blockIds == null || blockIds.isEmpty() ? null : List.copyOf(blockIds),
                qualityIssueCodes, qualitySeverity, sheetName, rowStart, rowEnd);
    }
}
