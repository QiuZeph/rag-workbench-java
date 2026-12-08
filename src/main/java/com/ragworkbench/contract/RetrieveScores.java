package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public record RetrieveScores(
        @JsonInclude(JsonInclude.Include.NON_NULL) Double bm25,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double vector,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double rrf,
        @JsonInclude(JsonInclude.Include.NON_NULL) Double rerank,
        @JsonProperty("final") double finalScore
) {}
