package com.ragworkbench.contract;

public record TermHit(
        String surface,
        String term,
        String definition,
        double score
) {}
