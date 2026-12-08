package com.ragworkbench.eval;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record EvalQuestion(String id, String query, List<String> goldChunkIds, List<String> goldDocIds,
                           Boolean answerable, Boolean judgeSample, String category, String expectedAnswer,
                           List<String> tags) {
    public EvalQuestion {
        goldChunkIds = List.copyOf(goldChunkIds);
        if (goldDocIds != null) goldDocIds = List.copyOf(goldDocIds);
        if (tags != null) tags = List.copyOf(tags);
    }
}
