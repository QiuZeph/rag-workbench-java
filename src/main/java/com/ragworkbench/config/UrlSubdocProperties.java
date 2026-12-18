package com.ragworkbench.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

@ConfigurationProperties(prefix = "rag.url-subdoc")
public record UrlSubdocProperties(
        @DefaultValue("false") boolean enabled,
        List<String> allowedDomains,
        @DefaultValue("5") int maxLinksPerDoc,
        @DefaultValue("5242880") long maxBytes,
        @DefaultValue("10000") long timeoutMs,
        List<String> allowedContentTypes
) {
    public UrlSubdocProperties {
        allowedDomains = allowedDomains == null ? List.of() : List.copyOf(allowedDomains);
        allowedContentTypes = allowedContentTypes == null || allowedContentTypes.isEmpty()
                ? List.of("text/plain", "text/markdown", "application/pdf")
                : List.copyOf(allowedContentTypes);
        if (maxLinksPerDoc < 1) maxLinksPerDoc = 1;
        if (maxBytes < 1024) maxBytes = 1024;
        if (timeoutMs < 500) timeoutMs = 500;
    }

    public static UrlSubdocProperties disabled() {
        return new UrlSubdocProperties(false, List.of(), 5, 5_242_880L, 10_000L,
                List.of("text/plain", "text/markdown", "application/pdf"));
    }
}
