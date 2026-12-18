package com.ragworkbench.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "rag.enrichment")
public record EnrichmentProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("300") int maxSummaryChars,
        @DefaultValue("8") int maxKeywords
) {
    public EnrichmentProperties {
        if (maxSummaryChars < 50) maxSummaryChars = 300;
        if (maxKeywords < 1) maxKeywords = 8;
    }

    public static EnrichmentProperties defaults() {
        return new EnrichmentProperties(false, 300, 8);
    }
}
