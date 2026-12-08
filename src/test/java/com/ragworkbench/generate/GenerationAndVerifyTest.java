package com.ragworkbench.generate;

import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.CitationParser.CitedSentence;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.storage.repo.Repository;
import com.ragworkbench.storage.repo.SessionRecord;
import com.ragworkbench.storage.repo.SessionRecord.SourceDependency;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openapitools.jackson.nullable.JsonNullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GenerationAndVerifyTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AnswerVerifier verifier = new AnswerVerifier(meters);

    @Test
    void promptShowsVersionOnlyWhenPresentAndUsesChildEvidence() {
        var current = hit("a", 2, "正文", "背景", .9, .9);
        var legacy = hit("b", null, "其他", null, .9, .9);
        String prompt = PromptBuilder.buildPrompt("问答", List.of(current, legacy), RouteIntent.FACT_LOOKUP, "历史");
        assertThat(prompt).contains("《Manual.pdf》v2 第 1 页 · text", "[2] 文档：《Manual.pdf》 第 1 页",
                "证据正文：正文\n父节背景（用于理解证据）：背景", "直接给出数值或结论。", "上轮对话摘要：历史")
                .doesNotContain("vnull");
    }

    @Test
    void citationParsingKeepsDecimalsAndLimitsMarkersToUniqueTrailingFour() {
        var parsed = CitationParser.parseCitations("功率[2]为 7.5 kW [1][1][2][3][4][5]。下句。[3]", 4);
        assertThat(parsed.invalidCitation()).isEqualTo(3);
        assertThat(parsed.sentences()).containsExactly(new CitedSentence("功率为 7.5 kW", List.of(1, 2, 3, 4), "。"),
                new CitedSentence("下句", List.of(3), "。"));
        assertThat(parsed.unsupported()).isFalse();
        assertThat(CitationParser.parseCitations("无来源[0]！", 3).unsupported()).isTrue();
        assertThat(CitationParser.parseCitations("A[1][2][3][4][5].", 5).invalidCitation()).isEqualTo(1);
    }

    @Test
    void g1ReadsOnlyFirstAndSelectsTheCorrectThresholds() {
        var evidence = properties(RagMode.MOCK).evidence();
        var strong = hit("a", 2, "正文", null, .99, 1);
        assertThat(verifier.evidenceLevel(List.of(hit("b", 1, "正文", null, .19, 1), strong), evidence)).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(verifier.evidenceLevel(List.of(hit("b", 1, "正文", null, .2, 1)), evidence)).isEqualTo(EvidenceLevel.WEAK);
        assertThat(verifier.evidenceLevel(List.of(hit("b", 1, "正文", null, null, .2)), evidence)).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(verifier.evidenceLevel(List.of(hit("b", 1, "正文", null, null, .4)), evidence)).isEqualTo(EvidenceLevel.NORMAL);
        assertThat(meters.get("rag_g1_decisions_total").tag("level", "refused").counter().count()).isEqualTo(2);
    }

    @Test
    void g2RejectsMissingOrOutOfRangeCitationsAndG3ReadsOnlyChildSnippets() {
        var hit = hit("a", 2, "文字说明，检查进风口和过滤器。", "断开高压主开关后送电测试", .9, 1);
        var none = AnswerVerifier.verifyAnswer(List.of(new CitedSentence("无法证明", List.of(9), "。")),
                List.of(hit), EvidenceLevel.NORMAL, null, null);
        assertThat(none.verification().gates().g2Citation()).isEqualTo(GateResult.FAIL);
        var parentOnly = AnswerVerifier.verifyAnswer(List.of(new CitedSentence("断开高压主开关后送电测试", List.of(1), "。")),
                List.of(hit), EvidenceLevel.NORMAL, null, null);
        assertThat(parentOnly.verification().gates().g3StringMatch()).isEqualTo(GateResult.FAIL);
        assertThat(parentOnly.items().getFirst().docVersion()).isEqualTo(2);
        assertThat(parentOnly.items().getFirst().snippet()).isEqualTo(hit.snippet());
        var good = AnswerVerifier.verifyAnswer(List.of(new CitedSentence("检查进风口和过滤器", List.of(1), "。")),
                List.of(hit), EvidenceLevel.WEAK, null, null);
        assertThat(good.verification().degradeLevel()).isEqualTo(DegradeLevel.WEAK_EVIDENCE);
        assertThat(AnswerVerifier.supportScore("１２３４５６７８９", "X12345678!")).isEqualTo(.5);
        assertThat(AnswerVerifier.supportScore("７.５ＫＷ", "7.5 kW")).isEqualTo(1);
        assertThat(AnswerVerifier.supportScore("𠀀𠀁𠀂", "测试𠀀𠀁𠀂")).isEqualTo(1);
    }

    @Test
    void g4EntailsRefinesAndDropsClaims() {
        var gateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, (call, sink, cancel) -> {
            var content = call.messages().getLast().content();
            String response = content.contains("\"claim\":\"支撑\"") || content.contains("\"claim\":\"修订文本\"")
                    ? "{\"entailed\":true,\"refined\":\"\"}"
                    : content.contains("\"claim\":\"改写\"") ? "{\"entailed\":false,\"refined\":\"修订文本[1]\"}"
                    : "{\"entailed\":false,\"refined\":\"\"}";
            return new ModelBackend.Result(response, 1, 1);
        });
        var claims = List.of(new CitedSentence("支撑", List.of(1), "。"), new CitedSentence("改写", List.of(1), "。"),
                new CitedSentence("删除", List.of(1), "。"), new CitedSentence("无引用", List.of(), "。"));
        var result = ChatService.semanticVerify(claims, List.of(hit("a", 2, "支撑，修订文本", null, .9, 1)),
                gateway, new CancellationToken());
        assertThat(result.sentences()).extracting(CitedSentence::text).containsExactly("支撑", "修订文本");
        assertThat(result.gate()).isEqualTo(GateResult.FAIL);
    }

    @Test
    void resolverHandlesExplicitIdsClearCitationAndPronounUsingOnlyRecentTurns() {
        var evidence = hit("a", 2, "风扇维护", null, .8, .8);
        var citations = AnswerVerifier.verifyAnswer(List.of(new CitedSentence("风扇维护", List.of(1), "。")),
                List.of(evidence), EvidenceLevel.NORMAL, null, null).items();
        var previous = new SessionState("session", List.of(new SessionTurn(SessionRole.USER, "怎么检修风扇", null, 2)),
                "上一次检索", Map.of("VFD", "变频器"), new SessionFilters(List.of("old"), List.of("机械"), null),
                citations, null);
        var gateway = new ModelGateway(properties(RagMode.MOCK), ignored -> {}, meters, null);
        var token = new CancellationToken();
        assertThat(SessionStateResolver.resolveState(previous, request("请谈第 1 条", null, null), gateway, token, null)
                .resolvedQuery()).isEqualTo("请谈第 1 条（引用 Manual.pdf：风扇维护）");
        var rewrite = SessionStateResolver.resolveState(previous, request("那它呢", List.of("new"), null), gateway, token, null);
        assertThat(rewrite.resolvedQuery()).isEqualTo("怎么检修风扇 那它呢");
        assertThat(rewrite.filters()).isEqualTo(new SessionFilters(List.of("new"), List.of("机械"), null));
        var clear = SessionStateResolver.resolveState(previous, request("全部文档", null, null), gateway, token, null);
        assertThat(clear.filters()).isEqualTo(new SessionFilters(null, null, null));
        assertThat(SessionStateResolver.previousSummary(previous)).isEqualTo("怎么检修风扇");
    }

    @Test
    void crossRoleAndDepartmentFollowupsCannotReadPreviousTurnsOrCitationText() {
        var config = properties(RagMode.MOCK);
        var repo = new MockRepository(JSON);
        repo.insertDocument(doc("doc", DocumentStatus.INDEXED, 2, 1, "ops", List.of("manager")));
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest request = call.getArgument(0);
            return result(request.query(), "secret-topic".equals(request.query()) ? List.of(hit("a", 2, "secret answer", null, .9, 1)) : List.of());
        });
        var chat = new ChatService(config, repo, retrieve, new ModelGateway(config, ignored -> {}, meters, null),
                new MockDistributedLock(), verifier);
        String sessionId = chat.createSession(null, null).sessionId();
        var first = new ArrayList<ChatEvent>();
        chat.stream(chatRequest(sessionId, "secret-topic", "manager", "ops"), first::add, new CancellationToken());
        assertThat(first).anyMatch(event -> event instanceof ChatEvent.Citations citations && !citations.items().isEmpty());
        var otherRole = new ArrayList<ChatEvent>();
        chat.stream(chatRequest(sessionId, "第1条", "reader", "ops"), otherRole::add, new CancellationToken());
        assertThat(((ChatEvent.Meta) otherRole.getFirst()).resolvedQuery()).isEqualTo("第1条");
        var otherDept = new ArrayList<ChatEvent>();
        chat.stream(chatRequest(sessionId, "它呢", "reader", "sales"), otherDept::add, new CancellationToken());
        assertThat(((ChatEvent.Meta) otherDept.getFirst()).resolvedQuery()).isEqualTo("它呢");
        assertThat(chat.requireSession(sessionId).scopeTurnCount()).isEqualTo(2);
        assertThat(chat.requireSession(sessionId).state().turns()).extracting(SessionTurn::text)
                .containsExactly("它呢", AnswerVerifier.REFUSAL);
        assertThat(chat.requireSession(sessionId).state().lastCitations()).isEmpty();
    }

    @Test
    void abortDuringStreamingLeavesNoPartialTurn() {
        var config = properties(RagMode.MOCK);
        var repo = new MockRepository(JSON);
        repo.insertDocument(doc("doc", DocumentStatus.INDEXED, 2, 1, "ops", List.of("all")));
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenReturn(result("问题",
                List.of(hit("a", 2, "第一句话足够长可以在后续 token 到达之前输出。第二句还在生成。", null, .9, 1))));
        var chat = new ChatService(config, repo, retrieve, new ModelGateway(config, ignored -> {}, meters, null),
                new MockDistributedLock(), verifier);
        String id = chat.createSession(null, null).sessionId();
        var token = new CancellationToken();
        var events = new ArrayList<ChatEvent>();
        try {
            chat.stream(chatRequest(id, "问题", null, null), event -> {
                events.add(event);
                if (event instanceof ChatEvent.Token) token.cancel();
            }, token);
        } finally {
            Thread.interrupted();
        }
        assertThat(events).extracting(ChatEvent::type).containsExactly("meta", "retrieval", "token");
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
    }

    @Test
    void statelessRefusalUsesZeroLlmCallsAndNoSessionOperations() {
        var config = properties(RagMode.MOCK);
        var repo = mock(Repository.class);
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrievalOptions options = call.getArgument(1);
            assertThat(options.allowLlm()).isFalse();
            return result("未知问题", List.of());
        });
        var gateway = mock(ModelGateway.class);
        var chat = new ChatService(config, repo, retrieve, gateway, new MockDistributedLock(), verifier);
        var refusal = chat.ask(new AskRequest("未知问题", false, "reader", "ops", null, null, null, false), new CancellationToken());
        assertThat(refusal.answer()).isEqualTo(AnswerVerifier.REFUSAL);
        assertThat(refusal.verification().gates().g4Semantic()).isEqualTo(GateResult.SKIPPED);
        verifyNoInteractions(repo, gateway);
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "deleted", "archived", "version", "department", "older-turn"})
    void sameScopeHistoryRejectsRevokedDocument(String change) {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        var first = hit("a", 2, "保密轴承校准值", null, .9, 1);
        var current = new RetrieveHit("b", "current", "Current.pdf", 1, first.kind(), "公开维护规程", null,
                first.positions(), first.headingPath(), first.scores());
        repo.insertDocument(doc("current", DocumentStatus.INDEXED, 1, 1, "ops", List.of("reader")));
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            return result(input.query(), switch (input.query()) {
                case "初始问题" -> List.of(first);
                case "无关的第二个完整问题" -> List.of();
                default -> List.of(current);
            });
        });
        var prompts = new ArrayList<String>();
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            GatewayRequest input = call.getArgument(0);
            prompts.add(input.messages().getLast().content());
            call.<java.util.function.Consumer<String>>getArgument(1).accept(input.mockResponse());
            return input.mockResponse();
        });
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, null).sessionId();
        assertThat(stream(chat, chatRequest(id, "初始问题", "reader", "ops")))
                .anyMatch(event -> event instanceof ChatEvent.Citations cited && cited.items().size() == 1);
        if ("older-turn".equals(change)) {
            stream(chat, chatRequest(id, "无关的第二个完整问题", "reader", "ops"));
            assertThat(chat.requireSession(id).state().lastCitations()).isEmpty();
        }
        switch (change) {
            case "deleted" -> repo.deleteDocument("doc");
            case "archived" -> repo.saveDocument(doc("doc", DocumentStatus.ARCHIVED, 2, 2, "ops", List.of("reader")));
            case "version" -> repo.saveDocument(doc("doc", DocumentStatus.INDEXED, 3, 2, "ops", List.of("reader")));
            case "department" -> repo.saveDocument(doc("doc", DocumentStatus.INDEXED, 2, 2, "sales", List.of("reader")));
            default -> repo.saveDocument(doc("doc", DocumentStatus.INDEXED, 2, 2, "ops", List.of("manager")));
        }
        assertThat(chat.requireSession(id, ChatService.accessScope("reader", "ops")).state().turns()).isEmpty();
        assertThat(chat.requireSession(id, ChatService.accessScope("reader", "ops")).state().lastCitations()).isEmpty();
        prompts.clear();
        var followup = "older-turn".equals(change) ? "它呢" : "第1条是什么意思";
        var events = stream(chat, chatRequest(id, followup, "reader", "ops"));
        assertThat(((ChatEvent.Meta) events.getFirst()).resolvedQuery()).isEqualTo(followup);
        assertThat(prompts).singleElement().asString().contains(followup)
                .doesNotContain("Manual.pdf", "保密轴承校准值", "初始问题");
        assertThat(chat.requireSession(id).state().turns()).extracting(SessionTurn::text)
                .containsExactly(followup, "公开维护规程[1]。");
        verify(gateway, never()).complete(any(GatewayRequest.class), any());
    }

    @Test
    void revocationClearsUncitedPartialAnswerBeforeResolvingFollowup() {
        var repo = indexedRepository();
        String secret = "保密轴承校准值";
        String question = "首次完整提问";
        String followup = "它呢";
        var first = hit("a", 2, secret, null, .9, 1);
        var current = new RetrieveHit("b", "public-doc", "Public.pdf", 1, first.kind(), "公开维护规程", null,
                first.positions(), first.headingPath(), first.scores());
        repo.insertDocument(doc("public-doc", DocumentStatus.INDEXED, 1, 1, "ops", List.of("reader")));
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            return result(input.query(), List.of(question.equals(input.query()) ? first : current));
        });
        var gateway = mock(ModelGateway.class);
        var prompts = new ArrayList<String>();
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            GatewayRequest input = call.getArgument(0);
            prompts.add(input.messages().getLast().content());
            String raw = prompts.size() == 1 ? secret + "。" : input.mockResponse();
            call.<Consumer<String>>getArgument(1).accept(raw);
            return raw;
        });
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, null).sessionId();
        String scope = ChatService.accessScope("reader", "ops");

        var events = stream(chat, chatRequest(id, question, "reader", "ops"));
        assertThat(events).contains(new ChatEvent.Citations(List.of()));
        assertThat(events).filteredOn(ChatEvent.Verification.class::isInstance).singleElement().satisfies(event -> {
            var verification = (ChatEvent.Verification) event;
            assertFailedG2(verification.gates(), verification.degradeLevel());
        });
        assertThat(prompts).singleElement().asString().contains(secret);
        assertThat(chat.requireSession(id).sourceDependencies()).containsExactly(new SourceDependency("doc", 2));
        assertThat(SessionStateResolver.previousSummary(chat.requireSession(id, scope).state())).contains(secret);

        repo.saveDocument(doc("doc", DocumentStatus.INDEXED, 2, 2, "ops", List.of("manager")));
        var cleared = chat.requireSession(id, scope).state();
        assertThat(cleared).isEqualTo(SessionStateResolver.newState(id, null));
        assertThat(SessionStateResolver.previousSummary(cleared)).isEmpty();
        var next = stream(chat, chatRequest(id, followup, "reader", "ops"));
        assertThat(((ChatEvent.Meta) next.getFirst()).resolvedQuery()).isEqualTo(followup);
        assertThat(prompts).hasSize(2);
        assertThat(prompts.getLast()).contains(followup, "公开维护规程").doesNotContain(secret, question, "上轮对话摘要");
        assertThat(chat.requireSession(id).state().turns()).extracting(SessionTurn::text)
                .containsExactly(followup, "公开维护规程[1]。");
        assertThat(chat.requireSession(id).sourceDependencies()).containsExactly(new SourceDependency("public-doc", 1));
        verify(gateway, never()).complete(any(GatewayRequest.class), any());
    }

    @Test
    void revocationClearsEvidenceContextAfterItsTurnLeavesSlidingWindow() {
        var repo = indexedRepository();
        String question = "查找保密的轴承校准值";
        String secret = "保密轴承校准值";
        var gateway = mock(ModelGateway.class);
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            GatewayRequest input = call.getArgument(0);
            call.<Consumer<String>>getArgument(1).accept(input.mockResponse());
            return input.mockResponse();
        });
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            if (!question.equals(input.query())) return result(input.query(), List.of());
            var hits = List.of(hit("a", 2, secret, null, .9, 1));
            var base = result(question, hits);
            return new RetrieveDebugResult(question, question, List.of(), List.of(new TermHit("轴承", secret, "", 1)),
                    base.route(), JsonNullable.of(secret), false, false, hits, hits, List.of(), false,
                    base.appliedFilters(), hits, hits, base.timingsMs());
        });
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, null).sessionId();
        String scope = ChatService.accessScope("reader", "ops");
        assertThat(stream(chat, chatRequest(id, question, "reader", "ops")))
                .anyMatch(event -> event instanceof ChatEvent.Citations cited && cited.items().size() == 1);
        for (int i = 0; i < 6; i++) {
            stream(chat, chatRequest(id, "无关的完整问题 " + i, "reader", "ops"));
        }
        var session = chat.requireSession(id, scope);
        assertThat(session.sourceDependencies()).containsExactly(new SourceDependency("doc", 2));
        var history = session.state();
        assertThat(history.turns()).hasSize(12).allSatisfy(turn -> assertThat(turn.text()).doesNotContain(secret));
        assertThat(history.lastCitations()).isEmpty();
        assertThat(history.entities()).containsEntry("轴承", secret);
        assertThat(history.hydeCache()).isNotNull();

        repo.deleteDocument("doc");
        assertThat(chat.requireSession(id, scope).state()).isEqualTo(SessionStateResolver.newState(id, null));
        var followup = "它呢";
        var next = stream(chat, chatRequest(id, followup, "reader", "ops"));
        assertThat(((ChatEvent.Meta) next.getFirst()).resolvedQuery()).isEqualTo(followup);
        var saved = chat.requireSession(id).state();
        assertThat(saved.entities()).isEmpty();
        assertThat(saved.hydeCache()).isNull();
        assertThat(saved.turns()).extracting(SessionTurn::text).containsExactly(followup, AnswerVerifier.REFUSAL);
        verify(gateway, never()).complete(any(GatewayRequest.class), any());
    }

    @Test
    void legacyUnknownDependenciesClearOnReadAndPersistBeforeRetrieval() {
        var repo = indexedRepository();
        String id = "legacy";
        String scope = ChatService.accessScope("reader", "ops");
        var docIds = List.of("doc");
        String secret = "历史受限正文";
        var turns = List.of(new SessionTurn(SessionRole.USER, "历史问题", null, 1),
                new SessionTurn(SessionRole.ASSISTANT, secret, List.of(), 2));
        var state = new SessionState(id, turns, secret, Map.of("entity", secret), new SessionFilters(docIds, null, null),
                List.of(), new SessionState.HydeCache("历史问题", secret, 2));
        repo.saveSession(new SessionRecord("legacy", 1, 2, state, scope, 2));
        var gateway = mock(ModelGateway.class);
        var retrieve = mock(HybridRetrievalService.class);
        String followup = "它呢";
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            assertThat(input.query()).isEqualTo(followup);
            assertThat(repo.session(id).orElseThrow().state()).isEqualTo(SessionStateResolver.newState(id, docIds));
            throw new IllegalStateException("retrieval failed after history was cleared");
        });
        var chat = chat(repo, retrieve, gateway);
        var cleared = chat.requireSession(id, scope);
        assertThat(cleared.state()).isEqualTo(SessionStateResolver.newState(id, docIds));
        assertThat(cleared.scopeTurnCount()).isZero();
        var events = stream(chat, chatRequest(id, followup, "reader", "ops"));
        assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("CHAT_FAILED"));
        assertThat(chat.requireSession(id)).isEqualTo(cleared);
        verifyNoInteractions(gateway);
    }

    @Test
    void inheritedExplicitDocIdsAllowArchivedHistoryUntilTheScopeIsCleared() {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            GatewayRequest request = call.getArgument(0);
            call.<java.util.function.Consumer<String>>getArgument(1).accept(request.mockResponse());
            return request.mockResponse();
        });
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            return result(input.query(), input.docIds() == null ? List.of()
                    : List.of(hit("a", 2, "限定版本正文", null, .9, 1)));
        });
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, List.of("doc")).sessionId();
        stream(chat, chatRequest(id, "问题", "reader", "ops"));
        repo.saveDocument(doc("doc", DocumentStatus.ARCHIVED, 2, 2, "ops", List.of("reader")));
        var followup = stream(chat, chatRequest(id, "第1条是什么意思", "reader", "ops"));
        assertThat(((ChatEvent.Meta) followup.getFirst()).resolvedQuery()).contains("限定版本正文");
        assertThat(chat.requireSession(id).state().turns()).hasSize(4);
        var session = chat.requireSession(id);
        var state = session.state();
        var populated = new SessionState(id, state.turns(), state.resolvedQuery(), Map.of("entity", "限定版本正文"),
                state.filters(), state.lastCitations(), new SessionState.HydeCache("旧查询", "限定版本正文", 1));
        repo.saveSession(new SessionRecord(session.title(), session.createdAt(), session.updatedAt(), populated,
                session.accessScope(), session.scopeTurnCount(), session.sourceDependencies()));

        var cleared = stream(chat, chatRequest(id, "全部文档 第1条是什么意思", "reader", "ops"));
        assertThat(((ChatEvent.Meta) cleared.getFirst()).resolvedQuery()).isEqualTo("全部文档 第1条是什么意思");
        var saved = chat.requireSession(id).state();
        assertThat(saved.entities()).isEmpty();
        assertThat(saved.hydeCache()).isNull();
        assertThat(saved.lastCitations()).isEmpty();
        assertThat(saved.turns()).hasSize(2);
    }

    @Test
    void historyRevokedDuringRetrievalNeverReachesMetaOrGenerationPrompt() {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        var historical = hit("old", 2, "受限历史", null, .9, 1);
        var current = new RetrieveHit("current", "public-doc", "Public.pdf", 1, historical.kind(), "公开材料", null,
                historical.positions(), historical.headingPath(), historical.scores());
        repo.insertDocument(doc("public-doc", DocumentStatus.INDEXED, 1, 1, "ops", List.of("reader")));
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            call.<java.util.function.Consumer<String>>getArgument(1).accept("受限历史[1]。");
            return "受限历史[1]。";
        });
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest input = call.getArgument(0);
            if (input.query().equals("第一轮")) return result(input.query(), List.of(historical));
            repo.deleteDocument("doc");
            return result(input.query(), List.of(current));
        });
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, null).sessionId();
        stream(chat, chatRequest(id, "第一轮", "reader", "ops"));
        var followup = stream(chat, chatRequest(id, "第1条是什么意思", "reader", "ops"));
        assertThat(((ChatEvent.Meta) followup.getFirst()).resolvedQuery()).isEqualTo("第1条是什么意思");
        assertThat(followup).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
        verify(gateway, times(1)).stream(any(), any(), any());
        assertThat(chat.requireSession(id).state().turns()).hasSize(2);
    }

    @Test
    void scopedDetailAndListExcludeLegacyMixedScopeTurns() {
        var repo = indexedRepository();
        var chat = chat(repo, retrievalWith(List.of()), mock(ModelGateway.class));
        var turns = List.of(new SessionTurn(SessionRole.USER, "foreign", null, 1),
                new SessionTurn(SessionRole.ASSISTANT, "foreign answer", null, 1),
                new SessionTurn(SessionRole.USER, "current", null, 2),
                new SessionTurn(SessionRole.ASSISTANT, "current answer", null, 2));
        String scope = ChatService.accessScope("reader", "ops");
        var state = new SessionState("legacy", turns, "current", Map.of(), new SessionFilters(null, null, null), List.of(), null);
        var dependencies = List.of(new SourceDependency("doc", 2));
        repo.saveSession(new SessionRecord("legacy", 1, 2, state, scope, 2, dependencies));
        var scoped = chat.requireSession("legacy", scope);
        assertThat(scoped.state().turns()).containsExactlyElementsOf(turns.subList(2, 4));
        assertThat(scoped.sourceDependencies()).isEqualTo(dependencies);
        assertThat(chat.listSessions(scope)).singleElement().satisfies(summary -> assertThat(summary.turnCount()).isEqualTo(1));
        assertThat(chat.requireSession("legacy").state().turns()).containsExactlyElementsOf(turns);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aclRevokedDuringGenerationStopsOutput(boolean streaming) {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        var retrieve = retrievalWith(List.of(hit("a", 2, "受限正文", null, .9, 1)));
        var chat = chat(repo, retrieve, gateway);
        Runnable revoke = () -> repo.saveDocument(doc("doc", DocumentStatus.INDEXED, 2, 2, "ops", List.of("manager")));
        if (streaming) {
            when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
                revoke.run();
                call.<java.util.function.Consumer<String>>getArgument(1).accept("受限正文[1]。受限正文[1]。");
                return "受限正文[1]。";
            });
            String id = chat.createSession(null, null).sessionId();
            var events = stream(chat, chatRequest(id, "问题", "reader", "ops"));
            assertThat(events).noneMatch(ChatEvent.Token.class::isInstance);
            assertThat(events).filteredOn(ChatEvent.Citations.class::isInstance).singleElement()
                    .isEqualTo(new ChatEvent.Citations(List.of()));
            assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                    assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
            assertThat(events.getLast()).isInstanceOf(ChatEvent.Done.class);
            assertThat(chat.requireSession(id).state().turns()).isEmpty();
        } else {
            when(gateway.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
                revoke.run();
                return "受限正文[1]。";
            });
            assertThatThrownBy(() -> chat.ask(askRequest(), new CancellationToken()))
                    .isInstanceOfSatisfying(RagException.class, GenerationAndVerifyTest::assertCorpusChanged);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "archived", "version", "role", "department", "missing-version"})
    void staleRetrievalIsRejectedBeforeGenerationAndEvidenceEvents(String change) {
        var repo = indexedRepository();
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            if ("deleted".equals(change)) repo.deleteDocument("doc");
            else repo.saveDocument(doc("doc", "archived".equals(change) ? DocumentStatus.ARCHIVED : DocumentStatus.INDEXED,
                    "version".equals(change) ? 3 : 2, 2, "department".equals(change) ? "sales" : "ops",
                    List.of("role".equals(change) ? "manager" : "reader")));
            return result("问题", List.of(hit("a", "missing-version".equals(change) ? null : 2, "受限正文", null, .9, 1)));
        });
        var gateway = mock(ModelGateway.class);
        var chat = chat(repo, retrieve, gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = stream(chat, chatRequest(id, "问题", "reader", "ops"));
        assertThat(events).filteredOn(ChatEvent.Retrieval.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Retrieval) event).topHits()).isEmpty());
        assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
        assertThatThrownBy(() -> chat.ask(askRequest(), new CancellationToken()))
                .isInstanceOfSatisfying(RagException.class, GenerationAndVerifyTest::assertCorpusChanged);
        verifyNoInteractions(gateway);
    }

    @Test
    void revocationBetweenBufferedTokensStopsRemainingOutput() {
        var repo = indexedRepository();
        String evidence = "受限内容".repeat(20);
        var gateway = mock(ModelGateway.class);
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            String raw = evidence + "[1]。";
            call.<java.util.function.Consumer<String>>getArgument(1).accept(raw);
            return raw;
        });
        var chat = chat(repo, retrievalWith(List.of(hit("a", 2, evidence, null, .9, 1))), gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = new ArrayList<ChatEvent>();
        chat.stream(chatRequest(id, "问题", "reader", "ops"), event -> {
            events.add(event);
            if (event instanceof ChatEvent.Token) repo.deleteDocument("doc");
        }, new CancellationToken());
        assertThat(events).filteredOn(ChatEvent.Token.class::isInstance).hasSize(1);
        assertThat(events).filteredOn(ChatEvent.Citations.class::isInstance).containsExactly(new ChatEvent.Citations(List.of()));
        assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revocationDuringSemanticVerificationPreventsNextClaimOrRefinement(boolean refine) {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        var hits = List.of(hit("a", 2, "受限正文", null, .9, 1));
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            String raw = refine ? "受限正文[1]。" : "受限正文[1]。下一项受限正文[1]。";
            call.<Consumer<String>>getArgument(1).accept(raw);
            return raw;
        });
        when(gateway.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
            repo.deleteDocument("doc");
            return refine ? "{\"entailed\":false,\"refined\":\"修订文本\"}" : "{\"entailed\":true}";
        });
        var chat = chat(repo, premiumRetrieval(hits), gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = stream(chat, new ChatRequest(id, "问题", null, false, true, "reader", "ops", null, null));
        verify(gateway).complete(any(GatewayRequest.class), any());
        assertThat(events).noneMatch(ChatEvent.Token.class::isInstance);
        assertThat(events).filteredOn(ChatEvent.Citations.class::isInstance).containsExactly(new ChatEvent.Citations(List.of()));
        assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
    }

    @Test
    void revocationAfterVerificationPreventsSavingTheTurn() {
        var repo = indexedRepository();
        var config = properties(RagMode.MOCK);
        var gateway = new ModelGateway(config, ignored -> {}, meters, null);
        var chat = chat(repo, retrievalWith(List.of(hit("a", 2, "正文", null, .9, 1))), gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = new ArrayList<ChatEvent>();
        chat.stream(chatRequest(id, "问题", "reader", "ops"), event -> {
            events.add(event);
            if (event instanceof ChatEvent.Verification) repo.deleteDocument("doc");
        }, new CancellationToken());
        assertThat(events).filteredOn(ChatEvent.Error.class::isInstance).singleElement().satisfies(event ->
                assertThat(((ChatEvent.Error) event).code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED"));
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
    }

    @Test
    void semanticVerificationCannotTurnUncitedOriginalAnswerIntoG2Pass() {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        String raw = "结论[1]。未引用。";
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            call.<java.util.function.Consumer<String>>getArgument(1).accept(raw);
            return raw;
        });
        when(gateway.complete(any(GatewayRequest.class), any())).thenReturn("{\"entailed\":true,\"refined\":\"\"}");
        var hits = List.of(hit("a", 2, "结论", null, .9, 1));
        var parsed = CitationParser.parseCitations(raw, hits.size());
        var direct = AnswerVerifier.verifyAnswer(parsed.sentences(), hits, EvidenceLevel.NORMAL, null, null).verification();
        assertFailedG2(direct.gates(), direct.degradeLevel());
        var chat = chat(repo, premiumRetrieval(hits), gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = stream(chat, new ChatRequest(id, "问题", null, false, true, "reader", "ops", null, null));
        assertThat(events).filteredOn(ChatEvent.Verification.class::isInstance).singleElement().satisfies(event -> {
            var value = (ChatEvent.Verification) event;
            assertFailedG2(value.gates(), value.degradeLevel());
            assertThat(value.gates().g4Semantic()).isEqualTo(GateResult.FAIL);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"结论[1][99]。", "结论[1][0]。", "结论[1][1]。", "结论[1][2][3][4][5]。", "结论[1]。结论。", "结论[1]。[2]", "[1]。结论[1]。"})
    void mixedValidAndInvalidCitationsFailG2(String raw) {
        var repo = indexedRepository();
        var gateway = mock(ModelGateway.class);
        var hits = List.of(hit("a", 2, "结论", null, .9, 1), hit("b", 2, "结论", null, .9, 1),
                hit("c", 2, "结论", null, .9, 1), hit("d", 2, "结论", null, .9, 1), hit("e", 2, "结论", null, .9, 1));
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            call.<java.util.function.Consumer<String>>getArgument(1).accept(raw);
            return raw;
        });
        when(gateway.complete(any(GatewayRequest.class), any())).thenReturn(raw);
        var chat = chat(repo, retrievalWith(hits), gateway);
        var parsed = CitationParser.parseCitations(raw, hits.size());
        var direct = AnswerVerifier.verifyAnswer(parsed.sentences(), hits, EvidenceLevel.NORMAL, GateResult.SKIPPED, null,
                parsed.invalidCitation() > 0 || parsed.unsupported()).verification();
        assertFailedG2(direct.gates(), direct.degradeLevel());
        String id = chat.createSession(null, null).sessionId();
        assertThat(stream(chat, chatRequest(id, "问题", "reader", "ops")))
                .filteredOn(ChatEvent.Verification.class::isInstance).singleElement().satisfies(event -> {
                    var value = (ChatEvent.Verification) event;
                    assertFailedG2(value.gates(), value.degradeLevel());
                });
        var ask = chat.ask(askRequest(), new CancellationToken()).verification();
        assertFailedG2(ask.gates(), ask.degradeLevel());
        var evaluation = chat.evaluationAnswer("问题", hits, new EvalBudget(2, 0)).verification();
        assertFailedG2(evaluation.gates(), evaluation.degradeLevel());
    }

    @ParameterizedTest
    @ValueSource(strings = {"100", "99999999999999999999"})
    void oversizedCitationNumberFailsG2(String marker) {
        var parsed = CitationParser.parseCitations("结论[1][" + marker + "]。", 1);
        assertThat(parsed.invalidCitation()).isEqualTo(1);
        assertThat(parsed.sentences()).containsExactly(new CitedSentence("结论", List.of(1), "。"));
        var checked = AnswerVerifier.verifyAnswer(parsed.sentences(), List.of(hit("a", 2, "结论", null, .9, 1)),
                EvidenceLevel.NORMAL, GateResult.SKIPPED, null, parsed.invalidCitation() > 0).verification();
        assertFailedG2(checked.gates(), checked.degradeLevel());
    }

    @Test
    void cancelWhileWaitingSessionLock() throws Exception {
        var repo = indexedRepository();
        var retrieve = retrievalWith(List.of());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            entered.countDown();
            awaitIgnoringInterrupt(release);
            return result("首轮", List.of());
        });
        var chat = chat(repo, retrieve, mock(ModelGateway.class));
        String id = chat.createSession(null, null).sessionId();
        var token = new CancellationToken();
        var waitingEvents = new CopyOnWriteArrayList<ChatEvent>();
        Thread first = Thread.ofVirtual().start(() -> stream(chat, chatRequest(id, "首轮", "reader", "ops")));
        Thread second = Thread.ofVirtual().unstarted(() ->
                chat.stream(chatRequest(id, "下一轮", "reader", "ops"), waitingEvents::add, token));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            second.start();
            awaitWaiting(second);
            token.cancel();
            assertThat(second.join(java.time.Duration.ofSeconds(2))).isTrue();
            assertThat(first.isAlive()).isTrue();
            assertThat(waitingEvents).isEmpty();
            assertThat(chat.requireSession(id).state().turns()).isEmpty();
        } finally {
            release.countDown();
            first.join();
            second.join();
        }
        assertThat(chat.requireSession(id).state().turns()).extracting(SessionTurn::text)
                .containsExactly("首轮", AnswerVerifier.REFUSAL);
    }

    @Test
    void streamTimeoutReleasesSessionWhileProducerStillIgnoresInterruption() throws Exception {
        var repo = indexedRepository();
        var releaseProducer = new CountDownLatch(1);
        var producerExited = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var firstCancel = new AtomicReference<CancellationToken>();
        var lateFailure = new AtomicReference<RuntimeException>();
        var gateway = timedStreamingGateway((call, sink, cancel) -> {
            if (attempts.incrementAndGet() > 1) {
                sink.accept("正文[1]。");
                return new ModelBackend.Result("正文[1]。", 1, 1);
            }
            firstCancel.set(cancel);
            try {
                sink.accept("正文[1]。正文[1]。");
                awaitIgnoringInterrupt(releaseProducer);
                sink.accept("late[1]。late[1]。");
                return new ModelBackend.Result("late", 1, 1);
            } catch (RuntimeException error) {
                lateFailure.set(error);
                throw error;
            } finally {
                producerExited.countDown();
            }
        });
        var chat = chat(repo, retrievalWith(List.of(hit("a", 2, "正文", null, .9, 1))), gateway);
        String id = chat.createSession(null, null).sessionId();
        var parent = new CancellationToken();
        var events = new CopyOnWriteArrayList<ChatEvent>();
        List<ChatEvent> completed;
        try {
            assertTimeoutPreemptively(Duration.ofMillis(1500),
                    () -> chat.stream(chatRequest(id, "首轮问题", "reader", "ops"), events::add, parent));
            assertThat(events).extracting(ChatEvent::type)
                    .containsExactly("meta", "retrieval", "token", "citations", "verification", "error", "done");
            assertThat(((ChatEvent.Error) events.get(5)).code()).isEqualTo("LLM_TIMEOUT");
            assertThat(chat.requireSession(id).state().turns()).isEmpty();
            assertThat(producerExited.getCount()).isEqualTo(1);
            assertThat(firstCancel.get().isCancelled()).isTrue();
            assertThat(parent.isCancelled()).isFalse();
            assertNextTurnSucceeds(chat, id);
            assertThat(producerExited.getCount()).isEqualTo(1);
            completed = List.copyOf(events);
        } finally {
            releaseProducer.countDown();
        }
        assertThat(producerExited.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(lateFailure.get()).isInstanceOf(CancellationException.class);
        assertThat(events).containsExactlyElementsOf(completed);
    }

    @Test
    void streamTimeoutClosesFullChannelAndReleasesSessionWithSlowSink() throws Exception {
        var attempts = new AtomicInteger();
        var enqueued = new AtomicInteger();
        var producerExited = new CountDownLatch(1);
        var producerFailure = new AtomicReference<RuntimeException>();
        var gateway = timedStreamingGateway((call, sink, cancel) -> {
            if (attempts.incrementAndGet() > 1) {
                sink.accept("正文[1]。");
                return new ModelBackend.Result("正文[1]。", 1, 1);
            }
            try {
                for (int i = 0; i < 10_000; i++) {
                    sink.accept("正文[1]。正文[1]。");
                    enqueued.incrementAndGet();
                }
                return new ModelBackend.Result("正文", 1, 1);
            } catch (RuntimeException error) {
                producerFailure.set(error);
                throw error;
            } finally {
                producerExited.countDown();
            }
        });
        var chat = chat(indexedRepository(), retrievalWith(List.of(hit("a", 2, "正文", null, .9, 1))), gateway);
        String id = chat.createSession(null, null).sessionId();
        var events = new CopyOnWriteArrayList<ChatEvent>();

        assertTimeoutPreemptively(Duration.ofMillis(1500), () ->
                chat.stream(chatRequest(id, "首轮问题", "reader", "ops"), event -> {
                    if (event instanceof ChatEvent.Token) {
                        try {
                            Thread.sleep(65);
                        } catch (InterruptedException ignored) {
                            // Model timeout must not rely on interrupting the event consumer.
                        }
                    }
                    events.add(event);
                }, new CancellationToken()));
        assertThat(events).anyMatch(ChatEvent.Token.class::isInstance)
                .anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(ChatEvent.Error.class,
                        error -> assertThat(error.code()).isEqualTo("LLM_TIMEOUT")));
        assertThat(events.getLast()).isInstanceOf(ChatEvent.Done.class);
        var completed = List.copyOf(events);
        assertThat(producerExited.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(producerFailure.get()).isInstanceOf(CancellationException.class);
        assertThat(enqueued.get()).isBetween(32, 100);
        assertThat(events).containsExactlyElementsOf(completed);
        assertThat(chat.requireSession(id).state().turns()).isEmpty();
        assertNextTurnSucceeds(chat, id);
    }

    private ModelGateway timedStreamingGateway(ModelBackend backend) {
        var realGateway = new ModelGateway(properties(RagMode.LIVE), ignored -> {}, meters, backend);
        var gateway = mock(ModelGateway.class);
        when(gateway.stream(any(), any(), any())).thenAnswer(call -> {
            GatewayRequest request = call.getArgument(0);
            return realGateway.stream(new GatewayRequest(request.tier(), request.messages(), request.json(),
                    request.maxTokens(), request.mockResponse(), null, false, 500), call.getArgument(1), call.getArgument(2));
        });
        return gateway;
    }

    private static void assertNextTurnSucceeds(ChatService chat, String id) {
        String followup = "无关的下一轮完整问题";
        List<ChatEvent> next = assertTimeoutPreemptively(Duration.ofMillis(1500),
                () -> stream(chat, chatRequest(id, followup, "reader", "ops")));
        assertThat(next).noneMatch(ChatEvent.Error.class::isInstance);
        assertThat(chat.requireSession(id).state().turns()).extracting(SessionTurn::text)
                .containsExactly(followup, "正文[1]。");
    }

    private MockRepository indexedRepository() {
        var repo = new MockRepository(JSON);
        repo.insertDocument(doc("doc", DocumentStatus.INDEXED, 2, 1, "ops", List.of("reader")));
        return repo;
    }

    private ChatService chat(MockRepository repo, HybridRetrievalService retrieve, ModelGateway gateway) {
        return new ChatService(properties(RagMode.MOCK), repo, retrieve, gateway, new MockDistributedLock(), verifier);
    }

    private static HybridRetrievalService retrievalWith(List<RetrieveHit> hits) {
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenReturn(result("问题", hits));
        return retrieve;
    }

    private static HybridRetrievalService premiumRetrieval(List<RetrieveHit> hits) {
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenReturn(new RetrieveDebugResult(
                "问题", "问题", List.of(), List.of(), new RouteDecision(RouteIntent.CONCEPT, false, ModelComplexity.PREMIUM, "stub"),
                JsonNullable.of(null), false, false, hits, hits, List.of(), false, new RetrievalFilters("reader", "ops", null),
                hits, hits, new RetrieveTimingsMs(0, 0, 0, 0, 0, 0, 0, 0)));
        return retrieve;
    }

    private static List<ChatEvent> stream(ChatService chat, ChatRequest request) {
        var events = new ArrayList<ChatEvent>();
        chat.stream(request, events::add, new CancellationToken());
        return events;
    }

    private static AskRequest askRequest() {
        return new AskRequest("问题", false, "reader", "ops", null, null, null, false);
    }

    private static void assertFailedG2(Verification.Gates gates, DegradeLevel degradeLevel) {
        assertThat(gates.g2Citation()).isEqualTo(GateResult.FAIL);
        assertThat(degradeLevel).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);
    }

    private static void assertCorpusChanged(RagException error) {
        assertThat(error.detail().code()).isEqualTo("RETRIEVAL_CORPUS_CHANGED");
        assertThat(error.status().value()).isEqualTo(409);
        assertThat(error.detail().retryable()).isTrue();
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.getState() != Thread.State.WAITING && thread.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.WAITING);
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        for (;;) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Latch was never released");
                return;
            } catch (InterruptedException ignored) {
                // The test models a backend or sink that keeps running after interruption.
            }
        }
    }

    private static ChatRequest request(String query, List<String> ids, List<String> headings) {
        return new ChatRequest("session", query, ids, null, null, null, null, headings, null);
    }

    private static ChatRequest chatRequest(String id, String query, String role, String department) {
        return new ChatRequest(id, query, null, null, null, role, department, null, null);
    }

    private static RetrieveDebugResult result(String query, List<RetrieveHit> hits) {
        return new RetrieveDebugResult(query, query, List.of(), List.of(),
                new RouteDecision(RouteIntent.CONCEPT, false, ModelComplexity.BALANCED, "stub"), JsonNullable.of(null), false,
                false, hits, hits, List.of(), false, new RetrievalFilters(null, null, null), hits, hits,
                new RetrieveTimingsMs(0, 0, 0, 0, 0, 0, 0, 0));
    }
}
