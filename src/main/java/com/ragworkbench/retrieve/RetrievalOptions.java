package com.ragworkbench.retrieve;

import com.ragworkbench.provider.EvalBudget;
import com.ragworkbench.shared.QueryCacheKey;

import java.util.List;

public record RetrievalOptions(EvalBudget budget, boolean vectorOnly, boolean fixedWeights, boolean fastMode,
                               Integer slaMs, boolean ambiguous, List<String> noHydeTerms, List<String> corpusIds,
                               boolean isolateCache, boolean allowLlm, String domain, boolean rateLimited,
                               boolean strictEmbedding) {
    public RetrievalOptions(EvalBudget budget, boolean vectorOnly, boolean fixedWeights, boolean fastMode,
                            Integer slaMs, boolean ambiguous, List<String> noHydeTerms, List<String> corpusIds,
                            boolean isolateCache, boolean allowLlm, String domain, boolean rateLimited) {
        this(budget, vectorOnly, fixedWeights, fastMode, slaMs, ambiguous, noHydeTerms, corpusIds,
                isolateCache, allowLlm, domain, rateLimited, false);
    }

    public static RetrievalOptions defaults() {
        return new RetrievalOptions(null, false, false, false, null, false, null, null, false, true, null, false, false);
    }

    public RetrievalOptions withStrictEmbedding(boolean strict) {
        return new RetrievalOptions(budget, vectorOnly, fixedWeights, fastMode, slaMs, ambiguous, noHydeTerms,
                corpusIds, isolateCache, allowLlm, domain, rateLimited, strict);
    }

    QueryCacheKey.RetrievalOptions cacheOptions() {
        return new QueryCacheKey.RetrievalOptions(ifEnabled(vectorOnly), ifEnabled(fixedWeights), ifEnabled(fastMode),
                slaMs, ifEnabled(ambiguous), noHydeTerms, domain, allowLlm ? null : false);
    }

    private static Boolean ifEnabled(boolean value) { return value ? Boolean.TRUE : null; }
}
