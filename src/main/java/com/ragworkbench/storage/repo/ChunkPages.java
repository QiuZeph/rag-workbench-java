package com.ragworkbench.storage.repo;

import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkPosition;

import java.util.List;
import java.util.Map;

final class ChunkPages {
    private ChunkPages() {}

    static List<Integer> resolve(ChunkItem chunk, Map<String, List<Integer>> requested, List<Integer> previous) {
        var override = requested == null ? null : requested.get(chunk.id());
        if (override != null) return List.copyOf(override);
        if (previous != null) return previous;
        return chunk.positions().stream().map(ChunkPosition::page).toList();
    }
}
