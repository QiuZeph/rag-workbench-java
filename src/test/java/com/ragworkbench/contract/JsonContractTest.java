package com.ragworkbench.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openapitools.jackson.nullable.JsonNullableModule;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonContractTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    @ParameterizedTest
    @MethodSource("enumValues")
    void enumWireValuesAreExact(Class<? extends Enum<?>> type, String wireValues) throws Exception {
        var expected = wireValues.split(" ");
        assertThat(Arrays.stream(type.getEnumConstants()).map(value -> {
            try {
                return json.readTree(json.writeValueAsString(value)).textValue();
            } catch (IOException error) {
                throw new AssertionError(error);
            }
        })).containsExactly(expected);
        for (var wire : expected) {
            var literal = json.writeValueAsString(wire);
            assertThat(json.writeValueAsString(json.readValue(literal, type))).isEqualTo(literal);
        }
        assertThatThrownBy(() -> json.readValue("\"invalid-value\"", type)).isInstanceOf(IOException.class);
    }

    static Stream<Arguments> enumValues() {
        return Stream.of(
                Arguments.of(DocumentStatus.class, "uploaded parsing parsed reviewing approved indexing indexed archived parse_failed index_failed"),
                Arguments.of(PipelineType.class, "general_section policy_clause table_kv scan_ocr"),
                Arguments.of(BBoxSpace.class, "pdf_points"),
                Arguments.of(ChunkKind.class, "text table equation image"),
                Arguments.of(RagMode.class, "mock live"),
                Arguments.of(DocStoreMode.class, "hybrid-dual es-only"),
                Arguments.of(ParserMode.class, "auto pdfjs vlm_ocr mineru"),
                Arguments.of(EvidenceLevel.class, "normal weak refused"),
                Arguments.of(GateResult.class, "pass fail skipped"),
                Arguments.of(DegradeLevel.class, "normal weak_evidence partial_unverified refused"),
                Arguments.of(VerificationStatus.class, "verified reference unverified"),
                Arguments.of(RouteIntent.class, "CONCEPT FACT_LOOKUP CHITCHAT"),
                Arguments.of(ModelComplexity.class, "fast balanced premium"),
                Arguments.of(JobType.class, "parse index"),
                Arguments.of(JobState.class, "queued running done failed"),
                Arguments.of(JobStage.class, "upload_check parser_route table_merge ocr_fix chunking embedding es_write milvus_write done failed"),
                Arguments.of(EvalGroup.class, "B0 B1 B2 B3 B4 B5"),
                Arguments.of(EvalSubset.class, "FACT_LOOKUP HYDE_ELIGIBLE GLOSSARY MULTI_CLAUSE"),
                Arguments.of(SessionRole.class, "user assistant"),
                Arguments.of(HealthStatus.class, "ready degraded"));
    }

    @ParameterizedTest
    @MethodSource("dtoTypes")
    void dtoRoundTripsExactFieldNamesAndValues(Class<?> type) throws Exception {
        try (var fixture = getClass().getResourceAsStream("/contracts/" + type.getSimpleName() + ".json")) {
            var expected = json.readTree(fixture);
            JSONAssert.assertEquals(expected.toString(), json.writeValueAsString(json.treeToValue(expected, type)), JSONCompareMode.STRICT);
        }
    }

    static Stream<Class<?>> dtoTypes() {
        return Stream.of(
                ChunkPosition.class,
                DocumentItem.class,
                ChunkMeta.class,
                ChunkItem.class,
                ParseJobStatus.class,
                GlossaryTerm.class,
                RetrieveScores.class,
                RetrieveHit.class,
                RetrievalFilters.class,
                TermHit.class,
                RouteDecision.class,
                RetrieveTimingsMs.class,
                RetrieveDebugResult.class,
                CitationItem.class,
                EvalGroupMetrics.class,
                EvalReportSummary.class,
                EvalQuestionDiff.class,
                EvalModels.class,
                EvalJudgeSample.class,
                EvalSubsetMetrics.class,
                ApiError.class,
                ParseRequest.class,
                RetrieveRequest.class,
                ChatRequest.class,
                SessionTurn.class,
                SessionFilters.class,
                SessionState.class,
                Verification.class,
                EvalReportDetail.class);
    }

    @ParameterizedTest
    @MethodSource("typeScriptPayloads")
    void typeScriptPayloadsRoundTrip(Class<?> type, String payload) throws Exception {
        var decoded = json.readValue(payload, type);
        JSONAssert.assertEquals(payload, json.writeValueAsString(decoded), JSONCompareMode.STRICT);
    }

    static Stream<Arguments> typeScriptPayloads() throws IOException {
        var mapper = new ObjectMapper();
        var types = Stream.concat(dtoTypes(), Stream.of(ChatEvent.class, HealthResponse.class))
                .collect(Collectors.toMap(Class::getSimpleName, type -> type));
        try (var fixture = JsonContractTest.class.getResourceAsStream("/contracts.jsonl");
             var reader = new BufferedReader(new InputStreamReader(fixture,
                     StandardCharsets.UTF_8))) {
            var fixtures = new ArrayList<Arguments>();
            String line;
            while ((line = reader.readLine()) != null) {
                var record = mapper.readTree(line);
                var name = record.path("type").asText();
                var type = Objects.requireNonNull(types.get(name), name);
                fixtures.add(Arguments.of(type, record.path("payload").toString()));
            }
            return fixtures.stream();
        }
    }

    @Test
    void chunkPositionPreservesDoublePrecisionAndTupleLengths() throws Exception {
        var position = json.readValue("""
                {"page":2,"rect":[10.125,123.567891234,42.25,77.875],"pageSize":[612.25,791.5]}
                """, ChunkPosition.class);
        assertThat(position.rect()).containsExactly(10.125, 123.567891234, 42.25, 77.875);
        assertThat(position.pageSize()).containsExactly(612.25, 791.5);
        assertThatThrownBy(() -> json.readValue("""
                {"page":2,"rect":[10,20,30],"pageSize":[612,792]}
                """, ChunkPosition.class)).isInstanceOf(IOException.class);
    }

    @Test
    void legacyRetrieveHitAndCitationCanOmitDocVersion() throws Exception {
        assertWithoutOptionalFields(RetrieveHit.class, "docVersion", "parentContent");
        assertWithoutOptionalFields(CitationItem.class, "docVersion", "imageUrl");
    }

    @Test
    void optionalNullableFieldsDistinguishAbsentFromNull() throws Exception {
        assertWithoutOptionalFields(ChunkItem.class, "imageUrl");
        assertWithoutOptionalFields(RetrieveDebugResult.class, "hydeDoc");
        assertWithoutOptionalFields(EvalReportDetail.class, "judgeSamples", "datasetVersion", "subsets");
        assertWithoutOptionalFields(DocumentItem.class, "department", "accessRoles");
        var meta = json.readValue("""
                {"type":"meta","route":{"intent":"CONCEPT","needsHyde":false,"complexity":"fast","reason":"r"},
                 "resolvedQuery":"q","termHits":[]}
                """, ChatEvent.class);
        assertThat(((ChatEvent.Meta) meta).hydeDoc().isPresent()).isFalse();
        assertThat(json.readTree(json.writeValueAsString(meta)).has("hydeDoc")).isFalse();
    }

    @Test
    void optionalRequestFieldsCanBeOmitted() throws Exception {
        assertThat(json.writeValueAsString(json.readValue("{}", ParseRequest.class))).isEqualTo("{}");
        var retrieve = json.readValue("""
                {"query":"q","enableHyde":false}
                """, RetrieveRequest.class);
        assertThat(retrieve.enableHyde()).isFalse();
        assertThat(retrieve.topK()).isNull();
        assertThat(json.readTree(json.writeValueAsString(retrieve))).isEqualTo(json.readTree("""
                {"query":"q","enableHyde":false}
                """));
    }

    @Test
    void allSevenSseEventsUseInBandTypeAndExactPayload() throws Exception {
        try (var fixture = getClass().getResourceAsStream("/contracts/chat-events.json")) {
            var expected = json.readTree(fixture);
            var events = json.readerForListOf(ChatEvent.class).<java.util.List<ChatEvent>>readValue(expected);
            assertThat(events).extracting(Object::getClass).containsExactly(ChatEvent.Meta.class,
                    ChatEvent.Retrieval.class, ChatEvent.Token.class, ChatEvent.Citations.class,
                    ChatEvent.Verification.class, ChatEvent.Error.class, ChatEvent.Done.class);
            JSONAssert.assertEquals(expected.toString(), json.writeValueAsString(events), JSONCompareMode.STRICT);
        }
    }

    private void assertWithoutOptionalFields(Class<?> type, String... omittedFields) throws Exception {
        try (var fixture = getClass().getResourceAsStream("/contracts/" + type.getSimpleName() + ".json")) {
            var expected = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(fixture);
            expected.remove(Arrays.asList(omittedFields));
            JSONAssert.assertEquals(expected.toString(), json.writeValueAsString(json.treeToValue(expected, type)), JSONCompareMode.STRICT);
        }
    }
}
