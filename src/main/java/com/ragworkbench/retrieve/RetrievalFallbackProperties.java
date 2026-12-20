package com.ragworkbench.retrieve;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("rag.retrieval.embedding-fallback")
public record RetrievalFallbackProperties(
        @DefaultValue("false") boolean enabled
) {
    public static RetrievalFallbackProperties disabled() {
        return new RetrievalFallbackProperties(false);
    }
}
