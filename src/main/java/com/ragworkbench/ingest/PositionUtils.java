package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkPosition;

import java.util.Comparator;
import java.util.List;

public final class PositionUtils {
    private PositionUtils() {}

    public static List<ChunkPosition> mergePositions(List<ChunkPosition> positions) {
        return positions.stream().filter(PositionUtils::valid).distinct()
                .sorted(Comparator.comparingInt(ChunkPosition::page)
                        .thenComparingDouble(p -> p.rect().get(2))
                        .thenComparingDouble(p -> p.rect().get(0))).toList();
    }

    public static boolean valid(ChunkPosition position) {
        if (position == null || position.page() < 1) return false;
        var rect = position.rect();
        var size = position.pageSize();
        return rect.stream().allMatch(Double::isFinite) && size.stream().allMatch(Double::isFinite)
                && 0 <= rect.get(0) && rect.get(0) < rect.get(1) && rect.get(1) <= size.get(0)
                && 0 <= rect.get(2) && rect.get(2) < rect.get(3) && rect.get(3) <= size.get(1);
    }
}
