package com.ragworkbench.retrieve;

import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.docstore.SearchHit;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public final class RrfFusion {
    public record Weights(double bm25, double vector, double hyde) {
        public Weights(double bm25, double vector) { this(bm25, vector, .2); }
    }
    public record Entry(SearchHit value, double score, Double bm25, Double vector, Double hyde) {}

    private RrfFusion() {}

    public static Weights queryWeights(boolean shortOrNumbered) {
        return shortOrNumbered ? new Weights(.65, .35) : new Weights(.5, .5);
    }

    public static List<Entry> fuse(List<SearchHit> bm25, List<SearchHit> vector, Weights weights, int k,
                                   List<SearchHit> hyde) {
        var hits = new HashMap<String, Entry>();
        add(hits, bm25, weights.bm25(), k, Stage.BM25);
        add(hits, vector, weights.vector(), k, Stage.VECTOR);
        add(hits, hyde, weights.hyde(), k, Stage.HYDE);
        return hits.values().stream().sorted(Comparator.comparingDouble(Entry::score).reversed()
                .thenComparing(entry -> entry.value().id(), TextUtils::compareIds)).toList();
    }

    private enum Stage { BM25, VECTOR, HYDE }

    private static void add(Map<String, Entry> hits, List<SearchHit> ranked, double weight, int k, Stage stage) {
        var seen = new HashSet<String>();
        for (int rank = 0; rank < ranked.size(); rank++) {
            SearchHit hit = ranked.get(rank);
            if (!seen.add(hit.id())) continue;
            Entry prior = hits.getOrDefault(hit.id(), new Entry(hit, 0, null, null, null));
            hits.put(hit.id(), new Entry(prior.value(), prior.score() + weight / (k + rank + 1),
                    stage == Stage.BM25 ? Double.valueOf(hit.score()) : prior.bm25(),
                    stage == Stage.VECTOR ? Double.valueOf(hit.score()) : prior.vector(),
                    stage == Stage.HYDE ? Double.valueOf(hit.score()) : prior.hyde()));
        }
    }
}
