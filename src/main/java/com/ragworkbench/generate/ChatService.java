package com.ragworkbench.generate;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.CitationParser.CitedSentence;
import com.ragworkbench.generate.agentic.AgenticModels.AgenticSummary;
import com.ragworkbench.generate.agentic.AgenticRagService;
import com.ragworkbench.provider.*;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.retrieve.QueryRouter;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.repo.Repository;
import com.ragworkbench.storage.repo.SessionRecord;
import com.ragworkbench.storage.repo.SessionRecord.SourceDependency;
import org.openapitools.jackson.nullable.JsonNullable;
import com.ragworkbench.observability.LangfuseTracer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class ChatService {
    private static final String UNVERIFIED = "这项结论未能核实。";
    private static final String CHAT_FAILURE = "问答处理失败，请重试。";
    private static final String UNSCOPED = "[null,null]";
    private static final Pattern INLINE_MARKER = Pattern.compile("\\[\\d+\\]");
    private static final Verification.Gates SKIPPED = new Verification.Gates(
            GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED);

    public record CreatedSession(String sessionId, long createdAt) {}
    public record SessionSummary(String sessionId, String title, long updatedAt, long turnCount) {}
    public record SemanticResult(List<CitedSentence> sentences, GateResult gate) {}
    public record TokenUsage(
            long promptTokens,
            long completionTokens,
            long totalTokens,
            int modelCalls,
            int embeddingCalls,
            int rerankCalls
    ) {}

    public record AskResult(String question, String answer, EvidenceLevel evidenceLevel, RouteDecision route,
                            boolean cacheHit, RetrievalFilters appliedFilters, List<CitationItem> citations,
                            Verification verification, ChatEvent.TimingsMs timingsMs,
                            @JsonInclude(JsonInclude.Include.NON_NULL) AgenticSummary agentic,
                            @JsonInclude(JsonInclude.Include.NON_NULL) TokenUsage usage) {
        @com.fasterxml.jackson.annotation.JsonProperty("toolsCalled")
        public List<String> toolsCalled() {
            if (agentic == null || agentic.degradedToBasic()) return List.of("retrieve");
            var tools = new java.util.ArrayList<String>();
            if (agentic.retrievalsUsed() > 0) tools.add("retrieve");
            if (agentic.stages().stream().anyMatch(s -> "rewrite".equals(s.stage()))) tools.add("rewrite");
            return List.copyOf(tools);
        }

        public AskResult(String question, String answer, EvidenceLevel evidenceLevel, RouteDecision route,
                         boolean cacheHit, RetrievalFilters appliedFilters, List<CitationItem> citations,
                         Verification verification, ChatEvent.TimingsMs timingsMs) {
            this(question, answer, evidenceLevel, route, cacheHit, appliedFilters, citations, verification, timingsMs, null, null);
        }

        public AskResult(String question, String answer, EvidenceLevel evidenceLevel, RouteDecision route,
                         boolean cacheHit, RetrievalFilters appliedFilters, List<CitationItem> citations,
                         Verification verification, ChatEvent.TimingsMs timingsMs, AgenticSummary agentic) {
            this(question, answer, evidenceLevel, route, cacheHit, appliedFilters, citations, verification, timingsMs, agentic, null);
        }
    }
    public record EvaluationAnswer(EvidenceLevel level, String answer, int citations, Verification verification) {}

    private final RagProperties properties;
    private final Repository repository;
    private final HybridRetrievalService retrieval;
    private final ModelGateway gateway;
    private final DistributedLock lock;
    private final AnswerVerifier verifier;
    private final AgenticRagService agentic;

    public ChatService(RagProperties properties, Repository repository, HybridRetrievalService retrieval,
                       ModelGateway gateway, DistributedLock lock, AnswerVerifier verifier) {
        this(properties, repository, retrieval, gateway, lock, verifier,
                new AgenticRagService(AgenticProperties.defaults(), properties, repository, retrieval, gateway, verifier));
    }

    @Autowired
    public ChatService(RagProperties properties, Repository repository, HybridRetrievalService retrieval,
                       ModelGateway gateway, DistributedLock lock, AnswerVerifier verifier,
                       AgenticRagService agentic) {
        this.properties = properties;
        this.repository = repository;
        this.retrieval = retrieval;
        this.gateway = gateway;
        this.lock = lock;
        this.verifier = verifier;
        this.agentic = agentic;
    }

    public ChatMode validateMode(ChatMode mode, Boolean fastMode) {
        ChatMode resolved = mode == null ? ChatMode.BASIC : mode;
        if (resolved == ChatMode.DEEP) {
            if (Boolean.TRUE.equals(fastMode)) {
                throw new RagException("INVALID_REQUEST", "深度思考模式与 fastMode=true 冲突，不能同时启用。",
                        HttpStatus.BAD_REQUEST, false, Map.of());
            }
            if (!agentic.properties().enabled()) {
                throw new RagException("DEEP_MODE_DISABLED", "当前环境未启用深度思考模式（rag.agentic.enabled=false）。",
                        HttpStatus.BAD_REQUEST, false, Map.of());
            }
        }
        return resolved;
    }

    public CreatedSession createSession(String title, List<String> docIds) {
        return createSession(title, docIds, null, null);
    }

    public CreatedSession createSession(String title, List<String> docIds, String accessScope) {
        return createSession(title, docIds, accessScope, null);
    }

    public CreatedSession createSession(String title, List<String> docIds, String accessScope, String clientId) {
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        repository.saveSession(new SessionRecord(title == null ? "新对话" : title, now, now,
                SessionStateResolver.newState(id, docIds), accessScope, null, List.of(), clientId));
        return new CreatedSession(id, now);
    }

    public SessionRecord requireSession(String id) {
        return requireSession(id, null, null);
    }

    public SessionRecord requireSession(String id, String accessScope) {
        return requireSession(id, accessScope, null);
    }

    public SessionRecord requireSession(String id, String accessScope, String clientId) {
        var session = repository.session(id).orElseThrow(() -> RagException.notFound("会话"));
        if (!Objects.equals(session.clientId(), clientId)) {
            throw RagException.notFound("会话");
        }
        if (accessScope == null) return session;
        if (!matchesScope(session, accessScope)) {
            throw new RagException("FORBIDDEN", "无权访问该会话。", HttpStatus.FORBIDDEN, false, Map.of());
        }
        var state = session.state();
        int count = scopeTurnCount(session);
        var scoped = count < state.turns().size()
                ? new SessionState(state.sessionId(), List.copyOf(SessionStateResolver.tail(state.turns(), count)),
                        state.resolvedQuery(), state.entities(), state.filters(), state.lastCitations(), state.hydeCache())
                : state;
        var historical = historicalDependencies(session, scoped);
        if (!knownHistory(session, scoped) || (!historical.isEmpty() && !dependenciesAuthorized(historical,
                currentDocuments(new CancellationToken()), scopeFilters(accessScope), scoped.filters().docIds()))) {
            var cleared = SessionStateResolver.newState(scoped.sessionId(), scoped.filters().docIds());
            return new SessionRecord(session.title(), session.createdAt(), session.updatedAt(), cleared,
                    session.accessScope(), 0, List.of(), session.clientId());
        }
        return scoped == state ? session
                : new SessionRecord(session.title(), session.createdAt(), session.updatedAt(), scoped,
                        session.accessScope(), count, session.sourceDependencies(), session.clientId());
    }

    public List<SessionSummary> listSessions() {
        return listSessions(null, null);
    }

    public List<SessionSummary> listSessions(String accessScope) {
        return listSessions(accessScope, null);
    }

    public List<SessionSummary> listSessions(String accessScope, String clientId) {
        return repository.sessions().stream()
                .filter(session -> Objects.equals(session.clientId(), clientId))
                .filter(session -> accessScope == null || matchesScope(session, accessScope))
                .sorted(Comparator.comparingLong(SessionRecord::updatedAt).reversed())
                .map(session -> new SessionSummary(session.state().sessionId(), session.title(), session.updatedAt(),
                        SessionStateResolver.tail(session.state().turns(), accessScope == null ? session.state().turns().size()
                                : scopeTurnCount(session)).stream().filter(turn -> turn.role() == SessionRole.USER).count())).toList();
    }

    public void deleteSession(String id) {
        deleteSession(id, null, null);
    }

    public void deleteSession(String id, String accessScope) {
        deleteSession(id, accessScope, null);
    }

    public void deleteSession(String id, String accessScope, String clientId) {
        lock.runWithLock("session:" + id, () -> {
            requireSession(id, accessScope, clientId);
            repository.deleteSession(id);
        });
    }

    public static String accessScope(String role, String department) {
        return accessScope(AccessPolicy.effectiveFilters(new RetrievalFilters(role, department, null)));
    }

    private static String accessScope(RetrievalFilters effective) {
        return ProviderHttp.json(Arrays.asList(effective.accessRole(), effective.department()));
    }

    private static boolean matchesScope(SessionRecord session, String scope) {
        return scope.equals(Objects.requireNonNullElse(session.accessScope(), UNSCOPED));
    }

    private static RetrievalFilters scopeFilters(String accessScope) {
        try {
            var node = ProviderHttp.read(accessScope);
            if (node.isArray() && node.size() == 2) {
                String role = node.get(0).isTextual() ? node.get(0).textValue() : null;
                String department = node.get(1).isTextual() ? node.get(1).textValue() : null;
                return AccessPolicy.effectiveFilters(new RetrievalFilters(role, department, null));
            }
        } catch (IOException ignored) {
            // Fall through to fail-closed error below.
        }
        throw new RagException("FORBIDDEN", "无权访问该会话。", HttpStatus.FORBIDDEN, false, Map.of());
    }

    private static int scopeTurnCount(SessionRecord session) {
        int count = session.state().turns().size();
        return session.scopeTurnCount() == null ? count : Math.clamp(session.scopeTurnCount(), 0, count);
    }

    public List<GlossaryTerm> listTerms(String domain) {
        return repository.terms().stream().filter(term -> domain == null || domain.isEmpty() || domain.equals(term.domain())).toList();
    }

    public GlossaryTerm saveTerm(GlossaryTerm term) {
        return lock.runWithLock("glossary", () -> {
            String id = term.id();
            if (id == null) id = repository.terms().stream().filter(old -> old.term().equals(term.term())
                    && old.domain().equals(term.domain())).findFirst().map(GlossaryTerm::id).orElseGet(() -> UUID.randomUUID().toString());
            var item = new GlossaryTerm(id, term.term(), term.synonyms(), term.definition(), term.contextTags(),
                    term.domain(), term.usageExample(), term.stopWords());
            repository.saveTerm(item);
            return item;
        });
    }

    public List<RetrieveHit> selectSources(List<RetrieveHit> hits, EvidenceLevel level) {
        if (level == EvidenceLevel.REFUSED) return List.of();
        if (level == EvidenceLevel.WEAK) return hits.stream().limit(1).toList();
        var thresholds = properties.evidence();
        return hits.stream().filter(hit -> hit.scores().rerank() == null
                ? hit.scores().finalScore() >= thresholds.local().weak() : hit.scores().rerank() >= thresholds.rerank().weak()).toList();
    }

    public static SemanticResult semanticVerify(List<CitedSentence> sentences, List<RetrieveHit> hits,
                                                 ModelGateway gateway, CancellationToken cancel) {
        return semanticVerify(sentences, hits, gateway, cancel, false, () -> {});
    }

    private static SemanticResult semanticVerify(List<CitedSentence> sentences, List<RetrieveHit> hits,
                                                  ModelGateway gateway, CancellationToken cancel, boolean online,
                                                  Runnable verifySources) {
        var checked = new ArrayList<CitedSentence>();
        GateResult gate = GateResult.PASS;
        for (var sentence : sentences) {
            cancel.throwIfCancelled();
            var sources = sentence.indices().stream().filter(index -> index >= 1 && index <= hits.size())
                    .map(index -> hits.get(index - 1).snippet()).toList();
            if (sources.isEmpty() || sources.size() != sentence.indices().size()) {
                gate = GateResult.FAIL;
                continue;
            }
            try {
                var result = assess(sentence.text(), sources, gateway, cancel, online, verifySources);
                if (result.path("entailed").isBoolean() && result.path("entailed").booleanValue()) {
                    checked.add(sentence);
                    continue;
                }
                var refinement = result.path("refined");
                String refined = refinement.isTextual() ? INLINE_MARKER.matcher(refinement.textValue().strip()).replaceAll("") : "";
                if (!refined.isBlank() && assess(refined, sources, gateway, cancel, online, verifySources).path("entailed").equals(
                        com.fasterxml.jackson.databind.node.BooleanNode.TRUE)) {
                    checked.add(new CitedSentence(refined, sentence.indices(), sentence.ending()));
                } else {
                    gate = GateResult.FAIL;
                }
            } catch (IOException ignored) {
                cancel.throwIfCancelled();
                gate = GateResult.FAIL;
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
                if (error instanceof RagException rag && "RETRIEVAL_CORPUS_CHANGED".equals(rag.detail().code())) throw rag;
                gate = GateResult.FAIL;
            }
        }
        return new SemanticResult(List.copyOf(checked), gate);
    }

    private static com.fasterxml.jackson.databind.JsonNode assess(String claim, List<String> sources,
                                                                  ModelGateway gateway, CancellationToken cancel,
                                                                  boolean online, Runnable verifySources) throws IOException {
        String mock = ProviderHttp.json(Map.of("entailed", sources.stream().anyMatch(source -> source.contains(claim)), "refined", ""));
        var request = new GatewayRequest(Tier.BALANCED, List.of(
                new Message("system", "根据证据判断结论是否完全成立。只返回 JSON {entailed:boolean, refined:string}。不成立时可给出一句证据可直接支持的修订。"),
                new Message("user", ProviderHttp.json(Map.of("claim", claim, "sources", sources)))),
                true, 220, mock, null, online, null);
        verifySources.run();
        return ProviderHttp.read(gateway.complete(request, cancel));
    }

    public void stream(ChatRequest request, Consumer<ChatEvent> sink, CancellationToken cancel) {
        stream(request, sink, cancel, null);
    }

    public void stream(ChatRequest request, Consumer<ChatEvent> sink, CancellationToken cancel, String clientId) {
        long start = System.nanoTime();
        String turnId = UUID.randomUUID().toString();
        var timings = new Timings();
        var delivery = new EventDelivery(sink, cancel);
        try (var registration = cancel.interruptCurrentThread();
             var span = LangfuseTracer.active().startSpan("chat.stream", Map.of(
                     "mode", request.mode() == null ? "basic" : request.mode().value(),
                     "questionChars", request.question() == null ? 0 : request.question().length()))) {
            try {
                lock.runWithLock("session:" + request.sessionId(), () -> runTurn(request, delivery::emit, cancel, timings, clientId));
            } catch (RuntimeException error) {
                span.recordError(error);
                throw error;
            } finally {
                if (cancel.isCancelled()) span.setAttribute("cancelled", true);
            }
        } catch (RuntimeException error) {
            if (!cancel.isCancelled() && !(error instanceof CancellationException)) {
                delivery.fail(request, error);
            } else {
                cancel.cancel();
                return;
            }
        } finally {
            if (!cancel.isCancelled()) delivery.emit(new ChatEvent.Done(turnId, timings.result(start)));
        }
    }

    private void runTurn(ChatRequest request, Consumer<ChatEvent> emit, CancellationToken cancel, Timings timings, String clientId) {
        cancel.throwIfCancelled();
        var session = requireSession(request.sessionId(), null, clientId);
        var prior = session.state();
        var sessionFilters = SessionStateResolver.effectiveFilters(prior.filters(), request);
        var explicitDocIds = sessionFilters.docIds();
        var filters = AccessPolicy.effectiveFilters(new RetrievalFilters(request.accessRole(), request.department(),
                sessionFilters.headingPath()));
        String accessScope = accessScope(filters);
        boolean sameScope = matchesScope(session, accessScope);
        int scopeTurns = sameScope ? scopeTurnCount(session) : 0;
        var previous = new SessionState(prior.sessionId(), List.copyOf(SessionStateResolver.tail(prior.turns(), scopeTurns)),
                sameScope ? prior.resolvedQuery() : "", sameScope ? prior.entities() : Map.of(), prior.filters(),
                sameScope ? prior.lastCitations() : List.of(), sameScope ? prior.hydeCache() : null);
        var historical = sameScope ? historicalDependencies(session, previous) : List.<SourceDependency>of();
        boolean historyValid = !sameScope || (knownHistory(session, previous) && (historical.isEmpty()
                || dependenciesAuthorized(historical, currentDocuments(cancel), filters, explicitDocIds)));
        if (!historyValid) {
            previous = SessionStateResolver.newState(prior.sessionId(), explicitDocIds);
            repository.saveSession(new SessionRecord(session.title(), session.createdAt(), session.updatedAt(),
                    previous, accessScope, 0, List.of(), session.clientId()));
        }
        var retainedDependencies = historyValid ? historical : List.<SourceDependency>of();
        var route = QueryRouter.ruleRoute(request.question());
        boolean greeting = properties.mode() == RagMode.MOCK && route != null && route.intent() == RouteIntent.CHITCHAT;
        var state = greeting
                ? new SessionState(previous.sessionId(), previous.turns(), request.question(), previous.entities(),
                        sessionFilters, previous.lastCitations(), previous.hydeCache())
                : SessionStateResolver.resolveState(previous, request, gateway, cancel, null, true, sessionFilters);
        ChatMode effectiveMode = validateMode(request.mode(), request.fastMode());
        String degradeNotice = null;
        if (effectiveMode == ChatMode.DEEP && !greeting) {
            String history = SessionStateResolver.previousSummary(previous);
            var outcome = agentic.execute(request.question(), state.resolvedQuery(), filters, state.filters().docIds(),
                    retainedDependencies, request.bypassCache(), request.enableSemanticVerify(), history, true, emit, cancel);
            if (!outcome.degradedToBasic()) {
                timings.retrieve = outcome.timingsMs().retrieve();
                timings.generate = outcome.timingsMs().generate();
                timings.verify = outcome.timingsMs().verify();
                verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                emit.accept(new ChatEvent.Meta(outcome.route(), state.resolvedQuery(), outcome.termHits(),
                        JsonNullable.undefined(), null, false, filters));
                verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                emit.accept(new ChatEvent.Retrieval(outcome.evidenceLevel(), outcome.relaxPass(), outcome.bm25Count(),
                        outcome.vectorCount(), outcome.sources(), outcome.hydeCount() > 0 ? outcome.hydeCount() : null, false));
                String answer = outcome.answer();
                for (int start = 0; start < answer.length(); ) {
                    verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                    int end = answer.offsetByCodePoints(start, Math.min(24, answer.codePointCount(start, answer.length())));
                    emit.accept(new ChatEvent.Token(answer.substring(start, end)));
                    start = end;
                }
                verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                emit.accept(new ChatEvent.Citations(outcome.citations()));
                verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                emit.accept(new ChatEvent.Verification(outcome.verification().degradeLevel(),
                        outcome.verification().gates(), outcome.verification().notice()));

                long now = System.currentTimeMillis();
                var turns = new ArrayList<>(previous.turns());
                turns.add(new SessionTurn(SessionRole.USER, request.question(), null, now));
                turns.add(new SessionTurn(SessionRole.ASSISTANT, answer, outcome.citations(), now));
                var entities = new LinkedHashMap<>(state.entities());
                outcome.termHits().forEach(hit -> entities.put(hit.surface(), hit.term()));
                var next = new SessionState(state.sessionId(), List.copyOf(SessionStateResolver.tail(turns, 12)),
                        state.resolvedQuery(), Map.copyOf(entities), state.filters(), outcome.citations(), state.hydeCache());
                verifySourcesAuthorized(outcome.sources(), filters, explicitDocIds, cancel, retainedDependencies);
                var dependencies = new LinkedHashSet<>(retainedDependencies);
                outcome.sources().forEach(hit -> dependencies.add(new SourceDependency(hit.docId(), hit.docVersion())));
                repository.saveSession(new SessionRecord(session.title(), session.createdAt(), now, next, accessScope,
                        next.turns().size(), List.copyOf(dependencies), session.clientId()));
                return;
            }
            degradeNotice = "深度规划失败，已安全降级为基础检索回答。";
        }
        long phaseStart = System.nanoTime();
        boolean fast = Boolean.TRUE.equals(request.fastMode());
        var debug = retrieval.retrieve(retrieveRequest(state.resolvedQuery(), state.filters().docIds(), null, fast,
                request.accessRole(), request.department(), state.filters().headingPath(), request.bypassCache()),
                retrievalOptions(fast, true, true), cancel);
        timings.retrieve = elapsed(phaseStart);
        cancel.throwIfCancelled();
        boolean chitchat = debug.route().intent() == RouteIntent.CHITCHAT;
        var level = chitchat ? EvidenceLevel.NORMAL : verifier.evidenceLevel(debug.finalTop(), properties.evidence());
        var selected = selectSources(debug.finalTop(), level);
        if (properties.mode() == RagMode.MOCK && !selected.isEmpty() && DemoEvidence.isSeeded(selected.getFirst())
                && DemoEvidence.answer(state.resolvedQuery(), selected).isBlank()) {
            level = EvidenceLevel.REFUSED;
        }
        var sources = level == EvidenceLevel.REFUSED ? List.<RetrieveHit>of() : selected;
        var displayHits = level == EvidenceLevel.REFUSED ? debug.finalTop().stream().limit(3).toList() : debug.finalTop();
        verifySourcesAuthorized(displayHits, filters, explicitDocIds, cancel, retainedDependencies);
        emit.accept(new ChatEvent.Meta(debug.route(), state.resolvedQuery(), debug.termHits(), debug.hydeDoc(),
                debug.hydeRollback(), debug.cacheHit(), debug.appliedFilters()));
        verifySourcesAuthorized(displayHits, filters, explicitDocIds, cancel, retainedDependencies);
        emit.accept(new ChatEvent.Retrieval(level, debug.relaxPass(), debug.bm25Top().size(), debug.vectorTop().size(),
                displayHits,
                debug.hydeTop() == null ? null : debug.hydeTop().size(), debug.cacheHit()));

        phaseStart = System.nanoTime();
        boolean g4 = level != EvidenceLevel.REFUSED && !chitchat && !fast && debug.route().complexity() == ModelComplexity.PREMIUM
                && (request.enableSemanticVerify() == null ? properties.semanticVerify() : request.enableSemanticVerify());
        boolean generate = level != EvidenceLevel.REFUSED && !chitchat;
        boolean bufferForTable = generate && TableEvidenceGuard.hasTableHit(sources);
        Runnable verifySources = () -> verifySourcesAuthorized(sources, filters, explicitDocIds, cancel, retainedDependencies);
        var buffer = new AnswerStream(sources.size(), g4 || bufferForTable, emit, verifySources);
        if (generate) {
            verifySources.run();
            String history = SessionStateResolver.previousSummary(previous);
            gateway.stream(generationRequest(state.resolvedQuery(), sources, debug.route().intent(), tier(debug.route(), fast),
                    history, 1000, null, true), buffer::accept, cancel);
        }
        timings.generate = elapsed(phaseStart);

        phaseStart = System.nanoTime();
        var parsed = buffer.parsed();
        var sentences = parsed.sentences();
        var semantic = g4 ? semanticVerify(sentences, sources, gateway, cancel, true, verifySources)
                : new SemanticResult(sentences, GateResult.SKIPPED);
        var tableGuard = generate
                ? TableEvidenceGuard.apply(state.resolvedQuery(), semantic.sentences(), sources)
                : new TableEvidenceGuard.GuardResult(semantic.sentences(), sources, List.of(), false, false, false);
        var effectiveSources = tableGuard.sources();
        var verified = AnswerVerifier.verifyAnswer(tableGuard.sentences(), effectiveSources, level, semantic.gate(),
                imageUrls(effectiveSources, cancel),
                parsed.invalidCitation() > 0 || parsed.unsupported() || tableGuard.blockedAny());
        verifySources.run();
        String answer;
        if (generate) {
            answer = buffer.finish(tableGuard.sentences());
            String tableSuffix = TableEvidenceGuard.suffixForAnswer(answer, tableGuard);
            if (!tableSuffix.isEmpty()) {
                String addition = answer.isEmpty() ? tableSuffix : "\n" + tableSuffix;
                answer = answer + addition;
                emitChunked(addition, emit, verifySources);
            } else if (answer.isEmpty()) {
                answer = UNVERIFIED;
                emit.accept(new ChatEvent.Token(answer));
            }
        } else {
            answer = chitchat ? "你好！可以向我提问知识库中的资料。" : AnswerVerifier.REFUSAL;
            emit.accept(new ChatEvent.Token(answer));
        }
        timings.verify = elapsed(phaseStart);
        var verification = chitchat ? new Verification(DegradeLevel.NORMAL, SKIPPED, null)
                : TableEvidenceGuard.adjustVerification(verified.verification(), tableGuard);
        if (degradeNotice != null) {
            String combined = verification.notice() == null || verification.notice().isBlank()
                    ? degradeNotice : degradeNotice + " " + verification.notice();
            var degradeLevel = verification.degradeLevel() == DegradeLevel.NORMAL
                    ? DegradeLevel.PARTIAL_UNVERIFIED : verification.degradeLevel();
            verification = new Verification(degradeLevel, verification.gates(), combined);
        }
        verifySources.run();
        emit.accept(new ChatEvent.Citations(verified.items()));
        verifySources.run();
        emit.accept(new ChatEvent.Verification(verification.degradeLevel(), verification.gates(), verification.notice()));

        long now = System.currentTimeMillis();
        var turns = new ArrayList<>(previous.turns());
        turns.add(new SessionTurn(SessionRole.USER, request.question(), null, now));
        turns.add(new SessionTurn(SessionRole.ASSISTANT, answer, verified.items(), now));
        var entities = new LinkedHashMap<>(state.entities());
        debug.termHits().forEach(hit -> entities.put(hit.surface(), hit.term()));
        String hyde = debug.hydeDoc().orElse(null);
        var hydeCache = hyde != null && !hyde.isEmpty() && !Boolean.TRUE.equals(debug.hydeRollback())
                ? new SessionState.HydeCache(debug.rewrittenQuery(), hyde, now) : state.hydeCache();
        var next = new SessionState(state.sessionId(), List.copyOf(SessionStateResolver.tail(turns, 12)), state.resolvedQuery(),
                Map.copyOf(entities), state.filters(), verified.items(), hydeCache);
        verifySources.run();
        var dependencies = new LinkedHashSet<>(retainedDependencies);
        sources.forEach(hit -> dependencies.add(new SourceDependency(hit.docId(), hit.docVersion())));
        repository.saveSession(new SessionRecord(session.title(), session.createdAt(), now, next, accessScope,
                next.turns().size(), List.copyOf(dependencies), session.clientId()));
    }

    private static boolean knownHistory(SessionRecord session, SessionState state) {
        return session.sourceDependencies() != null || (state.turns().isEmpty() && state.lastCitations().isEmpty()
                && state.entities().isEmpty() && state.hydeCache() == null && state.resolvedQuery().isEmpty());
    }

    private static List<SourceDependency> historicalDependencies(SessionRecord session, SessionState previous) {
        var dependencies = new LinkedHashSet<SourceDependency>();
        if (session.sourceDependencies() != null) dependencies.addAll(session.sourceDependencies());
        var citations = new ArrayList<>(previous.lastCitations());
        for (var turn : previous.turns()) {
            if (turn.citations() != null) citations.addAll(turn.citations());
        }
        citations.forEach(citation -> dependencies.add(new SourceDependency(citation.docId(), citation.docVersion())));
        return List.copyOf(dependencies);
    }

    private static boolean dependenciesAuthorized(List<SourceDependency> dependencies, Map<String, DocumentItem> current,
                                                  RetrievalFilters filters, List<String> explicitDocIds) {
        return dependencies.stream().allMatch(dependency -> authorized(current.get(dependency.docId()), dependency.version(),
                filters, explicitDocIds));
    }

    private void verifySourcesAuthorized(List<RetrieveHit> sources, RetrievalFilters filters, List<String> explicitDocIds,
                                         CancellationToken cancel) {
        verifySourcesAuthorized(sources, filters, explicitDocIds, cancel, List.of());
    }

    private void verifySourcesAuthorized(List<RetrieveHit> sources, RetrievalFilters filters, List<String> explicitDocIds,
                                         CancellationToken cancel, List<SourceDependency> history) {
        cancel.throwIfCancelled();
        if (sources.isEmpty() && history.isEmpty()) return;
        var current = currentDocuments(cancel);
        if (!sources.stream().allMatch(hit -> authorized(current.get(hit.docId()), hit.docVersion(), filters, explicitDocIds))
                || !dependenciesAuthorized(history, current, filters, explicitDocIds)) {
            throw new RagException("RETRIEVAL_CORPUS_CHANGED", "检索期间文档权限或语料已更新，请重试。",
                    HttpStatus.CONFLICT, true, Map.of());
        }
    }

    private Map<String, DocumentItem> currentDocuments(CancellationToken cancel) {
        cancel.throwIfCancelled();
        var current = repository.documents().stream().collect(Collectors.toMap(DocumentItem::id, doc -> doc));
        cancel.throwIfCancelled();
        return current;
    }

    private static boolean authorized(DocumentItem doc, Integer version, RetrievalFilters filters, List<String> explicitDocIds) {
        return doc != null && (doc.status() == DocumentStatus.INDEXED || doc.status() == DocumentStatus.ARCHIVED
                && explicitDocIds != null && explicitDocIds.contains(doc.id()))
                && (version != null && version == doc.version())
                && AccessPolicy.permits(AccessPolicy.indexedAccess(doc), filters);
    }

    private static void emitFailure(ChatRequest request, Set<String> delivered, Consumer<ChatEvent> emit, RuntimeException error) {
        if (!delivered.contains("meta")) emit.accept(new ChatEvent.Meta(new RouteDecision(RouteIntent.CONCEPT, false,
                ModelComplexity.BALANCED, "问答流程中断"), request.question(), List.of(), null, null, null, null));
        if (!delivered.contains("retrieval")) emit.accept(new ChatEvent.Retrieval(EvidenceLevel.REFUSED, false,
                0, 0, List.of(), null, null));
        if (!delivered.contains("citations")) emit.accept(new ChatEvent.Citations(List.of()));
        if (!delivered.contains("verification")) {
            var gates = new Verification.Gates(delivered.contains("token") ? GateResult.PASS : GateResult.SKIPPED,
                    GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED);
            emit.accept(new ChatEvent.Verification(DegradeLevel.REFUSED, gates, "问答处理失败。"));
        }
        emit.accept(error instanceof RagException rag ? new ChatEvent.Error(rag.detail().code(), rag.detail().message())
                : new ChatEvent.Error("CHAT_FAILED", CHAT_FAILURE));
    }

    public AskResult ask(AskRequest request, CancellationToken cancel) {
        try (var span = LangfuseTracer.active().startSpan("chat.ask", Map.of(
                "mode", request.mode() == null ? "basic" : request.mode().value(),
                "questionChars", request.question() == null ? 0 : request.question().length()))) {
            try {
                var result = askInternal(request, cancel);
                span.setAttribute("evidenceLevel", result.evidenceLevel().name());
                span.setAttribute("citations", result.citations().size());
                if (result.agentic() != null && result.agentic().terminationReason() != null) {
                    span.setAttribute("terminationReason", result.agentic().terminationReason());
                }
                return result;
            } catch (RuntimeException error) {
                span.recordError(error);
                throw error;
            } finally {
                if (cancel.isCancelled()) span.setAttribute("cancelled", true);
            }
        }
    }

    private AskResult askInternal(AskRequest request, CancellationToken cancel) {
        long start = System.nanoTime();
        ChatMode effectiveMode = validateMode(request.mode(), request.fastMode());
        var filters = AccessPolicy.effectiveFilters(new RetrievalFilters(request.accessRole(), request.department(), request.headingPath()));
        AgenticSummary degradedSummary = null;
        if (effectiveMode == ChatMode.DEEP) {
            var outcome = agentic.execute(request.question(), request.question(), filters, request.docIds(),
                    List.of(), request.bypassCache(), null, "", false, null, cancel);
            if (!outcome.degradedToBasic()) {
                verifySourcesAuthorized(outcome.sources(), filters, request.docIds(), cancel);
                var sum = outcome.summary();
                long pTok = sum.actualPromptTokens() == null ? 0L : sum.actualPromptTokens();
                long cTok = sum.actualCompletionTokens() == null ? 0L : sum.actualCompletionTokens();
                var usage = new TokenUsage(pTok, cTok, sum.actualTokens(), sum.modelCalls(),
                        sum.retrievalsUsed(), sum.retrievalsUsed());
                return new AskResult(request.question(), outcome.answer(), outcome.evidenceLevel(), outcome.route(),
                        false, filters, outcome.citations(), outcome.verification(), outcome.timingsMs(), sum, usage);
            }
            degradedSummary = outcome.summary();
        }
        boolean fast = Boolean.TRUE.equals(request.fastMode());
        var debug = retrieval.retrieve(retrieveRequest(request.question(), request.docIds(), request.topK(), fast,
                request.accessRole(), request.department(), request.headingPath(), request.bypassCache()),
                retrievalOptions(fast, false, false), cancel);
        var timings = new Timings();
        timings.retrieve = elapsed(start);
        var level = verifier.evidenceLevel(debug.finalTop(), properties.evidence());
        var sources = selectSources(debug.finalTop(), level);
        verifySourcesAuthorized(sources, filters, request.docIds(), cancel);
        String raw = "";
        long genPromptTokens = 0L;
        long genCompletionTokens = 0L;
        int genCalls = 0;
        if (level != EvidenceLevel.REFUSED) {
            long generating = System.nanoTime();
            ModelGateway.takeLastResult();
            raw = gateway.complete(generationRequest(debug.rewrittenQuery(), sources, debug.route().intent(), tier(debug.route(), fast),
                    "", 1000, null, false), cancel);
            var last = ModelGateway.takeLastResult();
            if (last != null) {
                genPromptTokens = Math.max(0L, last.promptTokens());
                genCompletionTokens = Math.max(0L, last.completionTokens());
            }
            genCalls = 1;
            timings.generate = elapsed(generating);
        }
        long verifying = System.nanoTime();
        var parsed = CitationParser.parseCitations(raw, sources.size());
        var tableGuard = level != EvidenceLevel.REFUSED
                ? TableEvidenceGuard.apply(request.question(), parsed.sentences(), sources)
                : new TableEvidenceGuard.GuardResult(parsed.sentences(), sources, List.of(), false, false, false);
        var effectiveSources = tableGuard.sources();
        var verified = AnswerVerifier.verifyAnswer(tableGuard.sentences(), effectiveSources, level, GateResult.SKIPPED,
                imageUrls(effectiveSources, cancel),
                parsed.invalidCitation() > 0 || parsed.unsupported() || tableGuard.blockedAny());
        timings.verify = elapsed(verifying);
        String baseAnswer = verified.answer();
        String tableSuffix = level != EvidenceLevel.REFUSED
                ? TableEvidenceGuard.suffixForAnswer(baseAnswer, tableGuard) : "";
        String answer;
        if (!tableSuffix.isEmpty()) {
            answer = TableEvidenceGuard.appendSuffix(baseAnswer, tableSuffix);
        } else {
            answer = baseAnswer.isEmpty() ? Objects.requireNonNullElse(verified.verification().notice(), UNVERIFIED)
                    : baseAnswer;
        }
        var verification = TableEvidenceGuard.adjustVerification(verified.verification(), tableGuard);
        if (degradedSummary != null) {
            String notice = verification.notice() == null || verification.notice().isBlank()
                    ? "深度规划失败，已安全降级为基础检索回答。"
                    : "深度规划失败，已安全降级为基础检索回答。 " + verification.notice();
            var degradeLevel = verification.degradeLevel() == DegradeLevel.NORMAL
                    ? DegradeLevel.PARTIAL_UNVERIFIED : verification.degradeLevel();
            verification = new Verification(degradeLevel, verification.gates(), notice);
        }
        verifySourcesAuthorized(sources, filters, request.docIds(), cancel);
        long prevPrompt = degradedSummary != null && degradedSummary.actualPromptTokens() != null ? degradedSummary.actualPromptTokens() : 0L;
        long prevCompletion = degradedSummary != null && degradedSummary.actualCompletionTokens() != null ? degradedSummary.actualCompletionTokens() : 0L;
        long prevTotal = degradedSummary != null ? degradedSummary.actualTokens() : 0L;
        int prevCalls = degradedSummary != null ? degradedSummary.modelCalls() : 0;
        int embedCalls = Boolean.TRUE.equals(debug.cacheHit()) ? 0 : 1;
        int rerankCalls = !fast && !Boolean.TRUE.equals(debug.cacheHit()) && !debug.finalTop().isEmpty() ? 1 : 0;
        var usage = new TokenUsage(prevPrompt + genPromptTokens, prevCompletion + genCompletionTokens,
                prevTotal + genPromptTokens + genCompletionTokens, prevCalls + genCalls, embedCalls, rerankCalls);
        return new AskResult(request.question(), answer, level, debug.route(), Boolean.TRUE.equals(debug.cacheHit()),
                debug.appliedFilters(), verified.items(), verification, timings.result(start), degradedSummary, usage);
    }

    public EvaluationAnswer evaluationAnswer(String query, List<RetrieveHit> hits, EvalBudget budget) {
        var level = verifier.evidenceLevel(hits, properties.evidence());
        if (level == EvidenceLevel.REFUSED) {
            var refused = AnswerVerifier.verifyAnswer(List.of(), List.of(), level, GateResult.SKIPPED, null);
            return new EvaluationAnswer(level, AnswerVerifier.REFUSAL, 0, refused.verification());
        }
        var sources = selectSources(hits, level);
        String answer = gateway.complete(generationRequest(query, sources, RouteIntent.CONCEPT, Tier.PREMIUM,
                "", 750, budget, false), new CancellationToken());
        var parsed = CitationParser.parseCitations(answer, sources.size());
        var tableGuard = TableEvidenceGuard.apply(query, parsed.sentences(), sources);
        var effectiveSources = tableGuard.sources();
        var result = AnswerVerifier.verifyAnswer(tableGuard.sentences(), effectiveSources, level, GateResult.SKIPPED, null,
                parsed.invalidCitation() > 0 || parsed.unsupported() || tableGuard.blockedAny());
        String tableSuffix = TableEvidenceGuard.suffixForAnswer(result.answer(), tableGuard);
        String finalAnswer = TableEvidenceGuard.appendSuffix(result.answer(), tableSuffix);
        var verification = TableEvidenceGuard.adjustVerification(result.verification(), tableGuard);
        return new EvaluationAnswer(level, finalAnswer, result.items().size(), verification);
    }

    private Map<String, JsonNullable<String>> imageUrls(List<RetrieveHit> sources, CancellationToken cancel) {
        var images = new HashMap<String, JsonNullable<String>>();
        for (var hit : sources) {
            cancel.throwIfCancelled();
            repository.chunk(hit.chunkId()).filter(chunk -> hit.docId().equals(chunk.docId()))
                    .ifPresent(chunk -> images.put(hit.chunkId(), chunk.imageUrl()));
        }
        cancel.throwIfCancelled();
        return images;
    }

    private static RetrieveRequest retrieveRequest(String query, List<String> docIds, Integer topK, boolean fast,
                                                    String role, String department, List<String> heading, Boolean bypass) {
        return new RetrieveRequest(query, docIds, topK, null, null, !fast, null, role, department, heading, bypass);
    }

    private static RetrievalOptions retrievalOptions(boolean fast, boolean allowLlm, boolean online) {
        return new RetrievalOptions(null, false, false, fast, null, false, null, null, false, allowLlm, null, online);
    }

    private static Tier tier(RouteDecision route, boolean fast) {
        return fast ? Tier.FAST : Tier.valueOf(route.complexity().name());
    }

    private static GatewayRequest generationRequest(String query, List<RetrieveHit> sources, RouteIntent intent, Tier tier,
                                                    String history, int maxTokens, EvalBudget budget, boolean online) {
        return new GatewayRequest(tier, List.of(new Message("user", PromptBuilder.buildPrompt(query, sources, intent, history))),
                false, maxTokens, mockAnswer(query, sources), budget, online, null);
    }

    static String mockAnswer(String query, List<RetrieveHit> hits) {
        if (hits.isEmpty()) return "";
        var hit = hits.getFirst();
        if (DemoEvidence.isSeeded(hit)) return DemoEvidence.answer(query, hits);
        if (hit.kind() == ChunkKind.TABLE) {
            var best = hit.snippet().lines().filter(line -> line.startsWith("|")).skip(2)
                    .sorted(Comparator.comparingDouble((String row) -> RerankClient.termCoverage(query, row)).reversed()).findFirst();
            if (best.isPresent()) {
                return Arrays.stream(best.get().split("\\|")).map(String::strip).filter(cell -> !cell.isEmpty())
                        .collect(Collectors.joining("，")) + "[1]。";
            }
        }
        return Arrays.stream(hit.snippet().split("[。！？!?\\n]")).map(String::strip).filter(sentence -> !sentence.isEmpty())
                .limit(2).map(sentence -> sentence.replaceFirst("\\.$", "") + "[1]。").collect(Collectors.joining());
    }

    private static void emitChunked(String text, Consumer<ChatEvent> emit, Runnable verifySources) {
        for (int start = 0; start < text.length(); ) {
            verifySources.run();
            int end = text.offsetByCodePoints(start, Math.min(24, text.codePointCount(start, text.length())));
            emit.accept(new ChatEvent.Token(text.substring(start, end)));
            start = end;
        }
    }

    private static double elapsed(long start) { return (System.nanoTime() - start) / 1_000_000.0; }
    private static final class Timings {
        private double retrieve;
        private double generate;
        private double verify;
        ChatEvent.TimingsMs result(long start) { return new ChatEvent.TimingsMs(retrieve, generate, verify, elapsed(start)); }
    }

    private static final class EventDelivery {
        private final Consumer<ChatEvent> sink;
        private final CancellationToken cancel;
        private final Set<String> delivered = new HashSet<>();
        private boolean failed;
        private boolean doneEmitted;

        private EventDelivery(Consumer<ChatEvent> sink, CancellationToken cancel) {
            this.sink = sink;
            this.cancel = cancel;
        }

        private synchronized void emit(ChatEvent event) {
            if (doneEmitted || failed && !(event instanceof ChatEvent.Done)) return;
            if (event instanceof ChatEvent.Done) doneEmitted = true;
            send(event);
        }

        private synchronized void fail(ChatRequest request, RuntimeException error) {
            if (doneEmitted || failed) return;
            failed = true;
            emitFailure(request, delivered, this::send, error);
        }

        private void send(ChatEvent event) {
            cancel.throwIfCancelled();
            try {
                sink.accept(event);
                delivered.add(event.type());
            } catch (RuntimeException error) {
                cancel.cancel();
                throw error;
            }
        }
    }

    private static final class AnswerStream {
        private final StringBuilder raw = new StringBuilder();
        private final StringBuilder answer = new StringBuilder();
        private final int sources;
        private final boolean buffer;
        private final Consumer<ChatEvent> emit;
        private final Runnable verifySources;
        private int sent;

        private AnswerStream(int sources, boolean buffer, Consumer<ChatEvent> emit, Runnable verifySources) {
            this.sources = sources;
            this.buffer = buffer;
            this.emit = emit;
            this.verifySources = verifySources;
        }

        private synchronized void accept(String delta) {
            raw.append(delta);
            if (buffer) return;
            var sentences = parsed().sentences();
            // The last sentence may still receive a detached citation or complete a decimal.
            for (; sent < sentences.size() - 1; sent++) {
                verifySources.run();
                var rendered = CitationParser.renderSentence(sentences.get(sent));
                answer.append(rendered);
                emit.accept(new ChatEvent.Token(rendered));
            }
        }

        private synchronized CitationParser.Result parsed() {
            return CitationParser.parseCitations(raw.toString(), sources);
        }

        private synchronized String finish(List<CitedSentence> verified) {
            String remaining = verified.subList(Math.min(sent, verified.size()), verified.size()).stream()
                    .map(CitationParser::renderSentence).collect(Collectors.joining());
            answer.append(remaining);
            for (int start = 0; start < remaining.length(); ) {
                verifySources.run();
                int end = remaining.offsetByCodePoints(start, Math.min(24, remaining.codePointCount(start, remaining.length())));
                emit.accept(new ChatEvent.Token(remaining.substring(start, end)));
                start = end;
            }
            return answer.toString();
        }
    }
}
