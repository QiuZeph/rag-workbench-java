package com.ragworkbench.generate;

import java.util.List;

public record AskRequest(String question, Boolean fastMode, String accessRole, String department, List<String> docIds,
                         List<String> headingPath, Integer topK, Boolean bypassCache) {}
