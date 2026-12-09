package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.HealthStatus;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.json.JsonData;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.shared.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.DoubleUnaryOperator;

public class EsOnlyDocStore implements DocStoreConnection {
    private static final Logger log = LoggerFactory.getLogger(EsOnlyDocStore.class);
    public static final String INDEX = "rag-workbench-chunks-v2";
    protected static final int WRITE_BATCH = 128;
    private static final int VERSION_PAGE = 500;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SourceChunk(ChunkItem chunk) {}

    private final ElasticsearchClient client;
    protected final int dimensions;
    private final boolean indexVectors;
    private boolean indexReady;

    public EsOnlyDocStore(ElasticsearchClient client, int dimensions) {
        this(client, dimensions, true);
    }

    protected EsOnlyDocStore(ElasticsearchClient client, int dimensions, boolean indexVectors) {
        this.client = client;
        this.dimensions = dimensions;
        this.indexVectors = indexVectors;
    }

    @Override
    public void createIndex() {
        ensureEsIndex();
    }

    private synchronized void ensureEsIndex() {
        if (indexReady) return;
        es(() -> {
            if (!client.indices().exists(r -> r.index(INDEX)).value()) {
                try {
                    client.indices().create(r -> r.index(INDEX).withJson(new StringReader(indexDefinition())));
                } catch (ElasticsearchException e) {
                    if (!"resource_already_exists_exception".equals(e.error().type())) throw e;
                }
            }
            return null;
        });
        indexReady = true;
    }

    String indexDefinition() {
        String vector = indexVectors ? """
                ,"vector":{"type":"dense_vector","dims":%d,"similarity":"cosine","index":true}
                """.formatted(dimensions) : "";
        return """
                {"settings":{"number_of_shards":1,"number_of_replicas":0},
                 "mappings":{"dynamic":false,"properties":{
                   "docId":{"type":"keyword"},"chunkId":{"type":"keyword"},"searchable":{"type":"boolean"},
                   "terms":{"type":"text","analyzer":"whitespace"},"chunk":{"type":"object","enabled":false},
                   "department":{"type":"keyword"},"accessRoles":{"type":"keyword"},"headingPath":{"type":"keyword"},
                   "headingText":{"type":"text","analyzer":"whitespace","fields":{"literal":{"type":"keyword"}}}
                   %s}}}
                """.formatted(vector);
    }

    @Override
    public void upsertChunks(List<IndexedChunk> entries, Runnable onMilvus) {
        if (entries.isEmpty()) return;
        ensureEsIndex();
        var parents = DocStoreRanking.parents(entries);
        for (int i = 0; i < entries.size(); i += WRITE_BATCH) {
            var request = new BulkRequest.Builder().index(INDEX).refresh(Refresh.WaitFor);
            for (var entry : entries.subList(i, Math.min(i + WRITE_BATCH, entries.size()))) {
                var chunk = entry.chunk();
                var labels = AccessPolicy.indexedAccess(entry.access());
                var heading = HeadingFields.from(chunk);
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("chunk", chunk);
                source.put("docId", chunk.docId());
                source.put("chunkId", chunk.id());
                source.put("searchable", DocStoreRanking.searchable(entry, parents));
                source.put("department", labels.department());
                source.put("accessRoles", labels.accessRoles());
                source.put("headingPath", heading.headingPath());
                source.put("headingText", heading.headingText());
                source.put("terms", String.join(" ", TextUtils.tokenize(chunk.contentForEmbed())));
                if (indexVectors && entry.hasVector()) source.put("vector", entry.vector());
                request.operations(o -> o.index(b -> b.id(chunk.id()).document(source)));
            }
            if (es(() -> client.bulk(request.build())).errors()) {
                throw failure("ES_BULK_WRITE_FAILED", "Elasticsearch 批量写入失败。");
            }
        }
    }

    @Override
    public long updateAccess(String docId, DocumentAccess access, List<String> chunkIds) {
        ensureEsIndex();
        var labels = AccessPolicy.indexedAccess(access);
        var response = es(() -> client.updateByQuery(r -> r.index(INDEX).refresh(true)
                .query(EsQueries.term("docId", docId))
                .script(s -> s.source("ctx._source.department = params.department; ctx._source.accessRoles = params.accessRoles;")
                        .params("department", JsonData.of(labels.department()))
                        .params("accessRoles", JsonData.of(labels.accessRoles())))));
        if (!response.failures().isEmpty() || Boolean.TRUE.equals(response.timedOut())) {
            throw failure("ES_ACL_UPDATE_FAILED", "Elasticsearch 权限同步未完成。");
        }
        return response.updated() == null ? 0 : response.updated();
    }

    private void deleteWhere(Query query) {
        ensureEsIndex();
        var response = es(() -> client.deleteByQuery(r -> r.index(INDEX).refresh(true).query(query)));
        if (!response.failures().isEmpty() || Boolean.TRUE.equals(response.timedOut())) {
            throw failure("ES_DELETE_FAILED", "Elasticsearch 删除未完成。");
        }
    }

    @Override
    public void deleteByDoc(String docId) {
        deleteWhere(EsQueries.term("docId", docId));
    }

    @Override
    public void deleteChunks(List<String> ids) {
        if (!ids.isEmpty()) deleteWhere(EsQueries.terms("chunkId", ids));
    }

    @Override
    public List<SearchHit> searchBm25(String query, SearchOptions options) {
        var filters = EsQueries.filters(options);
        var terms = List.copyOf(new LinkedHashSet<>(TextUtils.tokenize(query)));
        if (terms.isEmpty() || options.empty()) return List.of();
        return search(EsQueries.bm25(filters, terms, options), options.limit(), score -> score);
    }

    @Override
    public List<SearchHit> searchVector(float[] vector, SearchOptions options) {
        var filters = EsQueries.filters(options);
        if (!DocStoreRanking.nonzero(vector) || options.empty()) return List.of();
        return search(EsQueries.vector(filters, vector, options), options.limit(), score -> 2 * score - 1);
    }

    private List<SearchHit> search(SearchRequest request, int limit, DoubleUnaryOperator score) {
        ensureEsIndex();
        var response = es(() -> client.search(request, SourceChunk.class));
        return DocStoreRanking.ranked(response.hits().hits().stream()
                .filter(hit -> hit.source() != null && hit.source().chunk() != null && hit.score() != null)
                .map(hit -> new SearchHit(hit.id(), score.applyAsDouble(hit.score()), hit.source().chunk())), limit);
    }

    protected Map<String, ChunkItem> hydrate(List<String> ids) {
        var result = new LinkedHashMap<String, ChunkItem>();
        if (ids.isEmpty()) return result;
        var response = es(() -> client.mget(r -> r.index(INDEX).ids(ids).sourceIncludes("chunk"), SourceChunk.class));
        for (var item : response.docs()) {
            if (item._kind() == MultiGetResponseItem.Kind.Failure) {
                throw failure("ES_MGET_FAILED", "Elasticsearch 切块查询失败。");
            }
            var doc = item.result();
            if (doc.found() && doc.source() != null && doc.source().chunk() != null) {
                result.put(doc.id(), doc.source().chunk());
            }
        }
        return result;
    }

    @Override
    public long count() {
        ensureEsIndex();
        return es(() -> client.count(r -> r.index(INDEX))).count();
    }

    @Override
    public Map<String, Integer> versionsByDoc(String docId) {
        ensureEsIndex();
        var versions = new LinkedHashMap<String, Integer>();
        var query = new SearchRequest.Builder().index(INDEX).size(VERSION_PAGE)
                .source(src -> src.filter(f -> f.includes("chunk.version")))
                .sort(s -> s.field(f -> f.field("chunkId").order(SortOrder.Asc)))
                .query(EsQueries.term("docId", docId));
        for (;;) {
            var request = query.build();
            var hits = es(() -> client.search(request, SourceChunk.class)).hits().hits();
            for (var hit : hits) {
                var item = Objects.requireNonNull(hit.source()).chunk();
                versions.put(hit.id(), item.version());
            }
            if (hits.size() < VERSION_PAGE) return versions;
            // SDK builders are single-use. Copy the request fields and advance its cursor.
            var after = hits.getLast().sort();
            query = new SearchRequest.Builder().index(INDEX).size(VERSION_PAGE)
                    .source(src -> src.filter(f -> f.includes("chunk.version")))
                    .sort(s -> s.field(f -> f.field("chunkId").order(SortOrder.Asc)))
                    .query(EsQueries.term("docId", docId)).searchAfter(after);
        }
    }

    @Override
    public DocStoreHealth health() {
        try {
            return new DocStoreHealth(client.cluster().health().status() != HealthStatus.Red, false);
        } catch (IOException | RuntimeException e) {
            return new DocStoreHealth(false, false);
        }
    }

    private static <T> T es(IoCall<T> call) {
        try {
            return call.get();
        } catch (IOException | ElasticsearchException e) {
            log.warn("Elasticsearch request failed: {}", e.getMessage(), e);
            throw failure("ES_ERROR", "Elasticsearch 请求失败。");
        }
    }

    protected static RagException failure(String code, String message) {
        return new RagException(code, message, HttpStatus.BAD_GATEWAY, true, Map.of());
    }

    @FunctionalInterface
    private interface IoCall<T> {
        T get() throws IOException;
    }
}
