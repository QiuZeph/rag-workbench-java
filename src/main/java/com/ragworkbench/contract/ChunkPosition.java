package com.ragworkbench.contract;

import java.util.List;

public record ChunkPosition(int page, List<Double> rect, List<Double> pageSize) {
    public ChunkPosition {
        if (page < 1 || rect == null || rect.size() != 4 || pageSize == null || pageSize.size() != 2) {
            throw new IllegalArgumentException("Chunk position requires a 1-based page, four coordinates and two page dimensions");
        }
        rect = List.copyOf(rect);
        pageSize = List.copyOf(pageSize);
    }
}
