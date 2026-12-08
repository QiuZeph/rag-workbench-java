package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.Endpoint;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import com.ragworkbench.shared.DocumentAccess;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import io.milvus.v2.service.vector.response.UpsertResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static com.ragworkbench.Phase1Fixtures.chunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HybridDualDocStoreTest {
    private final ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
    private final MilvusClientV2 milvus = mock(MilvusClientV2.class);
    private final HybridDualDocStore store = new HybridDualDocStore(new ElasticsearchClient(transport), milvus, 1024);

    @BeforeEach
    void assumeExistingCollectionIsLoaded() {
        when(milvus.hasCollection(any())).thenReturn(true);
        when(milvus.getLoadState(any())).thenReturn(true);
    }

    @Test
    void usesStrongSearchAndHydratesOnlyThresholdPassingIdsInStableOrder() throws Exception {
        when(milvus.search(any())).thenReturn(SearchResp.builder().searchResults(List.of(List.of(
                result("b", .8f), result("a", .8f), result("missing", .5f), result("weak", .09f)))).build());
        when(transport.performRequest(any(), any(), any())).thenAnswer(call -> {
            Object request = call.getArgument(0);
            if (request instanceof MgetRequest mget) {
                Endpoint<MgetRequest, ?, ?> endpoint = call.getArgument(1);
                assertThat(endpoint.requestUrl(mget)).isEqualTo("/rag-workbench-chunks-v2/_mget");
                assertThat(endpoint.queryParameters(mget)).containsEntry("_source_includes", "chunk");
                assertThat(mget.ids()).containsExactly("b", "a", "missing");
                return MgetResponse.<EsOnlyDocStore.SourceChunk>of(r -> r.docs(List.of(
                        found("a"), found("b"), MultiGetResponseItem.of(d -> d.result(
                                item -> item.index(EsOnlyDocStore.INDEX).id("missing").found(false))))));
            }
            return new BooleanResponse(true);
        });

        var hits = store.searchVector(new float[]{1, 0}, new SearchOptions(36, List.of("d"), null, "reader", "ops", null));
        assertThat(hits).extracting(SearchHit::id).containsExactly("a", "b");
        assertThat(hits.getFirst().chunk().content()).isEqualTo("contents of a");
        var request = ArgumentCaptor.forClass(SearchReq.class);
        verify(milvus).search(request.capture());
        assertThat(request.getValue().getConsistencyLevel()).isEqualTo(ConsistencyLevel.STRONG);
        assertThat(request.getValue().getMetricType()).isEqualTo(IndexParam.MetricType.COSINE);
        assertThat(request.getValue().getSearchParams()).containsEntry("ef", 72);
        assertThat(request.getValue().getFilter()).contains("array_contains", "docId in [\"d\"]", "department == \"ops\"");
    }

    @Test
    void hotUpdatesAclIn128RowBatchesAndReusesStoredVectorBeforeUpdatingEs() throws Exception {
        var vector = List.of(0.12345679f, -0.9876543f);
        var row = QueryResp.QueryResult.builder().entity(Map.of("id", "c", "docId", "d", "searchable", true,
                "vector", vector, "headingText", "H")).build();
        when(milvus.query(any())).thenReturn(QueryResp.builder().queryResults(List.of(row)).build(),
                QueryResp.builder().queryResults(List.of()).build());
        when(milvus.upsert(any())).thenReturn(UpsertResp.builder().upsertCnt(1).build());
        when(transport.performRequest(any(), any(), any())).thenAnswer(call -> {
            var req = call.getArgument(0);
            if (req instanceof UpdateByQueryRequest update) {
                assertThat(update.refresh()).isTrue();
                assertThat(update.query().term().value().stringValue()).isEqualTo("d");
                verify(milvus).upsert(any());
                return UpdateByQueryResponse.of(r -> r.updated(129L));
            }
            return new BooleanResponse(true);
        });
        var ids = IntStream.range(0, 129).mapToObj(i -> "c" + i).toList();
        assertThat(store.updateAccess("d", new DocumentAccess("security", List.of("manager")), ids)).isEqualTo(129);
        var query = ArgumentCaptor.forClass(QueryReq.class);
        verify(milvus, times(2)).query(query.capture());
        assertThat(query.getAllValues()).extracting(QueryReq::getLimit).containsExactly(128L, 1L);
        assertThat(query.getValue().getOutputFields()).containsExactly("id", "docId", "searchable", "vector", "headingText");
        var upsert = ArgumentCaptor.forClass(UpsertReq.class);
        verify(milvus).upsert(upsert.capture());
        var saved = upsert.getValue().getData().getFirst();
        assertThat(saved.getAsJsonArray("vector").asList().stream().map(com.google.gson.JsonElement::getAsFloat).toList())
                .isEqualTo(vector);
        assertThat(saved.get("department").getAsString()).isEqualTo("security");
        assertThat(saved.getAsJsonArray("accessRoles").get(0).getAsString()).isEqualTo("manager");
    }

    @Test
    void definesMilvusCollectionWithLegacyVectorAndHeadingFieldLimits() {
        var definition = store.collectionDefinition();
        assertThat(definition.getCollectionName()).isEqualTo("rag_workbench_chunks_v2");
        assertThat(definition.getEnableDynamicField()).isFalse();
        var schema = definition.getCollectionSchema();
        assertThat(schema.getField("id").getIsPrimaryKey()).isTrue();
        assertThat(schema.getField("searchable").getDataType()).isEqualTo(DataType.Bool);
        assertThat(schema.getField("headingText").getMaxLength()).isEqualTo(512);
        assertThat(schema.getField("accessRoles").getElementType()).isEqualTo(DataType.VarChar);
        assertThat(schema.getField("accessRoles").getMaxCapacity()).isEqualTo(32);
        assertThat(schema.getField("vector").getDimension()).isEqualTo(1024);
        var index = definition.getIndexParams().getFirst();
        assertThat(index.getIndexType()).isEqualTo(IndexParam.IndexType.HNSW);
        assertThat(index.getMetricType()).isEqualTo(IndexParam.MetricType.COSINE);
        assertThat(index.getExtraParams()).containsEntry("M", 16).containsEntry("efConstruction", 100);
    }

    private static SearchResp.SearchResult result(String id, float score) {
        return SearchResp.SearchResult.builder().id(id).score(score).build();
    }

    private static MultiGetResponseItem<EsOnlyDocStore.SourceChunk> found(String id) {
        return MultiGetResponseItem.of(d -> d.result(item -> item.index(EsOnlyDocStore.INDEX).id(id).found(true)
                .source(new EsOnlyDocStore.SourceChunk(chunk(id, 1, null, "contents of " + id)))));
    }
}
