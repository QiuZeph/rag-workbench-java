package com.ragworkbench.storage.docstore;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class DocStoreRanking {
    private static final Comparator<SearchHit> SCORE_THEN_ID =
            Comparator.comparingDouble(SearchHit::score).reversed().thenComparing(SearchHit::id);

    private DocStoreRanking() {}

    static List<SearchHit> ranked(Stream<SearchHit> hits, int limit) {
        return hits.sorted(SCORE_THEN_ID).limit(limit).toList();
    }

    static Set<String> parents(List<IndexedChunk> entries) {
        return entries.stream().map(e -> e.chunk().parentId()).filter(id -> id != null && !id.isEmpty())
                .collect(Collectors.toSet());
    }

    static boolean searchable(IndexedChunk entry, Set<String> parents) {
        return entry.searchable() == null ? !parents.contains(entry.chunk().id()) : entry.searchable();
    }

    static boolean nonzero(float[] vector) {
        for (float value : vector) if (value != 0) return true;
        return false;
    }
}
