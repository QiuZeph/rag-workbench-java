package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.openapitools.jackson.nullable.JsonNullable;
import java.util.List;

public record CitationItem(
        int index,
        String chunkId,
        String docId,
        String docName,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer docVersion,
        ChunkKind kind,
        String snippet,
        List<String> headingPath,
        List<ChunkPosition> positions,
        JsonNullable<String> imageUrl,
        VerificationStatus verification,
        double supportScore
) {
    public CitationItem {
        imageUrl = imageUrl == null ? JsonNullable.undefined() : imageUrl;
    }
}
