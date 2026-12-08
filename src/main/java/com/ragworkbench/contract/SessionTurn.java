package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record SessionTurn(
        SessionRole role,
        String text,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<CitationItem> citations,
        long at
) {}
