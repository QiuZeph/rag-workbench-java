package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

public record Verification(
        DegradeLevel degradeLevel,
        Gates gates,
        @JsonInclude(JsonInclude.Include.ALWAYS) String notice
) {
    public record Gates(GateResult g1Retrieval, GateResult g2Citation, GateResult g3StringMatch, GateResult g4Semantic) {}
}
