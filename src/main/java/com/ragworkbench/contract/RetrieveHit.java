package com.ragworkbench.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record RetrieveHit(
        String chunkId,
        String docId,
        String docName,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer docVersion,
        ChunkKind kind,
        String snippet,
        @JsonInclude(JsonInclude.Include.NON_NULL) String parentContent,
        List<ChunkPosition> positions,
        List<String> headingPath,
        RetrieveScores scores
) {}
