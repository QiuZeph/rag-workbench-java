package com.ragworkbench.contract;

public record EvalModels(
        String embedding,
        int embeddingDimensions,
        String rerank,
        String llm
) {}
