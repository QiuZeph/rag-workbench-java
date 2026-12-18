package com.ragworkbench.generate;

import com.ragworkbench.contract.ChatMode;

import java.util.List;

public record AskRequest(String question, Boolean fastMode, String accessRole, String department, List<String> docIds,
                         List<String> headingPath, Integer topK, Boolean bypassCache, ChatMode mode) {
    public AskRequest(String question, Boolean fastMode, String accessRole, String department, List<String> docIds,
                      List<String> headingPath, Integer topK, Boolean bypassCache) {
        this(question, fastMode, accessRole, department, docIds, headingPath, topK, bypassCache, null);
    }
}
