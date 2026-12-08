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
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HybridRetrievalServiceTest {
    private static final String QUERY = "风扇过热是什么";
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MockRepository repository = new MockRepository(JSON);
    private final DocStoreConnection store = mock(DocStoreConnection.class);
    private CacheService cache = new MockCacheService(meters, Clock.systemUTC());
    private final CancellationToken cancel = new CancellationToken();

    @BeforeEach
    void corpus() {
        repository.insertDocument(doc("allowed", DocumentStatus.INDEXED, 2, 5, "ops", List.of("reader")));
    }

    @Test
    void allThreeBranchesUseVirtualThreadsAndParentExpansionIsConcurrent() {
        var first = new SearchHit("a", .7, chunk("a", "allowed", "pa", QUERY, List.of("Rules")));
        var second = new SearchHit("b", .6, chunk("b", "allowed", "pb", QUERY, List.of("Rules")));
        var lexical = new CountDownLatch(1);
        var hydeVector = new CountDownLatch(1);
        var parentStarted = new CountDownLatch(2);
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            lexical.countDown();
            return List.of(first);
        });
        when(store.searchVector(any(), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            float[] vector = call.getArgument(0);
            if (vector[0] == 2) {
                hydeVector.countDown();
                return List.of(first);
            }
            return List.of(first, second);
        });
        var repo = mock(Repository.class);
        when(repo.documents()).thenAnswer(call -> repository.documents());
        doAnswer(call -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            parentStarted.countDown();
            await(parentStarted);
            String id = call.getArgument(0);
            return Optional.of(chunk(id, "pa".equals(id) ? "allowed" : "other", null, "parent-" + id, List.of()));
        }).when(repo).chunk(anyString());
        ModelBackend backend = (invocation, sink, token) -> new ModelBackend.Result("hypothetical", 1, 1);
        var result = service(repo, inputs -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            if (inputs.getFirst().equals("hypothetical")) return List.of(new float[]{2});
            await(lexical);
            await(hydeVector);
            return List.of(new float[]{1});
        }, backend).retrieve(request(QUERY, null, false, true), cancel);
        assertThat(result.hydeDoc().get()).isEqualTo("hypothetical");
        assertThat(result.hydeRollback()).isFalse();
        assertThat(result.finalTop()).extracting(RetrieveHit::parentContent).containsExactly("parent-pa", null);
        assertThat(result.finalTop()).extracting(RetrieveHit::docVersion).containsOnly(2);
        assertThat(result.finalTop().getFirst().scores().rerank()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = DocumentStatus.class, names = {"INDEXED", "INDEXING", "INDEX_FAILED", "ARCHIVED"})
    void staleHitsNeverReachAnyBranchOutputRerankOrCache(DocumentStatus status) {
        repository.insertDocument(doc("stale", status, 1, 3, "ops", List.of("manager")));
        var allowed = search("visible", "allowed", .5, QUERY);
        var stale = search("secret", "stale", .99, "sensitive");
        var rogue = search("orphan", "missing", .98, "orphan");
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(stale, rogue, allowed));
        when(store.searchVector(any(), any())).thenReturn(List.of(stale, rogue, allowed));
        var spyCache = spy(cache);
        cache = spyCache;
        when(spyCache.getHyde(QUERY)).thenReturn("existing hypothetical");
        var result = service(repository, texts -> List.of(new float[]{1}), null).retrieve(request(QUERY, null, false, true), cancel);
        assertThat(result.hydeRollback()).isFalse();
        for (var list : List.of(result.bm25Top(), result.vectorTop(), result.hydeTop(), result.rrfTop(), result.finalTop())) {
            assertThat(list).extracting(RetrieveHit::chunkId).containsExactly("visible");
        }
        verify(store).searchBm25(anyString(), argThat(options -> options.docIds().equals(List.of("allowed"))
                && options.accessRole().equals("reader") && options.department().equals("ops")));
        verify(spyCache, never()).setQueryCache(anyString(), anyString());
    }

    @Test
    void relaxedRecallRunsAfterAclFilteringAndKeepsLocalScoreSeparate() {
        var hit = search("a", "allowed", .1, "fan belt");
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> {
            SearchOptions options = call.getArgument(1);
            return options.threshold() == .1 ? List.of(hit) : List.of();
        });
        when(store.searchVector(any(), any())).thenAnswer(call -> {
            SearchOptions options = call.getArgument(1);
            return options.threshold() == .03 ? List.of(hit) : List.of();
        });
        var result = service(repository, texts -> List.of(new float[]{1}), null)
                .retrieve(request("fan speed", null, false, false), cancel);
        assertThat(result.relaxPass()).isTrue();
        assertThat(result.rrfTop().getFirst().scores().finalScore()).isEqualTo(1);
        assertThat(result.finalTop().getFirst().scores().finalScore()).isCloseTo(.38, within(1e-12));
        assertThat(result.finalTop().getFirst().scores().rerank()).isNull();
    }

    @Test
    void hydeRollsBackOnEmptyOrFailedBranchButPropagatesBudgetAndCancellation() {
        var hit = search("a", "allowed", .7, QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        when(store.searchVector(any(), any())).thenAnswer(call -> ((float[]) call.getArgument(0))[0] == 2 ? List.of() : List.of(hit));
        var service = service(repository, texts -> List.of(new float[]{texts.getFirst().equals("hypothetical") ? 2 : 1}),
                (call, sink, token) -> new ModelBackend.Result("hypothetical", 1, 1));
        var result = service.retrieve(request(QUERY, null, true, true), cancel);
        assertThat(result.hydeRollback()).isTrue();
        assertThat(result.hydeTop()).isEmpty();
        assertThat(result.finalTop()).extracting(RetrieveHit::chunkId).containsExactly("a");

        var failing = service(repository, texts -> List.of(new float[]{1}), (call, sink, token) -> {
            throw new IllegalArgumentException("stub error");
        });
        var noCache = new RetrievalOptions(null, false, false, false, null, false, null, null, true, true, null, false);
        assertThat(failing.retrieve(request(QUERY, null, true, true), noCache, cancel).hydeRollback()).isTrue();

        var budget = new RetrievalOptions(new EvalBudget(0, 10), false, false, false, null, false, null, null, true, true, null, false);
        assertThatThrownBy(() -> service.retrieve(request(QUERY, null, true, true), budget, cancel))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("EVAL_BUDGET_EXCEEDED"));

        var cancelled = new CancellationToken();
        var cancelling = service(repository, texts -> List.of(new float[]{1}), (call, sink, token) -> {
            token.cancel();
            token.throwIfCancelled();
            throw new AssertionError("Unreachable");
        });
        assertThatThrownBy(() -> cancelling.retrieve(request(QUERY, null, true, true), noCache, cancelled))
                .isInstanceOf(CancellationException.class);
        Thread.interrupted();
    }

    @Test
    void hydeTimeoutPreservesOriginalRecall() throws Exception {
        var hit = search("baseline", "allowed", .7, QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        when(store.searchVector(any(), any())).thenReturn(List.of(hit));
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var child = new AtomicReference<CancellationToken>();
        var service = service(repository, texts -> {
            if (texts.getFirst().equals("hypothetical")) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                }
            }
            return List.of(new float[]{1});
        }, (call, sink, token) -> {
            child.set(token);
            assertThat(call.timeoutMs()).isPositive().isLessThanOrEqualTo(800);
            return new ModelBackend.Result("hypothetical", 1, 1);
        });
        var options = new RetrievalOptions(null, false, false, false, 800, false, null, null, false, true, null, false);
        try {
            var result = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> service.retrieve(request(QUERY, null, true, false), options, cancel));
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(cancel.isCancelled()).isFalse();
            assertThat(child.get()).isNotSameAs(cancel);
            assertThat(child.get().isCancelled()).isTrue();
            assertThat(result.hydeRollback()).isTrue();
            assertThat(result.hydeDoc().get()).isEqualTo("hypothetical");
            assertThat(result.hydeTop()).isEmpty();
            for (var hits : List.of(result.bm25Top(), result.vectorTop(), result.finalTop())) {
                assertThat(hits).extracting(RetrieveHit::chunkId).containsExactly("baseline");
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void bypassCacheAlsoSkipsHydeCache() {
        cache.setHyde(QUERY, "cached hypothetical");
        cache = spy(cache);
        var hit = search("baseline", "allowed", .7, QUERY);
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        when(store.searchVector(any(), any())).thenReturn(List.of(hit));
        var service = service(repository, texts -> List.of(new float[]{1}),
                (call, sink, token) -> new ModelBackend.Result("fresh hypothetical", 1, 1));
        var result = service.retrieve(request(QUERY, null, true, false), cancel);
        assertThat(result.hydeDoc().get()).isEqualTo("fresh hypothetical");
        verify(cache, never()).getHyde(anyString());
        verify(cache, never()).setHyde(anyString(), anyString());
    }

    @Test
    void parallelRecallHonorsOverallDeadline() throws Exception {
        var started = new CountDownLatch(2);
        var interrupted = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        java.util.function.Supplier<List<SearchHit>> stall = () -> {
            started.countDown();
            try {
                release.await();
                return List.of();
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new CancellationException();
            }
        };
        when(store.searchBm25(anyString(), any())).thenAnswer(call -> stall.get());
        when(store.searchVector(any(), any())).thenAnswer(call -> stall.get());
        var config = properties(RagMode.MOCK);
        var service = new HybridRetrievalService(repository, store, cache, texts -> List.of(new float[]{1}),
                new RerankClient(config, null, meters), new ModelGateway(config, ignored -> {}, meters, null),
                config, JSON, meters, 500);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                    assertThatThrownBy(() -> service.retrieve(request("VX-204", null, true, false), cancel))
                            .isInstanceOfSatisfying(RagException.class, error -> {
                                assertThat(error.status().value()).isEqualTo(504);
                                assertThat(error.detail().code()).isEqualTo("RETRIEVAL_TIMEOUT");
                                assertThat(error.detail().retryable()).isTrue();
                            }));
            assertThat(started.getCount()).isZero();
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @EnumSource(value = DocumentStatus.class, names = {"INDEXED", "ARCHIVED", "INDEXING", "INDEX_FAILED"})
    void rejectsAuthoritativeAclOrStatusChangeDuringCacheRead(DocumentStatus changed) {
        var hit = search("a", "allowed", .8, "VX-204");
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(hit));
        when(store.searchVector(any(), any())).thenReturn(List.of(hit));
        var spyCache = spy(cache);
        cache = spyCache;
        var service = service(repository, texts -> List.of(new float[]{1}), null);
        var query = request("VX-204", null, false, true);
        assertThat(service.retrieve(query, cancel).cacheHit()).isFalse();
        assertThat(service.retrieve(query, cancel).cacheHit()).isTrue();
        var updated = new AtomicBoolean();
        doAnswer(call -> {
            Object payload = call.callRealMethod();
            if (updated.compareAndSet(false, true)) {
                // Leave timestamps unchanged to require a direct role comparison on INDEXED.
                repository.saveDocument(doc("allowed", changed, 2, 5, "ops", List.of("manager")));
            }
            return payload;
        }).when(spyCache).getQueryCache(anyString());
        assertThatThrownBy(() -> service.retrieve(query, cancel)).isInstanceOfSatisfying(RagException.class, e -> {
            assertThat(e.detail().code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED");
            assertThat(e.status().value()).isEqualTo(409);
            assertThat(e.detail().retryable()).isTrue();
        });
        assertThat(service.retrieve(query, cancel).finalTop()).isEmpty();
    }

    @Test
    void cacheIsolatesRolesAndCorporaSupportsCanonicalIdsAndFailsOpen() {
        repository.insertDocument(doc("old", DocumentStatus.ARCHIVED, 1, 4, "ops", List.of("reader")));
        var latest = search("a", "allowed", .8, "VX-204");
        var old = search("b", "old", .8, "VX-204");
        when(store.searchBm25(anyString(), any())).thenReturn(List.of(latest, old));
        when(store.searchVector(any(), any())).thenReturn(List.of(latest, old));
        var spyCache = spy(cache);
        cache = spyCache;
        var service = service(repository, texts -> List.of(new float[]{1}), null);
        var base = service.retrieve(request("VX-204", null, false, true), cancel);
        assertThat(base.finalTop()).extracting(RetrieveHit::docVersion).containsExactly(2);
        var ids = request("VX-204", List.of("old", "allowed"), false, true);
        assertThat(service.retrieve(ids, cancel).finalTop()).extracting(RetrieveHit::docVersion).containsExactly(2, 1);
        assertThat(service.retrieve(request("VX-204", List.of("allowed", "old"), false, true), cancel).cacheHit()).isTrue();
        assertThat(service.retrieve(request("VX-204", List.of("old"), false, true), cancel).finalTop())
                .extracting(RetrieveHit::docVersion).containsExactly(1);
        assertThat(service.retrieve(request("VX-204", ids.docIds(), true, true), cancel).cacheHit()).isFalse();
        var isolated = new RetrievalOptions(null, false, false, false, null, false, null, null, true, true, null, false);
        assertThat(service.retrieve(ids, isolated, cancel).cacheHit()).isFalse();
        assertThat(service.retrieve(new RetrieveRequest("VX-204", ids.docIds(), null, false, null, null, null,
                "manager", "ops", List.of("Rules"), false), cancel).finalTop()).isEmpty();

        doThrow(new IllegalStateException("offline")).when(spyCache).getQueryCache(anyString());
        doThrow(new IllegalStateException("offline")).when(spyCache).setQueryCache(anyString(), anyString());
        assertThat(service.retrieve(ids, cancel).finalTop()).extracting(RetrieveHit::docVersion).containsExactly(2, 1);
    }

    private HybridRetrievalService service(Repository repo, EmbeddingClient embed, ModelBackend backend) {
        var mock = properties(RagMode.MOCK);
        var config = backend == null ? mock : properties(RagMode.LIVE);
        return new HybridRetrievalService(repo, store, cache, embed, new RerankClient(mock, null, meters),
                new ModelGateway(config, ignored -> {}, meters, backend), config, JSON, meters);
    }

    private static RetrieveRequest request(String query, List<String> ids, boolean bypass, boolean rerank) {
        return new RetrieveRequest(query, ids, 5, false, true, rerank, true, "reader", "ops", null, bypass);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }
}
