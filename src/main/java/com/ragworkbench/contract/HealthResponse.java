package com.ragworkbench.contract;

public record HealthResponse(
        HealthStatus status,
        RagMode mode,
        DocStoreMode docStoreMode,
        Services services,
        Models models,
        long indexedChunks
) {
    public record Services(boolean mysql, boolean redis, boolean elasticsearch, boolean milvus, boolean minio) {}

    public record Models(String fast, String balanced, String premium, String embed, String rerank, String vlmOcr) {}
}
