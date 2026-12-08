package com.ragworkbench.storage.docstore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.shared.TextUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockDocStore implements DocStoreConnection {
    private record Row(ChunkItem chunk, float[] vector, boolean searchable, DocumentAccess access,
                       String heading, List<String> tokens, Map<String, Long> termCounts) {
        Row withAccess(DocumentAccess labels) {
            return new Row(chunk, vector, searchable, labels, heading, tokens, termCounts);
        }
    }

    private final ObjectMapper json;
    private final Map<String, Row> rows = new LinkedHashMap<>();

    public MockDocStore(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public void createIndex() {}

    @Override
    public synchronized void upsertChunks(List<IndexedChunk> chunks, Runnable onMilvus) {
        var parents = DocStoreRanking.parents(chunks);
        for (var entry : chunks) {
            var chunk = copy(entry.chunk());
            var tokens = TextUtils.tokenize(chunk.contentForEmbed());
            var counts = tokens.stream().collect(Collectors.groupingBy(t -> t, Collectors.counting()));
            rows.put(chunk.id(), new Row(chunk, entry.vector(), DocStoreRanking.searchable(entry, parents),
                    AccessPolicy.indexedAccess(entry.access()), HeadingFields.from(chunk).headingText(), tokens, counts));
        }
    }

    @Override
    public synchronized long updateAccess(String docId, DocumentAccess access, List<String> chunkIds) {
        var labels = AccessPolicy.indexedAccess(access);
        long count = 0;
        for (var entry : rows.entrySet()) {
            var row = entry.getValue();
            if (row.chunk().docId().equals(docId)) {
                entry.setValue(row.withAccess(labels));
                count++;
            }
        }
        return count;
    }

    @Override
    public synchronized void deleteByDoc(String docId) {
        rows.values().removeIf(row -> row.chunk().docId().equals(docId));
    }

    @Override
    public synchronized void deleteChunks(List<String> ids) {
        ids.forEach(rows::remove);
    }

    private synchronized List<Row> eligible(SearchOptions options) {
        var filters = options.filters();
        if (options.empty()) return List.of();
        Set<String> docs = options.docIds() == null ? null : Set.copyOf(options.docIds());
        Set<String> parents = rows.values().stream().map(row -> row.chunk().parentId()).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return rows.values().stream().filter(row -> row.searchable() && !parents.contains(row.chunk().id()))
                .filter(row -> docs == null || docs.contains(row.chunk().docId()))
                .filter(row -> filters.accessRole() == null || row.access().accessRoles().contains("all")
                        || row.access().accessRoles().contains(filters.accessRole()))
                .filter(row -> filters.department() == null || filters.department().equals(row.access().department()))
                .filter(row -> filters.headingPath() == null || filters.headingPath().stream().allMatch(row.heading()::contains))
                .toList();
    }

    @Override
    public List<SearchHit> searchBm25(String query, SearchOptions options) {
        var corpus = eligible(options);
        var terms = new LinkedHashSet<>(TextUtils.tokenize(query));
        if (terms.isEmpty() || corpus.isEmpty()) return List.of();
        double average = corpus.stream().mapToInt(r -> r.tokens().size()).average().orElse(1);
        double averageLength = average == 0 ? 1 : average;
        var idfs = new HashMap<String, Double>();
        for (String term : terms) {
            long df = corpus.stream().filter(r -> r.termCounts().containsKey(term)).count();
            idfs.put(term, Math.log(1 + (corpus.size() - df + .5) / (df + .5)));
        }
        return DocStoreRanking.ranked(corpus.stream().map(row -> {
            double score = 0;
            int matched = 0;
            for (String term : terms) {
                long tf = row.termCounts().getOrDefault(term, 0L);
                if (tf == 0) continue;
                matched++;
                score += idfs.get(term) * 2.2 * tf / (tf + 1.2 * (.25 + .75 * row.tokens().size() / averageLength));
            }
            if (score <= 0 || (double) matched / terms.size() < options.thresholdOr(.3)) return null;
            return new SearchHit(row.chunk().id(), score, row.chunk());
        }).filter(Objects::nonNull), options.limit()).stream().map(this::copyHit).toList();
    }

    @Override
    public List<SearchHit> searchVector(float[] vector, SearchOptions options) {
        var corpus = eligible(options);
        if (!DocStoreRanking.nonzero(vector)) return List.of();
        return DocStoreRanking.ranked(corpus.stream().map(r ->
                        new SearchHit(r.chunk().id(), TextUtils.cosine(r.vector(), vector), r.chunk()))
                .filter(hit -> hit.score() >= options.thresholdOr(.1)), options.limit())
                .stream().map(this::copyHit).toList();
    }

    @Override
    public synchronized long count() {
        return rows.size();
    }

    @Override
    public synchronized Map<String, Integer> versionsByDoc(String docId) {
        var versions = new LinkedHashMap<String, Integer>();
        rows.values().stream().filter(row -> row.chunk().docId().equals(docId))
                .forEach(row -> versions.put(row.chunk().id(), row.chunk().version()));
        return versions;
    }

    @Override
    public DocStoreHealth health() {
        return new DocStoreHealth(true, true);
    }

    private SearchHit copyHit(SearchHit hit) {
        return new SearchHit(hit.id(), hit.score(), copy(hit.chunk()));
    }

    private ChunkItem copy(ChunkItem item) {
        return json.convertValue(item, ChunkItem.class);
    }
}
