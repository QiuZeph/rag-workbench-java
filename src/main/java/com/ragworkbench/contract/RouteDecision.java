package com.ragworkbench.contract;

public record RouteDecision(
        RouteIntent intent,
        boolean needsHyde,
        ModelComplexity complexity,
        String reason
) {}
