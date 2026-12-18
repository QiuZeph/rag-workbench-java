package com.ragworkbench.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "rag.langfuse")
public record LangfuseProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String baseUrl,
        @DefaultValue("") String publicKey,
        @DefaultValue("") String secretKey,
        @DefaultValue("512") int maxQueueSize,
        @DefaultValue("2000") long flushIntervalMs,
        @DefaultValue("3000") long timeoutMs,
        @DefaultValue("false") boolean includeRawText
) {
    public LangfuseProperties {
        if (baseUrl == null) baseUrl = "";
        if (publicKey == null) publicKey = "";
        if (secretKey == null) secretKey = "";
        if (maxQueueSize < 16) maxQueueSize = 16;
        if (flushIntervalMs < 100) flushIntervalMs = 100;
        if (timeoutMs < 200) timeoutMs = 200;
    }

    public boolean isConfigured() {
        return enabled && !baseUrl.isBlank() && !publicKey.isBlank() && !secretKey.isBlank();
    }

    public static LangfuseProperties disabled() {
        return new LangfuseProperties(false, "", "", "", 512, 2000, 3000, false);
    }
}
