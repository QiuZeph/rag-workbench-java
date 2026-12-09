package com.ragworkbench.storage.docstore;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.json.JsonpDeserializer;
import co.elastic.clients.json.JsonpSerializable;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DocStoreQueriesTest {
    @Test
    void buildsElasticsearchBoolFiltersWithBothLiteralHeadingFields() throws Exception {
        var options = new SearchOptions(10, List.of("docs-a", "docs-b"), null, "support", "ops", List.of("A*?\\B"));
        var request = EsQueries.bm25(EsQueries.filters(options), List.of("alpha", "beta"), options);
        var query = read(request).path("query").path("bool");
        var filters = query.path("filter");
        assertThat(filters.at("/0/term/searchable/value").booleanValue()).isTrue();
        assertThat(filters.at("/1/terms/docId/0").asText()).isEqualTo("docs-a");
        assertThat(filters.at("/2/terms/accessRoles").toString()).isEqualTo("[\"all\",\"support\"]");
        assertThat(filters.at("/3/term/department/value").asText()).isEqualTo("ops");
        assertThat(filters.at("/4/bool/should/0/wildcard/headingPath/value").asText()).isEqualTo("*A\\*\\?\\\\B*");
        assertThat(filters.at("/4/bool/should/1/wildcard/headingText.literal/value").asText()).isEqualTo("*A\\*\\?\\\\B*");
        assertThat(query.path("minimum_should_match").asText()).isEqualTo("1");
        assertThat(query.at("/should/1/term/terms/value").asText()).isEqualTo("beta");

        var bypass = new SearchOptions(10, null, null, "admin", "all", null);
        assertThat(EsQueries.filters(bypass)).hasSize(1);
    }

    @Test
    void buildsMilvusFilterWithEscapedPatternAndQuotedOperands() {
        var options = new SearchOptions(10, List.of("doc\"x"), null, "support", "ops", List.of("A%_\\B"));
        assertThat(MilvusFilters.search(options)).isEqualTo(
                "searchable == true and docId in [\"doc\\\"x\"]"
                        + " and (array_contains(accessRoles, \"all\") or array_contains(accessRoles, \"support\"))"
                        + " and department == \"ops\" and headingText like \"%A\\\\%\\\\_\\\\\\\\B%\"");
    }

    @Test
    void truncatesHeadingAtUtf8CodePointBoundaryAndPreservesSeparatorPrefix() {
        var result = HeadingFields.from(List.of("甲".repeat(169), "😀", "more"));
        assertThat(result.headingText().getBytes(StandardCharsets.UTF_8)).hasSize(510);
        assertThat(result.headingText()).isEqualTo("甲".repeat(169) + " / ");
        assertThat(result.headingPath()).containsExactly("甲".repeat(169));
        assertThat(HeadingFields.from(List.of("😀".repeat(129))).headingText().getBytes(StandardCharsets.UTF_8))
                .hasSize(512);
    }

    @Test
    void createsEsOnlyIndexWithTheLegacyMappingAndEmbeddingDimensions() throws Exception {
        var transport = mock(ElasticsearchTransport.class);
        when(transport.performRequest(any(), any(), any())).thenAnswer(call -> {
            Object request = call.getArgument(0);
            if (request instanceof CreateIndexRequest create) {
                assertThat(create.index()).isEqualTo("rag-workbench-chunks-v2");
                var mapping = read(create).at("/mappings");
                assertThat(mapping.get("dynamic").asText()).isEqualTo("false");
                assertThat(mapping.at("/properties/chunk/enabled").booleanValue()).isFalse();
                assertThat(mapping.at("/properties/headingText/fields/literal/type").asText()).isEqualTo("keyword");
                assertThat(mapping.at("/properties/vector/dims").asInt()).isEqualTo(1024);
                assertThat(mapping.at("/properties/vector/similarity").asText()).isEqualTo("cosine");
                return null;
            }
            return new BooleanResponse(false);
        });
        new EsOnlyDocStore(new ElasticsearchClient(transport), 1024).createIndex();
        verify(transport).performRequest(isA(CreateIndexRequest.class), any(), any());
    }

    @Test
    void deserializesElasticsearchSourceChunkEvenWhenAppMapperFailsOnTrailingTokens() {
        var strict = JSON.copy().configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true);
        var mapper = new JacksonJsonpMapper(DocStoreConfiguration.esObjectMapper(strict));
        String body = """
                {
                  "took": 1,
                  "timed_out": false,
                  "_shards": {"total": 1, "successful": 1, "skipped": 0, "failed": 0},
                  "hits": {
                    "total": {"value": 1, "relation": "eq"},
                    "max_score": 1.0,
                    "hits": [{
                      "_index": "rag-workbench-chunks-v2",
                      "_id": "c1",
                      "_score": 1.0,
                      "_source": {
                        "chunk": {
                          "id": "c1",
                          "docId": "d1",
                          "docName": "demo.pdf",
                          "ordinal": 1,
                          "kind": "text",
                          "content": "hello",
                          "contentForEmbed": "hello",
                          "parentId": null,
                          "positions": [{"page": 1, "rect": [1, 2, 3, 4], "pageSize": [595, 842]}],
                          "headingPath": ["H1"],
                          "tokens": 1,
                          "version": 1,
                          "needsReview": false,
                          "meta": {"parser": "pdfjs-native", "pipelineType": "general_section"}
                        }
                      }
                    }]
                  }
                }
                """;
        var parser = mapper.jsonProvider().createParser(new StringReader(body));
        var deserializer = SearchResponse.createSearchResponseDeserializer(
                JsonpDeserializer.<EsOnlyDocStore.SourceChunk>of(EsOnlyDocStore.SourceChunk.class));
        var response = deserializer.deserialize(parser, mapper);
        assertThat(response.hits().hits()).hasSize(1);
        assertThat(response.hits().hits().getFirst().source().chunk().id()).isEqualTo("c1");
    }

    static JsonNode read(JsonpSerializable value) throws Exception {
        var writer = new StringWriter();
        var mapper = new JacksonJsonpMapper(JSON.copy());
        try (var generator = mapper.jsonProvider().createGenerator(writer)) {
            value.serialize(generator, mapper);
        }
        return JSON.readTree(writer.toString());
    }
}
