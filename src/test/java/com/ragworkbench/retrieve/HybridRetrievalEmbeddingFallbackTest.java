package com.ragworkbench.retrieve;

import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.*;
import com.ragworkbench.storage.cache.CacheService;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.SearchHit;
import com.ragworkbench.storage.docstore.SearchOptions;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.storage.repo.Repository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HybridRetrievalEmbeddingFallbackTest {
    private static final String FACT_QUERY = "VX-204B 额定功率";
    private static final String CONCEPT_QUERY = "风扇过热是什么";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MockRepository repository = new MockRepository(JSON);
    private final DocStoreConnection store = mock(DocStoreConnection.class);
    private CacheService cache = new MockCacheService(meters, Clock.systemUTC());

    @BeforeEach
    void setUp() {
        repository.insertDocument(doc("allowed", DocumentStatus.INDEXED, 2, 5, "ops", List.of("reader")));
        repository.insertDocument(doc("secret", DocumentStatus.INDEXED, 1, 5, "finance", List.of("finance")));
    }

    @Test
    void disabledByDefaultAndBindsPropertyWhenExplicitlyEnabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(RetrievalReliabilityConfiguration.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(RetrievalFallbackProperties.class);
                    assertThat(context.getBean(RetrievalFallbackProperties.class).enabled()).isFalse();
                });

        new ApplicationContextRunner()
                .withUserConfiguration(RetrievalReliabilityConfiguration.class)
                .withPropertyValues("rag.retrieval.embedding-fallback.enabled=true")
                .run(context -> assertThat(context.getBean(RetrievalFallbackProperties.class).enabled()).isTrue());

        var hit = search("a", "allowed", .8, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        var defaultService = service(texts -> {
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, RetrievalFallbackProperties.disabled());

        assertThatThrownBy(() -> defaultService.retrieve(request(FACT_QUERY, false), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("PROVIDER_TIMEOUT"));
        assertThat(meters.find("rag_retrieval_embedding_fallback_total").counter()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "PROVIDER_TIMEOUT,504,-1,provider_timeout",
            "PROVIDER_IO_ERROR,502,-1,provider_io_error",
            "PROVIDER_HTTP_ERROR,502,408,provider_http_408",
            "PROVIDER_HTTP_ERROR,502,429,provider_http_429",
            "PROVIDER_HTTP_ERROR,502,500,provider_http_5xx",
            "PROVIDER_HTTP_ERROR,502,503,provider_http_5xx"
    })
    void degradesToBm25OnlyOnRecoverableEmbeddingProviderFailures(String code, int httpStatus, int upstreamStatus,
                                                                 String expectedReason) {
        var hit = search("bm25-1", "allowed", .85, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        var spyCache = spy(cache);
        cache = spyCache;
        Map<String, Object> details = upstreamStatus > 0 ? Map.of("upstreamStatus", upstreamStatus) : Map.of();
        var service = service(texts -> {
            throw providerError(code, HttpStatus.valueOf(httpStatus), true, details);
        }, null, new RetrievalFallbackProperties(true));

        var result = service.retrieve(request(FACT_QUERY, false), new CancellationToken());

        assertThat(result.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        assertThat(result.vectorTop()).isEmpty();
        assertThat(result.hydeTop()).isEmpty();
        assertThat(result.finalTop()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        assertThat(result.cacheHit()).isFalse();
        verify(store, never()).searchVector(any(), any());
        verify(spyCache, never()).setQueryCache(anyString(), anyString());
        assertThat(meters.get("rag_retrieval_embedding_fallback_total")
                .tag("outcome", "bm25_fallback")
                .tag("reason", expectedReason)
                .tag("hyde", "inactive")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void normalPathMakesNoExtraCallsAndRecoversImmediatelyAfterOutage() {
        var bm25Hit = search("bm25-1", "allowed", .7, FACT_QUERY);
        var vectorHit = search("vec-1", "allowed", .9, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(bm25Hit));
        when(store.searchVector(any(), any())).thenReturn(List.of(vectorHit));
        var spyCache = spy(cache);
        cache = spyCache;
        var outage = new AtomicBoolean(true);
        var embedCalls = new AtomicInteger();
        var service = service(texts -> {
            embedCalls.incrementAndGet();
            if (outage.get()) {
                throw providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of("upstreamStatus", 503));
            }
            return List.of(new float[]{1});
        }, null, new RetrievalFallbackProperties(true));

        // 1) During outage: degraded BM25-only, not written to cache.
        var degraded = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(degraded.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        assertThat(degraded.vectorTop()).isEmpty();
        assertThat(degraded.cacheHit()).isFalse();
        verify(spyCache, never()).setQueryCache(anyString(), anyString());
        assertThat(embedCalls).hasValue(1);

        // 2) Provider recovers: next call immediately runs normal hybrid with exactly 1 embed call and caches result.
        outage.set(false);
        var recovered = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(recovered.cacheHit()).isFalse();
        assertThat(recovered.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        assertThat(recovered.vectorTop()).extracting(RetrieveHit::chunkId).containsExactly("vec-1");
        assertThat(recovered.finalTop()).extracting(RetrieveHit::chunkId).containsExactlyInAnyOrder("bm25-1", "vec-1");
        assertThat(embedCalls).hasValue(2);
        verify(spyCache, times(1)).setQueryCache(anyString(), anyString());

        // 3) Third call hits normal cache without invoking embed again.
        var cached = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(cached.cacheHit()).isTrue();
        assertThat(cached.vectorTop()).extracting(RetrieveHit::chunkId).containsExactly("vec-1");
        assertThat(embedCalls).hasValue(2);

        // 4) Subsequent outage with bypassCache=true degrades without overwriting the existing normal cache.
        outage.set(true);
        var bypassed = service.retrieve(request(FACT_QUERY, true), new CancellationToken());
        assertThat(bypassed.vectorTop()).isEmpty();
        assertThat(bypassed.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        verify(spyCache, times(1)).setQueryCache(anyString(), anyString());
        var stillCached = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(stillCached.cacheHit()).isTrue();
        assertThat(stillCached.vectorTop()).extracting(RetrieveHit::chunkId).containsExactly("vec-1");
    }

    @Test
    void relaxPassRunsBm25OnlyWithoutCallingVectorSearchWhenDegraded() {
        var relaxedHit = search("relaxed-bm25", "allowed", .15, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> {
            SearchOptions opts = call.getArgument(1);
            return opts.threshold() == .1 ? List.of(relaxedHit) : List.of();
        });
        var service = service(texts -> {
            throw providerError("PROVIDER_IO_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of());
        }, null, new RetrievalFallbackProperties(true));

        var result = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(result.relaxPass()).isTrue();
        assertThat(result.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("relaxed-bm25");
        assertThat(result.vectorTop()).isEmpty();
        assertThat(result.finalTop()).extracting(RetrieveHit::chunkId).containsExactly("relaxed-bm25");
        verify(store, never()).searchVector(any(), any());
    }

    @Test
    void neverSwallowsConfigAuthInputControlPermissionStorageOrUnknownErrors() {
        var hit = search("bm25-1", "allowed", .8, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));

        List<RuntimeException> nonRecoverable = List.of(
                providerError("EMBED_KEY_MISSING", HttpStatus.SERVICE_UNAVAILABLE, false, Map.of()),
                providerError("EMBED_INVALID_RESPONSE", HttpStatus.BAD_GATEWAY, true, Map.of()),
                providerError("PROVIDER_INTERRUPTED", HttpStatus.SERVICE_UNAVAILABLE, false, Map.of()),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, false, Map.of("upstreamStatus", 401)),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of("upstreamStatus", 401)),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, false, Map.of("upstreamStatus", 403)),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, false, Map.of("upstreamStatus", 400)),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, false, Map.of("upstreamStatus", 404)),
                providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of()),
                providerError("RATE_LIMIT_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS, true, Map.of()),
                providerError("EVAL_BUDGET_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS, false, Map.of()),
                providerError("FORBIDDEN", HttpStatus.FORBIDDEN, false, Map.of()),
                providerError("INVALID_REQUEST", HttpStatus.BAD_REQUEST, false, Map.of()),
                providerError("RETRIEVAL_CORPUS_CHANGED", HttpStatus.CONFLICT, true, Map.of()),
                providerError("ES_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of()),
                new IllegalArgumentException("bad input"),
                new IllegalStateException("unexpected state"),
                new SecurityException("denied"),
                new NullPointerException("bug"),
                new CancellationException("cancelled")
        );

        for (RuntimeException failure : nonRecoverable) {
            var service = service(texts -> {
                throw failure;
            }, null, new RetrievalFallbackProperties(true));
            assertThatThrownBy(() -> service.retrieve(request(FACT_QUERY, true), new CancellationToken()))
                    .as("Failure %s must propagate", failure)
                    .isSameAs(failure);
        }

        // Vector store failure after embedding succeeds must NEVER be swallowed.
        when(store.searchVector(any(), any())).thenThrow(providerError("ES_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of()));
        var storageFailing = service(texts -> List.of(new float[]{1}), null, new RetrievalFallbackProperties(true));
        assertThatThrownBy(() -> storageFailing.retrieve(request(FACT_QUERY, true), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("ES_ERROR"));

        // BM25 store failure during embedding outage must NEVER be swallowed.
        when(store.searchBm25(anyString(), any())).thenThrow(providerError("ES_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of()));
        var bm25Failing = service(texts -> {
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, new RetrievalFallbackProperties(true));
        assertThatThrownBy(() -> bm25Failing.retrieve(request(FACT_QUERY, true), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("ES_ERROR"));
    }

    @Test
    void respectsCancellationAndOverallDeadlineEvenWhenEmbedThrowsRecoverableError() {
        var hit = search("bm25-1", "allowed", .8, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));

        var token = new CancellationToken();
        var cancellingService = service(texts -> {
            token.cancel();
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, new RetrievalFallbackProperties(true));
        assertThatThrownBy(() -> cancellingService.retrieve(request(FACT_QUERY, true), token))
                .isInstanceOf(CancellationException.class);
        Thread.interrupted();

        var deadlineService = service(texts -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, new RetrievalFallbackProperties(true), 60L);
        assertThatThrownBy(() -> deadlineService.retrieve(request(FACT_QUERY, true), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, e -> {
                    assertThat(e.detail().code()).isEqualTo("RETRIEVAL_TIMEOUT");
                    assertThat(e.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                });
    }

    @Test
    void vectorOnlyEvalBudgetAndStrictEmbeddingPreserveStrictContract() {
        var hit = search("bm25-1", "allowed", .8, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        var service = service(texts -> {
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, new RetrievalFallbackProperties(true));

        var vectorOnly = new RetrievalOptions(null, true, false, false, null, false, null, null, true, true, null, false);
        var evalBudget = new RetrievalOptions(new EvalBudget(10, 10), false, true, false, null, false, null, null, true, true, null, false);
        var strictFlag = RetrievalOptions.defaults().withStrictEmbedding(true);

        for (var opts : List.of(vectorOnly, evalBudget, strictFlag)) {
            assertThatThrownBy(() -> service.retrieve(request(FACT_QUERY, true), opts, new CancellationToken()))
                    .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("PROVIDER_TIMEOUT"));
        }
        assertThat(meters.find("rag_retrieval_embedding_fallback_total").counter()).isNull();
    }

    @Test
    void preservesDocAclScopeAndFinalAccessCheckDuringFallback() {
        var allowedHit = search("allowed-1", "allowed", .8, FACT_QUERY);
        var secretHit = search("secret-1", "secret", .99, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(secretHit, allowedHit));
        var service = service(texts -> {
            throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
        }, null, new RetrievalFallbackProperties(true));

        var result = service.retrieve(request(FACT_QUERY, false), new CancellationToken());
        assertThat(result.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("allowed-1");
        assertThat(result.finalTop()).extracting(RetrieveHit::chunkId).containsExactly("allowed-1");
        verify(store).searchBm25(anyString(), argThat(opts -> opts.docIds().equals(List.of("allowed"))
                && "reader".equals(opts.accessRole()) && "ops".equals(opts.department())));

        // Mid-flight ACL revocation must fail final access check with RETRIEVAL_CORPUS_CHANGED.
        var revoked = new AtomicBoolean();
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> {
            if (revoked.compareAndSet(false, true)) {
                repository.saveDocument(doc("allowed", DocumentStatus.INDEXED, 2, 5, "ops", List.of("manager")));
            }
            return List.of(allowedHit);
        });
        assertThatThrownBy(() -> service.retrieve(request(FACT_QUERY, false), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, e -> {
                    assertThat(e.detail().code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED");
                    assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                });
    }

    @Test
    void hydeBranchIsSuppressedOnPrimaryFallbackAndExplainedOnHydeOnlyEmbedOutage() throws Exception {
        var bm25Hit = search("bm25-1", "allowed", .8, CONCEPT_QUERY);
        var vecHit = search("vec-1", "allowed", .9, CONCEPT_QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(bm25Hit));
        when(store.searchVector(any(), any())).thenReturn(List.of(vecHit));

        // 1) Primary embedding fails while HyDE LLM is in-flight -> HyDE is aborted/suppressed cleanly.
        var hydeStarted = new CountDownLatch(1);
        var hydeCancelled = new CountDownLatch(1);
        var releaseHyde = new CountDownLatch(1);
        ModelBackend blockingHyde = (invocation, sink, token) -> {
            token.onCancel(hydeCancelled::countDown);
            hydeStarted.countDown();
            try {
                releaseHyde.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("aborted");
            }
            return new ModelBackend.Result("hypothetical", 1, 1);
        };
        var primaryDown = service(texts -> {
            try {
                assertThat(hydeStarted.await(2, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw providerError("PROVIDER_HTTP_ERROR", HttpStatus.BAD_GATEWAY, true, Map.of("upstreamStatus", 503));
        }, blockingHyde, new RetrievalFallbackProperties(true));
        try {
            var res = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> primaryDown.retrieve(request(CONCEPT_QUERY, false), new CancellationToken()));
            assertThat(hydeCancelled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(res.hydeRollback()).isTrue();
            assertThat(res.hydeTop()).isEmpty();
            assertThat(res.vectorTop()).isEmpty();
            assertThat(res.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
            assertThat(res.finalTop()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
            assertThat(meters.get("rag_retrieval_embedding_fallback_total")
                    .tag("outcome", "bm25_fallback")
                    .tag("reason", "provider_http_5xx")
                    .tag("hyde", "suppressed")
                    .counter().count()).isEqualTo(1.0);
        } finally {
            releaseHyde.countDown();
        }

        // 2) Primary embedding succeeds, HyDE embedding fails transiently -> primary hybrid preserved + hyde_rollback metric.
        var spyCache = spy(cache);
        cache = spyCache;
        ModelBackend fastHyde = (invocation, sink, token) -> new ModelBackend.Result("hypothetical-doc", 1, 1);
        var hydeOnlyDown = service(texts -> {
            if ("hypothetical-doc".equals(texts.getFirst())) {
                throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
            }
            return List.of(new float[]{1});
        }, fastHyde, new RetrievalFallbackProperties(true));

        var partial = hydeOnlyDown.retrieve(request(CONCEPT_QUERY, false), new CancellationToken());
        assertThat(partial.hydeRollback()).isTrue();
        assertThat(partial.hydeTop()).isEmpty();
        assertThat(partial.vectorTop()).extracting(RetrieveHit::chunkId).containsExactly("vec-1");
        assertThat(partial.bm25Top()).extracting(RetrieveHit::chunkId).containsExactly("bm25-1");
        verify(spyCache, never()).setQueryCache(anyString(), anyString());
        assertThat(meters.get("rag_retrieval_embedding_fallback_total")
                .tag("outcome", "hyde_rollback")
                .tag("reason", "provider_timeout")
                .tag("hyde", "rollback")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void handlesConcurrentOutageAndRecoveryWithoutCachePollutionOrAclLeak() throws Exception {
        var opsBm25 = search("ops-bm25", "allowed", .8, FACT_QUERY);
        var opsVec = search("ops-vec", "allowed", .9, FACT_QUERY);
        var finBm25 = search("fin-bm25", "secret", .8, FACT_QUERY);
        var finVec = search("fin-vec", "secret", .9, FACT_QUERY);
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> {
            SearchOptions opts = call.getArgument(1);
            return "finance".equals(opts.department()) ? List.of(finBm25) : List.of(opsBm25);
        });
        when(store.searchVector(any(), any())).thenAnswer(call -> {
            SearchOptions opts = call.getArgument(1);
            return "finance".equals(opts.department()) ? List.of(finVec) : List.of(opsVec);
        });

        var outage = new AtomicBoolean(true);
        var service = service(texts -> {
            if (outage.get()) {
                throw providerError("PROVIDER_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
            }
            return List.of(new float[]{1});
        }, null, new RetrievalFallbackProperties(true));

        int threads = 8;
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var start = new CountDownLatch(1);
            var outageFutures = IntStream.range(0, threads).mapToObj(i -> pool.submit(() -> {
                assertThat(start.await(3, TimeUnit.SECONDS)).isTrue();
                boolean finance = i % 2 == 1;
                var req = new RetrieveRequest(FACT_QUERY, null, 5, false, false, false, false,
                        finance ? "finance" : "reader", finance ? "finance" : "ops", null, false);
                return Map.entry(finance, service.retrieve(req, new CancellationToken()));
            })).toList();
            start.countDown();
            for (var future : outageFutures) {
                var entry = future.get(5, TimeUnit.SECONDS);
                var result = entry.getValue();
                assertThat(result.vectorTop()).isEmpty();
                assertThat(result.cacheHit()).isFalse();
                assertThat(result.finalTop()).extracting(RetrieveHit::chunkId)
                        .containsExactly(entry.getKey() ? "fin-bm25" : "ops-bm25");
            }

            assertThat(meters.get("rag_retrieval_embedding_fallback_total")
                    .tag("outcome", "bm25_fallback")
                    .tag("reason", "provider_timeout")
                    .tag("hyde", "inactive")
                    .counter().count()).isEqualTo((double) threads);

            // Now recover and run concurrent queries again: none should see stale degraded cache.
            outage.set(false);
            var recoverStart = new CountDownLatch(1);
            var recoveryFutures = IntStream.range(0, threads).mapToObj(i -> pool.submit(() -> {
                assertThat(recoverStart.await(3, TimeUnit.SECONDS)).isTrue();
                boolean finance = i % 2 == 1;
                var req = new RetrieveRequest(FACT_QUERY, null, 5, false, false, false, false,
                        finance ? "finance" : "reader", finance ? "finance" : "ops", null, false);
                return Map.entry(finance, service.retrieve(req, new CancellationToken()));
            })).toList();
            recoverStart.countDown();
            for (var future : recoveryFutures) {
                var entry = future.get(5, TimeUnit.SECONDS);
                var result = entry.getValue();
                assertThat(result.vectorTop()).extracting(RetrieveHit::chunkId)
                        .containsExactly(entry.getKey() ? "fin-vec" : "ops-vec");
                assertThat(result.bm25Top()).extracting(RetrieveHit::chunkId)
                        .containsExactly(entry.getKey() ? "fin-bm25" : "ops-bm25");
            }
        }
    }

    private HybridRetrievalService service(EmbeddingClient embed, ModelBackend backend,
                                           RetrievalFallbackProperties fallbackProperties) {
        return service(embed, backend, fallbackProperties, 30_000L);
    }

    private HybridRetrievalService service(EmbeddingClient embed, ModelBackend backend,
                                           RetrievalFallbackProperties fallbackProperties, long timeoutMs) {
        var mock = properties(RagMode.MOCK);
        var config = backend == null ? mock : properties(RagMode.LIVE);
        return new HybridRetrievalService(repository, store, cache, embed, new RerankClient(mock, null, meters),
                new ModelGateway(config, ignored -> {}, meters, backend), config, JSON, meters, timeoutMs, fallbackProperties);
    }

    private static RetrieveRequest request(String query, boolean bypass) {
        return new RetrieveRequest(query, null, 5, false, true, false, false, "reader", "ops", null, bypass);
    }

    private static RagException providerError(String code, HttpStatus status, boolean retryable, Map<String, Object> details) {
        return new RagException(code, "simulated failure", status, retryable, details);
    }
}
