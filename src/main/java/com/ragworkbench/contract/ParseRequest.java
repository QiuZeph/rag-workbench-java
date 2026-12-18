package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record ParseRequest(
        @JsonInclude(JsonInclude.Include.NON_NULL) PipelineType pipelineType,
        @JsonInclude(JsonInclude.Include.NON_NULL) ParserMode parserMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableOcrFix,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer parentTarget,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer childTarget,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double overlap,
        @JsonInclude(JsonInclude.Include.NON_NULL) String xlsxMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer xlsxRowsPerChunk,
        @JsonInclude(JsonInclude.Include.NON_NULL) String xlsxQuestionCol,
        @JsonInclude(JsonInclude.Include.NON_NULL) String xlsxAnswerCol,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableUrlSubdocs
) {
    public ParseRequest(PipelineType pipelineType, ParserMode parserMode, Boolean enableOcrFix,
                        Integer parentTarget, Integer childTarget, Double overlap) {
        this(pipelineType, parserMode, enableOcrFix, parentTarget, childTarget, overlap,
                null, null, null, null, null);
    }
}
