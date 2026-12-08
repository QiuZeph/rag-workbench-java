package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record RetrievalFilters(
        @JsonInclude(JsonInclude.Include.NON_NULL) String accessRole,
        @JsonInclude(JsonInclude.Include.NON_NULL) String department,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> headingPath
) {}
