package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.openapitools.jackson.nullable.JsonNullable;
import java.util.List;

public record RetrieveDebugResult(
        String originalQuery,
        String rewrittenQuery,
        List<String> expansionTerms,
        List<TermHit> termHits,
        RouteDecision route,
        JsonNullable<String> hydeDoc,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hydeRollback,
        boolean relaxPass,
        List<RetrieveHit> bm25Top,
        List<RetrieveHit> vectorTop,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<RetrieveHit> hydeTop,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cacheHit,
        @JsonInclude(JsonInclude.Include.NON_NULL) RetrievalFilters appliedFilters,
        List<RetrieveHit> rrfTop,
        List<RetrieveHit> finalTop,
        RetrieveTimingsMs timingsMs
) {
    public RetrieveDebugResult {
        hydeDoc = hydeDoc == null ? JsonNullable.undefined() : hydeDoc;
    }
}
