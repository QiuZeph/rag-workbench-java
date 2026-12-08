package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.shared.DocumentAccess;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.GetLoadStateReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public class HybridDualDocStore extends EsOnlyDocStore {
    public static final String COLLECTION = "rag_workbench_chunks_v2";
    private static final List<String> ACL_ROW_FIELDS = List.of("id", "docId", "searchable", "vector", "headingText");
    private static final Gson GSON = new Gson();

    private final Supplier<MilvusClientV2> milvus;
    private boolean collectionReady;

    public HybridDualDocStore(ElasticsearchClient es, MilvusClientV2 milvus, int dimensions) {
        this(es, () -> milvus, dimensions);
    }

    HybridDualDocStore(ElasticsearchClient es, Supplier<MilvusClientV2> milvus, int dimensions) {
        super(es, dimensions, false);
        this.milvus = milvus;
    }

    @Override
    public void createIndex() {
        super.createIndex();
        ensureCollection();
    }

    private synchronized void ensureCollection() {
        if (collectionReady) return;
        var client = milvus.get();
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(COLLECTION).build())) {
            client.createCollection(collectionDefinition());
        }
        if (!client.getLoadState(GetLoadStateReq.builder().collectionName(COLLECTION).build())) {
            client.loadCollection(LoadCollectionReq.builder().collectionName(COLLECTION).sync(true).timeout(30000L).build());
        }
        collectionReady = true;
    }

    CreateCollectionReq collectionDefinition() {
        var schema = MilvusClientV2.CreateSchema();
        schema.addField(AddFieldReq.builder().fieldName("id").dataType(DataType.VarChar)
                .isPrimaryKey(true).autoID(false).maxLength(128).build());
        schema.addField(AddFieldReq.builder().fieldName("docId").dataType(DataType.VarChar).maxLength(128).build());
        schema.addField(AddFieldReq.builder().fieldName("searchable").dataType(DataType.Bool).build());
        schema.addField(AddFieldReq.builder().fieldName("department").dataType(DataType.VarChar).maxLength(64).build());
        schema.addField(AddFieldReq.builder().fieldName("accessRoles").dataType(DataType.Array)
                .elementType(DataType.VarChar).maxLength(64).maxCapacity(32).build());
        schema.addField(AddFieldReq.builder().fieldName("headingText").dataType(DataType.VarChar).maxLength(512).build());
        schema.addField(AddFieldReq.builder().fieldName("vector").dataType(DataType.FloatVector).dimension(dimensions).build());
        var index = IndexParam.builder().fieldName("vector").indexName("rag_hnsw")
                .indexType(IndexParam.IndexType.HNSW).metricType(IndexParam.MetricType.COSINE)
                .extraParams(Map.of("M", 16, "efConstruction", 100)).build();
        return CreateCollectionReq.builder().collectionName(COLLECTION).collectionSchema(schema)
                .autoID(false).enableDynamicField(false).indexParams(List.of(index)).build();
    }

    @Override
    public void upsertChunks(List<IndexedChunk> entries, Runnable onMilvus) {
        if (entries.isEmpty()) return;
        createIndex();
        super.upsertChunks(entries, onMilvus);
        if (onMilvus != null) onMilvus.run();
        var parents = DocStoreRanking.parents(entries);
        for (int i = 0; i < entries.size(); i += WRITE_BATCH) {
            var batch = entries.subList(i, Math.min(i + WRITE_BATCH, entries.size()));
            var rows = new ArrayList<JsonObject>();
            var empty = new ArrayList<String>();
            for (var entry : batch) {
                var chunk = entry.chunk();
                if (entry.hasVector()) {
                    var labels = AccessPolicy.indexedAccess(entry.access());
                    rows.add(GSON.toJsonTree(Map.of("id", chunk.id(), "docId", chunk.docId(),
                            "searchable", DocStoreRanking.searchable(entry, parents), "vector", entry.vector(),
                            "headingText", HeadingFields.from(chunk).headingText(),
                            "department", labels.department(), "accessRoles", labels.accessRoles())).getAsJsonObject());
                } else {
                    empty.add(chunk.id());
                }
            }
            upsert(rows, "MILVUS_BULK_WRITE_FAILED", "Milvus 批量写入失败。");
            if (!empty.isEmpty()) deleteMilvus("id in " + MilvusFilters.json(empty));
        }
    }

    @Override
    public long updateAccess(String docId, DocumentAccess access, List<String> chunkIds) {
        createIndex();
        var labels = AccessPolicy.indexedAccess(access);
        for (int i = 0; i < chunkIds.size(); i += WRITE_BATCH) {
            var batch = chunkIds.subList(i, Math.min(i + WRITE_BATCH, chunkIds.size()));
            var query = QueryReq.builder().collectionName(COLLECTION).consistencyLevel(ConsistencyLevel.STRONG)
                    .filter("docId == " + MilvusFilters.json(docId) + " and id in " + MilvusFilters.json(batch))
                    .outputFields(ACL_ROW_FIELDS).limit(batch.size()).build();
            var rows = milvus.get().query(query).getQueryResults().stream().map(result -> {
                var row = GSON.toJsonTree(result.getEntity()).getAsJsonObject();
                row.addProperty("department", labels.department());
                row.add("accessRoles", GSON.toJsonTree(labels.accessRoles()));
                return row;
            }).toList();
            upsert(rows, "MILVUS_ACL_UPDATE_FAILED", "Milvus 权限同步未完成。");
        }
        return super.updateAccess(docId, access, chunkIds);
    }

    private void upsert(List<JsonObject> rows, String code, String message) {
        if (rows.isEmpty()) return;
        var response = milvus.get().upsert(UpsertReq.builder().collectionName(COLLECTION).data(rows).build());
        if (response.getUpsertCnt() != rows.size()) throw failure(code, message);
    }

    @Override
    public void deleteByDoc(String docId) {
        createIndex();
        deleteMilvus("docId == " + MilvusFilters.json(docId));
        super.deleteByDoc(docId);
    }

    @Override
    public void deleteChunks(List<String> ids) {
        if (ids.isEmpty()) return;
        createIndex();
        for (int i = 0; i < ids.size(); i += 500) {
            var batch = ids.subList(i, Math.min(i + 500, ids.size()));
            deleteMilvus("id in " + MilvusFilters.json(batch));
            super.deleteChunks(batch);
        }
    }

    private void deleteMilvus(String filter) {
        milvus.get().delete(DeleteReq.builder().collectionName(COLLECTION).filter(filter).build());
    }

    @Override
    public List<SearchHit> searchVector(float[] vector, SearchOptions options) {
        String filter = MilvusFilters.search(options);
        if (!DocStoreRanking.nonzero(vector) || options.empty()) return List.of();
        createIndex();
        var request = SearchReq.builder().collectionName(COLLECTION).annsField("vector")
                .data(List.of(new FloatVec(vector))).limit(options.limit())
                .metricType(IndexParam.MetricType.COSINE).consistencyLevel(ConsistencyLevel.STRONG)
                .filter(filter).searchParams(Map.of("ef", Math.max(64, options.limit() * 2))).build();
        var groups = milvus.get().search(request).getSearchResults();
        if (groups.isEmpty()) return List.of();
        var hits = groups.getFirst().stream().filter(hit -> hit.getScore() >= options.thresholdOr(.1)).toList();
        Map<String, ChunkItem> chunks = hydrate(hits.stream().map(hit -> hit.getId().toString()).toList());
        return DocStoreRanking.ranked(hits.stream().map(hit -> {
            String id = hit.getId().toString();
            return new SearchHit(id, hit.getScore(), chunks.get(id));
        }).filter(hit -> hit.chunk() != null), options.limit());
    }

    @Override
    public DocStoreHealth health() {
        boolean elasticsearch = super.health().elasticsearch();
        try {
            return new DocStoreHealth(elasticsearch, milvus.get().checkHealth().getIsHealthy());
        } catch (RuntimeException e) {
            return new DocStoreHealth(elasticsearch, false);
        }
    }
}
