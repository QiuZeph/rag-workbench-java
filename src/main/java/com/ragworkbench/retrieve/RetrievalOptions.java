package com.ragworkbench.retrieve;

import com.ragworkbench.provider.EvalBudget;
import com.ragworkbench.shared.QueryCacheKey;

import java.util.List;

public record RetrievalOptions(EvalBudget budget, boolean vectorOnly, boolean fixedWeights, boolean fastMode,
                               Integer slaMs, boolean ambiguous, List<String> noHydeTerms, List<String> corpusIds,
                               boolean isolateCache, boolean allowLlm, String domain, boolean rateLimited) {
    public static RetrievalOptions defaults() {
        return new RetrievalOptions(null, false, false, false, null, false, null, null, false, true, null, false);
    }

    QueryCacheKey.RetrievalOptions cacheOptions() {
        return new QueryCacheKey.RetrievalOptions(ifEnabled(vectorOnly), ifEnabled(fixedWeights), ifEnabled(fastMode),
                slaMs, ifEnabled(ambiguous), noHydeTerms, domain, allowLlm ? null : false);
    }

    private static Boolean ifEnabled(boolean value) { return value ? Boolean.TRUE : null; }
}
