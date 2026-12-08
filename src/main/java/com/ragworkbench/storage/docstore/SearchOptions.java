package com.ragworkbench.storage.docstore;

import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.shared.AccessPolicy;

import java.util.List;

public record SearchOptions(int limit, List<String> docIds, Double threshold,
                            String accessRole, String department, List<String> headingPath) {
    public SearchOptions {
        if (limit < 0) throw new IllegalArgumentException("Search limit must be nonnegative");
        docIds = docIds == null ? null : List.copyOf(docIds);
        headingPath = headingPath == null ? null : List.copyOf(headingPath);
    }

    boolean empty() {
        return limit == 0 || docIds != null && docIds.isEmpty();
    }

    RetrievalFilters filters() {
        return AccessPolicy.effectiveFilters(new RetrievalFilters(accessRole, department, headingPath));
    }

    double thresholdOr(double defaultValue) {
        return threshold == null ? defaultValue : threshold;
    }
}
