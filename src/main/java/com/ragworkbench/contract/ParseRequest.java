package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record ParseRequest(
        @JsonInclude(JsonInclude.Include.NON_NULL) PipelineType pipelineType,
        @JsonInclude(JsonInclude.Include.NON_NULL) ParserMode parserMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean enableOcrFix,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer parentTarget,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer childTarget,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double overlap
) {}
