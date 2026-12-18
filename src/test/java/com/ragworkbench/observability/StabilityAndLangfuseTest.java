package com.ragworkbench.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.EnrichmentProperties;
import com.ragworkbench.config.LangfuseProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.generate.agentic.AgenticRagService;
import com.ragworkbench.ingest.OptionalMetadataEnricher;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.cache.MockRateLimiterService;
import com.ragworkbench.storage.cache.RateLimiterService;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.repo.MockRepository;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullable;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;

class StabilityAndLangfuseTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    @Test
    void langfuseDisabledByDefaultSendsZeroRequests() throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/ingestion", ex -> {
            received.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        try (var tracer = new LangfuseTracer(LangfuseProperties.disabled(), false);
             var ignored = LangfuseTracer.installGlobal(tracer)) {
            assertThat(tracer.isEnabled()).isFalse();
            try (var span = tracer.startSpan("test.op", Map.of("k", "v"))) {
                span.setAttribute("x", 1);
            }
            tracer.flush(500);
            assertThat(received).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void langfuseRecordsParentChildCorrelationAcrossBasicAndDeepAndSanitizesSecrets() throws Exception {
        var payloads = new CopyOnWriteArrayList<String>();
        var authHeaders = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/ingestion", ex -> {
            authHeaders.add(ex.getRequestHeaders().getFirst("Authorization"));
            payloads.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(207, -1);
            ex.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        var lfProps = new LangfuseProperties(true, "http://127.0.0.1:" + port,
                "pk-test-1234", "sk-test-5678", 256, 100, 2000, false);

        try (var tracer = new LangfuseTracer(lfProps, false);
             var ignored = LangfuseTracer.installGlobal(tracer)) {
            var meters = new SimpleMeterRegistry();
            var ragProps = Phase3Fixtures.properties(RagMode.LIVE);
            var repo = new MockRepository(json);
            var store = new MockDocStore(json);
            var cache = new MockCacheService(meters);
            var lock = new MockDistributedLock();
            EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 64)).toList();
            var rerank = new RerankClient(Phase3Fixtures.properties(RagMode.MOCK), r -> {
                throw new AssertionError("No HTTP");
            }, meters);
            ModelBackend backend = (inv, onDelta, cancel) -> new ModelBackend.Result(
                    "<think>secret chain of thought</think>售后支持7天退货[1]。", 50, 20);
            var gateway = new ModelGateway(ragProps, b -> {}, meters, backend);
            var retrieval = new HybridRetrievalService(repo, store, cache, embed, rerank, gateway, ragProps, json, meters);
            var verifier = new AnswerVerifier(meters);
            var agentic = new AgenticRagService(AgenticProperties.defaults(), ragProps, repo, retrieval, gateway, verifier);
            var chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);

            long now = System.currentTimeMillis();
            var doc = new DocumentItem("d1", "policy.pdf", "pdf", 100, "sha1", 1, DocumentStatus.INDEXED,
                    PipelineType.POLICY_CLAUSE, "pdfbox-native", "policy_clause", 1, 1, 0, null,
                    "general", List.of("all"), now, now);
            String secretDocBody = "机密原文SECRET_DOC_MARKER，联系13800138000，sk-abcdef12345678，售后支持7天退货。";
            var chunk = new ChunkItem("c1", "d1", "policy.pdf", 1, ChunkKind.TEXT, secretDocBody, secretDocBody,
                    null, List.of(new ChunkPosition(1, List.of(0d, 100d, 0d, 50d), List.of(595d, 842d))),
                    List.of("售后"), JsonNullable.undefined(), 20, 1, false,
                    new ChunkMeta("pdfbox-native", PipelineType.POLICY_CLAUSE, null, null, null, null, null, null, null, null));
            repo.insertDocument(doc);
            repo.saveDocument(doc, List.of(chunk), List.of(), Map.of());
            store.upsertChunks(List.of(new IndexedChunk(chunk, embed.embed(List.of(secretDocBody)).getFirst(), "general", List.of("all"), true)), () -> {});

            // Basic chat
            chat.ask(new AskRequest("售后退货几天", true, null, null, null, null, 5, true, ChatMode.BASIC), new CancellationToken());
            // Deep chat
            chat.ask(new AskRequest("售后退货几天", false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
            // Error/cancel span
            try (var errSpan = tracer.startSpan("manual.cancelled", Map.of("note", "sk-live-secret9999 test@example.com 13912345678"))) {
                errSpan.recordError("user cancelled");
                errSpan.setAttribute("cancelled", true);
            }

            tracer.flush(2_000);
            Thread.sleep(150);

            assertThat(authHeaders).isNotEmpty();
            assertThat(authHeaders.getFirst()).startsWith("Basic ");

            String allPayloads = String.join("\n", payloads);
            // Default includeRawText=false: no raw doc text, no <think>, no API keys, no raw phone/email
            assertThat(allPayloads).doesNotContain("SECRET_DOC_MARKER");
            assertThat(allPayloads).doesNotContain("secret chain of thought");
            assertThat(allPayloads).doesNotContain("sk-abcdef12345678");
            assertThat(allPayloads).doesNotContain("sk-live-secret9999");
            assertThat(allPayloads).doesNotContain("13912345678");
            assertThat(allPayloads).doesNotContain("test@example.com");

            var events = new ArrayList<JsonNode>();
            for (String p : payloads) {
                JsonNode batch = json.readTree(p).path("batch");
                batch.forEach(events::add);
            }
            var traceIds = new HashSet<String>();
            var names = new HashSet<String>();
            boolean hasChildSpan = false;
            boolean hasGeneration = false;
            boolean hasErrorSpan = false;
            for (JsonNode ev : events) {
                String type = ev.path("type").asText();
                JsonNode body = ev.path("body");
                if ("trace-create".equals(type)) traceIds.add(body.path("id").asText());
                if ("span-create".equals(type)) {
                    names.add(body.path("name").asText());
                    if (body.hasNonNull("parentObservationId")) hasChildSpan = true;
                    if ("ERROR".equals(body.path("level").asText())) hasErrorSpan = true;
                }
                if ("generation-create".equals(type)) {
                    hasGeneration = true;
                    assertThat(body.path("traceId").asText()).isNotBlank();
                }
            }
            assertThat(traceIds.size()).isGreaterThanOrEqualTo(3);
            assertThat(names).contains("chat.ask", "retrieve.hybrid", "manual.cancelled");
            assertThat(hasChildSpan).isTrue();
            assertThat(hasGeneration).isTrue();
            assertThat(hasErrorSpan).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void langfuseUnreachableAndQueueOverflowNeverBlockMainCall() {
        var lfProps = new LangfuseProperties(true, "http://127.0.0.1:1",
                "pk-x", "sk-x", 16, 5000, 200, false);
        try (var tracer = new LangfuseTracer(lfProps, false)) {
            assertThatCode(() -> {
                for (int i = 0; i < 60; i++) {
                    try (var ignored = tracer.startSpan("flood." + i, Map.of("i", i))) {
                        // noop
                    }
                }
            }).doesNotThrowAnyException();
            assertThat(tracer.droppedCount()).isGreaterThan(0);
        }
    }

    @Test
    void optionalMetadataEnrichmentDegradesWithoutBlockingAndProtectsManualEdits() {
        long now = System.currentTimeMillis();
        var doc = new DocumentItem("d1", "doc.md", "md", 50, "sha", 1, DocumentStatus.PARSED,
                PipelineType.POLICY_CLAUSE, "markdown", "policy_clause", 1, 1, 0, null,
                "general", List.of("all"), now, now);
        var chunk = new ChunkItem("c1", "d1", "doc.md", 1, ChunkKind.TEXT, "退货政策说明：七天无理由退货。",
                "退货政策说明", null, List.of(), List.of(), JsonNullable.undefined(), 10, 1, false,
                new ChunkMeta("markdown", PipelineType.POLICY_CLAUSE, null, null, null, null, null, null, null, null));

        // 1. Failing enricher sets pending_backfill without throwing
        var failing = new OptionalMetadataEnricher(new EnrichmentProperties(true, 300, 8),
                chunks -> { throw new IllegalStateException("LLM upstream 503"); });
        var degraded = failing.enrichIfAllowed(doc, List.of(chunk), false);
        assertThat(degraded.enrichmentStatus()).isEqualTo(OptionalMetadataEnricher.STATUS_PENDING_BACKFILL);
        assertThat(degraded.enrichmentError()).contains("503");
        assertThat(degraded.status()).isEqualTo(DocumentStatus.PARSED);

        // 2. Manual backfill marks manual
        var manual = failing.applyManual(degraded, "人工补录摘要：七天退货", List.of("退货", "售后"));
        assertThat(manual.enrichmentStatus()).isEqualTo(OptionalMetadataEnricher.STATUS_MANUAL);
        assertThat(manual.docSummary()).isEqualTo("人工补录摘要：七天退货");
        assertThat(manual.docKeywords()).containsExactly("退货", "售后");

        // 3. Subsequent async retry does NOT overwrite manual edits
        var succeeding = new OptionalMetadataEnricher(new EnrichmentProperties(true, 300, 8),
                chunks -> new OptionalMetadataEnricher.EnrichmentOutput("自动覆盖摘要", List.of("自动")));
        var afterRetry = succeeding.enrichIfAllowed(manual, List.of(chunk), true);
        assertThat(afterRetry.enrichmentStatus()).isEqualTo(OptionalMetadataEnricher.STATUS_MANUAL);
        assertThat(afterRetry.docSummary()).isEqualTo("人工补录摘要：七天退货");
    }

    @Test
    void rateLimiterToggleDisabledAllowsUnlimitedEnabledEnforcesBucket() {
        var meters = new SimpleMeterRegistry();
        var disabled = new MockRateLimiterService(new RagProperties.RateLimit(false, true, true), meters, Clock.systemUTC());
        for (int i = 0; i < 20; i++) {
            disabled.acquire(RateLimiterService.Bucket.CHAT_LLM);
        }

        var win = new RagProperties.RateWindow(1, 60);
        var enabledCfg = new RagProperties.RateLimit(true, true, true, win, win, win);
        var enabled = new MockRateLimiterService(enabledCfg, meters, Clock.systemUTC());
        enabled.acquire(RateLimiterService.Bucket.CHAT_LLM);
        assertThatThrownBy(() -> enabled.acquire(RateLimiterService.Bucket.CHAT_LLM))
                .isInstanceOf(RagException.class);
    }
}
