package com.ragworkbench.storage.docstore;

import com.ragworkbench.contract.ChunkItem;

public record SearchHit(String id, double score, ChunkItem chunk) {}
