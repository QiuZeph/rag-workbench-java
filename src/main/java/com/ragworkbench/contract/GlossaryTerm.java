package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record GlossaryTerm(
        @JsonInclude(JsonInclude.Include.NON_NULL) String id,
        String term,
        List<String> synonyms,
        String definition,
        List<String> contextTags,
        String domain,
        @JsonInclude(JsonInclude.Include.NON_NULL) String usageExample,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> stopWords
) {}
