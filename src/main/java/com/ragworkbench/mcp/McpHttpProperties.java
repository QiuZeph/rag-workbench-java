package com.ragworkbench.mcp;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("rag.mcp.http")
public record McpHttpProperties(
        @DefaultValue("1048576") int maxBodyBytes,
        @DefaultValue("20") int maxBatchSize,
        @DefaultValue("16") int maxConcurrentCalls,
        @DefaultValue("30000") long requestTimeoutMs
) {
    public McpHttpProperties {
        if (maxBodyBytes < 1 || maxBatchSize < 1 || maxConcurrentCalls < 1 || requestTimeoutMs < 1) {
            throw new IllegalArgumentException("MCP HTTP limits must be positive");
        }
    }
}
