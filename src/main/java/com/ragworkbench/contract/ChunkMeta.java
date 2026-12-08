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
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean lowConfidence
) {}
