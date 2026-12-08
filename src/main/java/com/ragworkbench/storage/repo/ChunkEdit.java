package com.ragworkbench.storage.repo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

public record ChunkEdit(String id, String chunkId, String field, JsonNode before, JsonNode after, long at,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}
