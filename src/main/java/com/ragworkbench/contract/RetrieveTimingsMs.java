package com.ragworkbench.contract;

public record RetrieveTimingsMs(
        double route,
        double glossary,
        double hyde,
        double bm25,
        double vector,
        double rrf,
        double rerank,
        double total
) {}
