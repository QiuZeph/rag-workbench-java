package com.ragworkbench.retrieve;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.observability.LangfuseTracer;
import com.ragworkbench.provider.*;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.shared.QueryCacheKey;
import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.cache.CacheService;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.SearchHit;
import com.ragworkbench.storage.docstore.SearchOptions;
import com.ragworkbench.storage.repo.Repository;
import io.micrometer.core.instrument.MeterRegistry;
import org.openapitools.jackson.nullable.JsonNullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class HybridRetrievalService {
    private static final Logger LOG = LoggerFactory.getLogger(HybridRetrievalService.class);
    private static final List<String> STAGES = List.of("route", "glossary", "hyde", "bm25", "vector", "rrf", "rerank");
    private final Repository repository;
    private final DocStoreConnection store;
    private final CacheService cache;
    private final EmbeddingClient embed;
    private final RerankClient rerank;
    private final ModelGateway gateway;
    private final RagProperties properties;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final long overallTimeoutMs;
    private final RetrievalFallbackProperties fallbackProperties;

    @Autowired
    public HybridRetrievalService(Repository repository, DocStoreConnection store, CacheService cache,
                                  EmbeddingClient embed, RerankClient rerank, ModelGateway gateway,
                                  RagProperties properties, ObjectMapper json, MeterRegistry meters,
                                  ObjectProvider<RetrievalFallbackProperties> fallbackProperties) {
        this(repository, store, cache, embed, rerank, gateway, properties, json, meters, 30_000L,
                fallbackProperties == null ? RetrievalFallbackProperties.disabled()
                        : fallbackProperties.getIfAvailable(RetrievalFallbackProperties::disabled));
    }

    public HybridRetrievalService(Repository repository, DocStoreConnection store, CacheService cache,
                                  EmbeddingClient embed, RerankClient rerank, ModelGateway gateway,
                                  RagProperties properties, ObjectMapper json, MeterRegistry meters) {
        this(repository, store, cache, embed, rerank, gateway, properties, json, meters, 30_000L,
                RetrievalFallbackProperties.disabled());
    }

    HybridRetrievalService(Repository repository, DocStoreConnection store, CacheService cache,
                           EmbeddingClient embed, RerankClient rerank, ModelGateway gateway,
                           RagProperties properties, ObjectMapper json, MeterRegistry meters, long overallTimeoutMs) {
        this(repository, store, cache, embed, rerank, gateway, properties, json, meters, overallTimeoutMs,
                RetrievalFallbackProperties.disabled());
    }

    HybridRetrievalService(Repository repository, DocStoreConnection store, CacheService cache,
                           EmbeddingClient embed, RerankClient rerank, ModelGateway gateway,
                           RagProperties properties, ObjectMapper json, MeterRegistry meters, long overallTimeoutMs,
                           RetrievalFallbackProperties fallbackProperties) {
        this.repository = repository;
        this.store = store;
        this.cache = cache;
        this.embed = embed;
        this.rerank = rerank;
        this.gateway = gateway;
        this.properties = properties;
        this.json = json;
        this.meters = meters;
        this.overallTimeoutMs = overallTimeoutMs;
        this.fallbackProperties = fallbackProperties == null ? RetrievalFallbackProperties.disabled() : fallbackProperties;
    }

    public RetrieveDebugResult retrieve(RetrieveRequest input, CancellationToken cancel) {
        return retrieve(input, RetrievalOptions.defaults(), cancel);
    }

    public RetrieveDebugResult retrieve(RetrieveRequest input, RetrievalOptions options, CancellationToken cancel) {
        var timings = new Timings();
        cancel.throwIfCancelled();
        try (var registration = cancel.interruptCurrentThread();
             var span = LangfuseTracer.active().startSpan("retrieve.hybrid", Map.of(
                     "queryChars", input.query() == null ? 0 : input.query().length(),
                     "topK", input.topK() == null ? 5 : input.topK()));
             var parallel = new Parallel(cancel, overallTimeoutMs)) {
            var result = retrieve(input, options, cancel, timings, parallel, span);
            span.setAttribute("hits", result.finalTop().size());
            span.setAttribute("cacheHit", Boolean.TRUE.equals(result.cacheHit()));
            return result;
        } catch (RuntimeException error) {
            cancel.throwIfCancelled();
            throw error;
        } finally {
            timings.record("total", timings.elapsed());
        }
    }

    private RetrieveDebugResult retrieve(RetrieveRequest input, RetrievalOptions options, CancellationToken cancel,
                                          Timings timings, Parallel parallel, LangfuseTracer.Scope span) {
        var filters = AccessPolicy.effectiveFilters(new RetrievalFilters(input.accessRole(), input.department(), input.headingPath()));
        int topK = input.topK() == null ? 5 : input.topK();
        int candidates = properties.rerank().candidates();
        int limit = Math.max(topK * 2, enabled(input.enableRerank()) ? candidates : 0);
        var requested = ids(input.docIds());
        var restricted = ids(options.corpusIds());
        Predicate<DocumentItem> selected = doc -> (requested == null || requested.contains(doc.id()))
                && (restricted == null || restricted.contains(doc.id()))
                && (doc.status() == DocumentStatus.INDEXED || doc.status() == DocumentStatus.ARCHIVED && requested != null);
        var documents = repository.documents();
        var snapshot = snapshot(documents, selected);
        var searchable = authorized(snapshot, filters);
        var docIds = searchable.keySet().stream().sorted(TextUtils::compareIds).toList();
        boolean useCache = !options.isolateCache() && !Boolean.TRUE.equals(input.bypassCache());
        List<GlossaryTerm> terms = enabled(input.enableGlossary()) ? repository.terms() : List.of();
        String key = useCache ? QueryCacheKey.build(input, documents, options.corpusIds(), terms, options.cacheOptions(), true) : null;
        boolean stale = false;
        if (key != null) {
            var cached = cached(key);
            if (cached != null) {
                var fresh = ensureCurrentAccess(snapshot, selected, filters, cancel);
                if (validCached(cached, fresh)) {
                    return new RetrieveDebugResult(input.query(), cached.originalQuery().equals(cached.rewrittenQuery())
                            ? input.query() : cached.rewrittenQuery(), cached.expansionTerms(), cached.termHits(), cached.route(),
                            cached.hydeDoc(), cached.hydeRollback(), cached.relaxPass(), cached.bm25Top(), cached.vectorTop(),
                            cached.hydeTop(), true, filters, cached.rrfTop(), cached.finalTop(), timings.result());
                }
                stale = true;
            }
        }

        var route = timings.measure("route", () -> QueryRouter.routeQuery(input.query(),
                options.allowLlm() ? gateway : null, options.budget(), cancel, properties.routeTimeoutMs(), options.rateLimited()));
        var rewrite = enabled(input.enableGlossary()) && route.intent() != RouteIntent.CHITCHAT
                ? timings.measure("glossary", () -> GlossaryRewriter.rewrite(input.query(), terms, embed, options.domain(), cancel))
                : new GlossaryRewriter.Result(input.query(), List.of(), List.of(), false);
        var hyde = new HydeRecall(null, false, List.of(), null);
        boolean relax = false;
        boolean embeddingDegraded = false;
        boolean allowEmbeddingFallback = fallbackProperties.enabled()
                && !options.vectorOnly()
                && options.budget() == null
                && !options.strictEmbedding();
        List<RetrieveHit> bm25Top = List.of(), vectorTop = List.of(), hydeTop = List.of(), rrfTop = List.of(), finalTop = List.of();
        if (route.intent() != RouteIntent.CHITCHAT) {
            var searches = new Searches(limit, docIds, filters, timings, options.vectorOnly());
            String query = rewrite.rewrittenQuery();
            String lexicalQuery = String.join(" ", Stream.concat(Stream.of(input.query(), query), rewrite.expansionTerms().stream()).toList());
            var hydeAbort = new CancellationToken();
            boolean useHyde = options.allowLlm() && !options.vectorOnly() && enabled(input.enableHyde())
                    && HydeGenerator.shouldHyde(query, route, new HydeGenerator.Options(options.fastMode(), options.slaMs(),
                    rewrite.ambiguous() || options.ambiguous(), options.noHydeTerms()));
            var bm25Future = parallel.start(() -> searches.lexical(lexicalQuery, .3));
            var vectorFuture = parallel.start(() -> recallPrimaryVector(query, searches, allowEmbeddingFallback,
                    useHyde ? hydeAbort : null, cancel, parallel, timings));
            var hydeFuture = useHyde ? parallel.start(() -> timings.measure("hyde",
                    () -> hyde(query, options, searches, useCache, cancel, hydeAbort)))
                    : CompletableFuture.completedFuture(hyde);
            parallel.awaitAll(List.of(bm25Future, vectorFuture, hydeFuture));
            var original = vectorFuture.join();
            hyde = hydeFuture.join();
            embeddingDegraded = original.embeddingDegraded();
            var fresh = ensureCurrentAccess(snapshot, selected, filters, cancel);
            var bm25 = filter(bm25Future.join(), fresh, filters);
            var vector = embeddingDegraded ? new Filtered(List.of(), false) : filter(original.hits(), fresh, filters);
            var hydeHits = embeddingDegraded ? new Filtered(List.of(), false) : filter(hyde.hits(), fresh, filters);
            stale |= bm25.stripped() || vector.stripped() || hydeHits.stripped();
            if (embeddingDegraded) {
                if (useHyde) {
                    hyde = new HydeRecall(hyde.doc(), true, List.of(), null);
                }
                recordEmbeddingDegradation(original.degradeFailure(), "bm25_fallback",
                        useHyde ? "suppressed" : "inactive", input.query(), docIds.size(), span);
            } else {
                if (hyde.embedFailure() != null) {
                    recordEmbeddingDegradation(hyde.embedFailure(), "hyde_rollback", "rollback",
                            input.query(), docIds.size(), span);
                }
                hyde = new HydeRecall(hyde.doc(), hyde.rollback() || useHyde && hyde.doc() != null
                        && !hyde.doc().isBlank() && HydeGenerator.shouldRollback(vector.hits().size(), hydeHits.hits().size()),
                        hydeHits.hits(), hyde.embedFailure());
                if (hyde.rollback()) hyde = new HydeRecall(hyde.doc(), true, List.of(), hyde.embedFailure());
            }
            if (bm25.hits().isEmpty() && vector.hits().isEmpty() && hyde.hits().isEmpty() && !docIds.isEmpty()) {
                relax = true;
                var relaxedBm25 = parallel.start(() -> searches.lexical(lexicalQuery, .1));
                var relaxedVector = embeddingDegraded
                        ? CompletableFuture.completedFuture(List.<SearchHit>of())
                        : parallel.start(() -> searches.semantic(original.embedding(), .03));
                parallel.awaitAll(List.of(relaxedBm25, relaxedVector));
                fresh = ensureCurrentAccess(snapshot, selected, filters, cancel);
                bm25 = filter(relaxedBm25.join(), fresh, filters);
                vector = embeddingDegraded ? new Filtered(List.of(), false) : filter(relaxedVector.join(), fresh, filters);
                stale |= bm25.stripped() || vector.stripped();
            }
            var versions = fresh;
            bm25Top = bm25.hits().stream().limit(topK).map(hit -> toHit(hit, versions,
                    new RetrieveScores(hit.score(), null, null, null, hit.score()), null)).toList();
            vectorTop = vectorTop(vector.hits(), topK, versions);
            hydeTop = vectorTop(hyde.hits(), topK, versions);
            var weights = weights(query, options, !hyde.hits().isEmpty(), embeddingDegraded);
            var lexical = bm25.hits();
            var semantic = vector.hits();
            var hypothetical = hyde.hits();
            var fused = timings.measure("rrf", () -> RrfFusion.fuse(lexical, semantic, weights, 60, hypothetical));
            double maxRrf = fused.isEmpty() || fused.getFirst().score() == 0 ? 1 : fused.getFirst().score();
            rrfTop = fused.stream().limit(topK).map(entry -> toHit(entry.value(), versions,
                    scores(entry, null, entry.score() / maxRrf), null)).toList();
            var ranked = rank(input, options, query, fused, maxRrf, candidates, topK, cancel, timings);
            var expanded = ranked.stream().map(row -> parallel.start(() -> toHit(row.hit(), versions, row.scores(),
                    enabled(input.enableParentExpand()) ? parentContent(row.hit()) : null))).toList();
            parallel.awaitAll(expanded);
            finalTop = expanded.stream().map(CompletableFuture::join).toList();
        }
        span.setAttribute("embeddingDegraded", embeddingDegraded);
        ensureCurrentAccess(snapshot, selected, filters, cancel);
        var result = new RetrieveDebugResult(input.query(), rewrite.rewrittenQuery(), rewrite.expansionTerms(), rewrite.termHits(),
                route, JsonNullable.of(hyde.doc()), hyde.rollback(), relax, bm25Top, vectorTop, hydeTop, false, filters,
                rrfTop, finalTop, timings.result());
        if (key != null && !hyde.rollback() && !stale && !embeddingDegraded) {
            try {
                cache.setQueryCache(key, json.writeValueAsString(result));
            } catch (RuntimeException | IOException ignored) {
                LOG.debug("Query cache write failed");
            }
            ensureCurrentAccess(snapshot, selected, filters, cancel);
        }
        return result;
    }

    private RetrieveDebugResult cached(String key) {
        try {
            String payload = cache.getQueryCache(key);
            if (payload != null) {
                var value = json.readValue(payload, RetrieveDebugResult.class);
                if (value != null && value.route() != null && value.route().intent() != null && value.finalTop() != null
                        && value.bm25Top() != null && value.vectorTop() != null && value.hydeTop() != null
                        && value.rrfTop() != null && value.originalQuery() != null && value.rewrittenQuery() != null) return value;
            }
        } catch (RuntimeException | IOException ignored) {
            LOG.debug("Query cache read failed");
        }
        return null;
    }

    private static boolean validCached(RetrieveDebugResult cached, Map<String, CorpusDocument> current) {
        return Stream.of(cached.bm25Top(), cached.vectorTop(), cached.hydeTop(), cached.rrfTop(), cached.finalTop())
                .flatMap(Collection::stream).allMatch(hit -> hit != null && current.containsKey(hit.docId())
                        && Objects.equals(hit.docVersion(), current.get(hit.docId()).version()));
    }

    private Map<String, CorpusDocument> ensureCurrentAccess(Map<String, CorpusDocument> expected,
                                                             Predicate<DocumentItem> selected, RetrievalFilters filters,
                                                             CancellationToken cancel) {
        cancel.throwIfCancelled();
        var current = snapshot(repository.documents(), selected);
        if (!current.equals(expected)) {
            throw new RagException("RETRIEVAL_CORPUS_CHANGED", "检索期间文档权限或语料已更新，请重试。",
                    HttpStatus.CONFLICT, true, Map.of());
        }
        cancel.throwIfCancelled();
        return authorized(current, filters);
    }

    private record CorpusDocument(int version, long updatedAt, DocumentStatus status, String department, List<String> roles) {
        CorpusDocument(DocumentItem doc) {
            this(doc.version(), doc.updatedAt(), doc.status(), doc.department(),
                    doc.accessRoles() == null ? null : List.copyOf(doc.accessRoles()));
        }
    }

    private static Map<String, CorpusDocument> snapshot(List<DocumentItem> docs, Predicate<DocumentItem> selected) {
        return docs.stream().filter(selected).collect(Collectors.toMap(DocumentItem::id, CorpusDocument::new));
    }

    private static Map<String, CorpusDocument> authorized(Map<String, CorpusDocument> docs, RetrievalFilters filters) {
        return docs.entrySet().stream().filter(entry -> {
            var doc = entry.getValue();
            var access = AccessPolicy.indexedAccess(new com.ragworkbench.shared.DocumentAccess(doc.department(), doc.roles()));
            return AccessPolicy.permits(access, filters);
        }).collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private record Filtered(List<SearchHit> hits, boolean stripped) {}
    private static Filtered filter(List<SearchHit> hits, Map<String, CorpusDocument> current, RetrievalFilters filters) {
        var allowed = hits.stream().filter(hit -> current.containsKey(hit.chunk().docId())
                && (filters.headingPath() == null || filters.headingPath().stream()
                .allMatch(String.join(" / ", hit.chunk().headingPath())::contains))).toList();
        return new Filtered(allowed, allowed.size() != hits.size());
    }

    private record OriginalRecall(float[] embedding, List<SearchHit> hits,
                                  EmbeddingFallbackPolicy.RecoverableFailure degradeFailure) {
        static OriginalRecall degraded(EmbeddingFallbackPolicy.RecoverableFailure failure) {
            return new OriginalRecall(null, List.of(), failure);
        }

        boolean embeddingDegraded() {
            return degradeFailure != null;
        }
    }

    private record HydeRecall(String doc, boolean rollback, List<SearchHit> hits,
                              EmbeddingFallbackPolicy.RecoverableFailure embedFailure) {}

    private OriginalRecall recallPrimaryVector(String query, Searches searches, boolean allowFallback,
                                               CancellationToken hydeAbort, CancellationToken cancel,
                                               Parallel parallel, Timings timings) {
        float[] embedding;
        try {
            embedding = timings.measure("vector", () -> embed.embed(List.of(query)).getFirst());
        } catch (RuntimeException error) {
            cancel.throwIfCancelled();
            parallel.throwIfExpired();
            if (!allowFallback) throw error;
            var failure = EmbeddingFallbackPolicy.classifyRecoverable(error);
            if (failure == null) throw error;
            if (hydeAbort != null) hydeAbort.cancel();
            return OriginalRecall.degraded(failure);
        }
        return new OriginalRecall(embedding, searches.semantic(embedding, .1), null);
    }

    private void recordEmbeddingDegradation(EmbeddingFallbackPolicy.RecoverableFailure failure, String outcome,
                                            String hydeBranch, String query, int docScopeSize, LangfuseTracer.Scope span) {
        meters.counter("rag_retrieval_embedding_fallback_total",
                "outcome", outcome, "reason", failure.reason(), "hyde", hydeBranch).increment();
        span.setAttribute("degradeMode", outcome);
        span.setAttribute("degradeReason", failure.reason());
        span.setAttribute("hydeBranch", hydeBranch);
        LOG.warn("Embedding provider temporarily unavailable outcome={} reason={} errorCode={} upstreamStatus={} hydeBranch={} queryChars={} docScopeSize={}",
                outcome, failure.reason(), failure.errorCode(),
                failure.upstreamStatus() == null ? "none" : failure.upstreamStatus(),
                hydeBranch, query == null ? 0 : query.length(), docScopeSize);
    }

    private HydeRecall hyde(String query, RetrievalOptions options, Searches searches, boolean useCache,
                            CancellationToken cancel, CancellationToken hydeAbort) {
        var hydeCancel = new CancellationToken();
        long timeout = options.slaMs() != null ? options.slaMs() : Math.max(3_000L, properties.routeTimeoutMs() * 2L);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        var generated = new AtomicReference<String>();
        var embedFailed = new AtomicReference<EmbeddingFallbackPolicy.RecoverableFailure>();
        try (var regParent = cancel.onCancel(hydeCancel::cancel);
             var regAbort = hydeAbort.onCancel(hydeCancel::cancel)) {
            return hydeCancel.within(timeout, () -> {
                long remaining = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                int modelTimeout = (int) Math.min(remaining, Integer.MAX_VALUE);
                String doc = HydeGenerator.hypothetical(query, gateway, useCache ? cache : null,
                        options.budget(), hydeCancel, options.rateLimited(), modelTimeout);
                if (doc.isBlank()) return new HydeRecall(null, false, List.of(), null);
                generated.set(doc);
                hydeCancel.throwIfCancelled();
                List<float[]> vectors;
                try {
                    vectors = embed.embed(List.of(doc));
                } catch (RuntimeException error) {
                    embedFailed.set(EmbeddingFallbackPolicy.classifyRecoverable(error));
                    throw error;
                }
                hydeCancel.throwIfCancelled();
                return new HydeRecall(doc, false, searches.semantic(vectors.getFirst(), .1), null);
            });
        } catch (TimeoutException error) {
            hydeCancel.cancel();
            return new HydeRecall(generated.get(), true, List.of(), null);
        } catch (RuntimeException error) {
            cancel.throwIfCancelled();
            if (error instanceof RagException rag
                    && ("EVAL_BUDGET_EXCEEDED".equals(rag.detail().code())
                    || "RATE_LIMIT_EXCEEDED".equals(rag.detail().code()))) {
                throw error;
            }
            if (hydeAbort.isCancelled()) {
                return new HydeRecall(generated.get(), true, List.of(), null);
            }
            ModelGateway.rethrowControlFailure(error, cancel);
            return new HydeRecall(generated.get(), true, List.of(), embedFailed.get());
        } finally {
            hydeCancel.cancel();
        }
    }

    private record Ranked(SearchHit hit, RetrieveScores scores) {}
    private List<Ranked> rank(RetrieveRequest input, RetrievalOptions options, String query, List<RrfFusion.Entry> fused,
                              double maxRrf, int candidates, int topK, CancellationToken cancel, Timings timings) {
        var shortlist = fused.stream().limit(enabled(input.enableRerank()) ? candidates : topK).toList();
        List<Double> reranked = null;
        if (enabled(input.enableRerank()) && !shortlist.isEmpty()) {
            try {
                reranked = timings.measure("rerank", () -> rerank.rerank(query,
                        shortlist.stream().map(entry -> entry.value().chunk().contentForEmbed()).toList(), options.budget(), cancel));
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
            }
        }
        var ranked = new ArrayList<Ranked>();
        for (int i = 0; i < shortlist.size(); i++) {
            var entry = shortlist.get(i);
            Double score = reranked == null ? null : reranked.get(i);
            double finalScore = score == null ? .7 * RerankClient.termCoverage(query, entry.value().chunk().contentForEmbed())
                    + .3 * Math.max(0, Math.max(orZero(entry.vector()), orZero(entry.hyde())))
                    : .7 * score + .3 * entry.score() / maxRrf;
            ranked.add(new Ranked(entry.value(), scores(entry, score, finalScore)));
        }
        if (reranked != null) ranked.sort(Comparator.comparingDouble((Ranked row) -> row.scores().finalScore()).reversed()
                .thenComparing(row -> row.hit().id(), TextUtils::compareIds));
        return ranked.stream().limit(topK).toList();
    }

    private String parentContent(SearchHit hit) {
        String parentId = hit.chunk().parentId();
        if (parentId == null || parentId.isEmpty()) return null;
        return repository.chunk(parentId).filter(parent -> parent.docId().equals(hit.chunk().docId()))
                .map(ChunkItem::content).orElse(null);
    }

    private static RrfFusion.Weights weights(String query, RetrievalOptions options, boolean hasHyde, boolean embeddingDegraded) {
        if (options.vectorOnly()) return new RrfFusion.Weights(0, 1, 0);
        if (embeddingDegraded) return new RrfFusion.Weights(1, 0, 0);
        if (hasHyde) return options.fixedWeights() ? new RrfFusion.Weights(.4, .4, .2) : new RrfFusion.Weights(.45, .35, .2);
        return RrfFusion.queryWeights(!options.fixedWeights()
                && (query.codePointCount(0, query.length()) <= 6 || QueryRouter.hasFactSignal(query)));
    }

    private static RetrieveScores scores(RrfFusion.Entry entry, Double rerank, double score) {
        return new RetrieveScores(entry.bm25(), entry.vector(), entry.score(), rerank, score);
    }

    private static List<RetrieveHit> vectorTop(List<SearchHit> hits, int topK, Map<String, CorpusDocument> versions) {
        return hits.stream().limit(topK).map(hit -> toHit(hit, versions,
                new RetrieveScores(null, hit.score(), null, null, hit.score()), null)).toList();
    }

    private static RetrieveHit toHit(SearchHit hit, Map<String, CorpusDocument> versions, RetrieveScores scores, String parent) {
        var chunk = hit.chunk();
        return new RetrieveHit(hit.id(), chunk.docId(), chunk.docName(), versions.get(chunk.docId()).version(),
                chunk.kind(), chunk.content(), parent, chunk.positions(), chunk.headingPath(), scores);
    }

    private static Set<String> ids(List<String> ids) { return ids == null ? null : new HashSet<>(ids); }
    private static boolean enabled(Boolean value) { return !Boolean.FALSE.equals(value); }
    private static double orZero(Double value) { return value == null ? 0 : value; }

    private final class Searches {
        private final int limit;
        private final List<String> ids;
        private final RetrievalFilters filters;
        private final Timings timings;
        private final boolean vectorOnly;

        private Searches(int limit, List<String> ids, RetrievalFilters filters, Timings timings, boolean vectorOnly) {
            this.limit = limit;
            this.ids = ids;
            this.filters = filters;
            this.timings = timings;
            this.vectorOnly = vectorOnly;
        }

        private SearchOptions options(double threshold) {
            return new SearchOptions(limit, ids, threshold, filters.accessRole(), filters.department(), filters.headingPath());
        }

        List<SearchHit> lexical(String query, double threshold) {
            return vectorOnly ? List.of() : timings.measure("bm25", () -> store.searchBm25(query, options(threshold)));
        }

        List<SearchHit> semantic(float[] embedding, double threshold) {
            return timings.measure("vector", () -> store.searchVector(embedding, options(threshold)));
        }
    }

    private final class Timings {
        private final long start = System.nanoTime();
        private final Map<String, LongAdder> nanos = STAGES.stream().collect(Collectors.toMap(stage -> stage, stage -> new LongAdder()));

        <T> T measure(String stage, Supplier<T> action) {
            long begin = System.nanoTime();
            try {
                return action.get();
            } finally {
                long elapsed = System.nanoTime() - begin;
                nanos.get(stage).add(elapsed);
                record(stage, elapsed);
            }
        }

        void record(String stage, long elapsed) {
            meters.timer("rag_retrieval_stage_seconds", "stage", stage).record(elapsed, TimeUnit.NANOSECONDS);
        }

        long elapsed() { return System.nanoTime() - start; }
        double ms(String stage) { return nanos.get(stage).sum() / 1_000_000.0; }
        RetrieveTimingsMs result() {
            return new RetrieveTimingsMs(ms("route"), ms("glossary"), ms("hyde"), ms("bm25"), ms("vector"),
                    ms("rrf"), ms("rerank"), elapsed() / 1_000_000.0);
        }
    }

    private static final class Parallel implements AutoCloseable {
        private final CancellationToken cancel;
        private final long deadline;
        private final List<Runnable> stops = new ArrayList<>();

        private Parallel(CancellationToken cancel, long overallTimeoutMs) {
            this.cancel = cancel;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(overallTimeoutMs);
        }

        <T> CompletableFuture<T> start(Supplier<T> operation) {
            var result = new CompletableFuture<T>();
            var parentCtx = com.ragworkbench.observability.LangfuseTracer.capture();
            Thread worker = Thread.ofVirtual().unstarted(() -> {
                try (var registration = cancel.interruptCurrentThread();
                     var ignored = com.ragworkbench.observability.LangfuseTracer.attach(parentCtx)) {
                    cancel.throwIfCancelled();
                    T value = operation.get();
                    cancel.throwIfCancelled();
                    result.complete(value);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            stops.add(() -> {
                if (!result.isDone() && result.cancel(false)) worker.interrupt();
            });
            worker.start();
            return result;
        }

        void awaitAll(List<? extends CompletableFuture<?>> results) {
            var failed = new CompletableFuture<Void>();
            for (var result : results) result.whenComplete((value, error) -> {
                if (error != null) failed.completeExceptionally(error);
            });
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                CompletableFuture.anyOf(failed, CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)))
                        .get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                close();
                throw new RagException("RETRIEVAL_TIMEOUT", "检索超时，请稍后重试。",
                        HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Retrieval interrupted");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException error) throw error;
                if (e.getCause() instanceof Error error) throw error;
                throw new IllegalStateException(e.getCause());
            }
        }

        void throwIfExpired() {
            if (deadline - System.nanoTime() <= 0) {
                throw new RagException("RETRIEVAL_TIMEOUT", "检索超时，请稍后重试。",
                        HttpStatus.GATEWAY_TIMEOUT, true, Map.of());
            }
        }

        @Override public void close() { stops.forEach(Runnable::run); }
    }
}
