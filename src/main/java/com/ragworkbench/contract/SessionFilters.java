package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record SessionFilters(
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> docIds,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> headingPath,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> dateRange
) {
    public SessionFilters {
        if (dateRange != null && dateRange.size() != 2) {
            throw new IllegalArgumentException("dateRange requires a start and an end");
        }
        dateRange = dateRange == null ? null : List.copyOf(dateRange);
    }
}
