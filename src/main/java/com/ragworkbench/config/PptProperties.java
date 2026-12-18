package com.ragworkbench.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "rag.ppt")
public record PptProperties(
        @DefaultValue("") String sofficePath,
        @DefaultValue("30000") long timeoutMs,
        @DefaultValue("52428800") long maxOutputBytes
) {
    public PptProperties {
        if (sofficePath == null) sofficePath = "";
        if (timeoutMs < 1000) timeoutMs = 30_000;
        if (maxOutputBytes < 1024) maxOutputBytes = 52_428_800L;
    }

    public static PptProperties defaults() {
        return new PptProperties("", 30_000, 52_428_800L);
    }
}
