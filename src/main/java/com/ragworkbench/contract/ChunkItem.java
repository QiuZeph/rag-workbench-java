package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.openapitools.jackson.nullable.JsonNullable;
import java.util.List;

public record ChunkItem(
        String id,
        String docId,
        String docName,
        int ordinal,
        ChunkKind kind,
        String content,
        String contentForEmbed,
        @JsonInclude(JsonInclude.Include.ALWAYS) String parentId,
        List<ChunkPosition> positions,
        List<String> headingPath,
        JsonNullable<String> imageUrl,
        int tokens,
        int version,
        boolean needsReview,
        ChunkMeta meta
) {
    public ChunkItem {
        imageUrl = imageUrl == null ? JsonNullable.undefined() : imageUrl;
    }
}
