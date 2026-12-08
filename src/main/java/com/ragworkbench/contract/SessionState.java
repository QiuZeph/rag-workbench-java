package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

public record SessionState(
        String sessionId,
        List<SessionTurn> turns,
        String resolvedQuery,
        Map<String, String> entities,
        SessionFilters filters,
        List<CitationItem> lastCitations,
        @JsonInclude(JsonInclude.Include.NON_NULL) HydeCache hydeCache
) {
    public record HydeCache(String query, String doc, long at) {}
}
