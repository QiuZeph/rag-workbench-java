package com.ragworkbench.generate;

import com.ragworkbench.contract.*;
import com.ragworkbench.generate.CitationParser.CitedSentence;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.storage.repo.Repository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.*;
import static org.assertj.core.api.Assertions.*;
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
        assertThat(chat.requireSession(sessionId).state().lastCitations()).isEmpty();
    }

    @Test
    void abortDuringStreamingLeavesNoPartialTurn() {
        var config = properties(RagMode.MOCK);
        var repo = new MockRepository(JSON);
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
