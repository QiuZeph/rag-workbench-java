package com.ragworkbench.generate.agentic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.generate.CitationParser;
import com.ragworkbench.generate.agentic.AgenticModels.DraftClaim;
import com.ragworkbench.generate.agentic.AgenticModels.Slot;
import com.ragworkbench.generate.agentic.AgenticModels.SlotStatus;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.cache.RateLimiterService;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullable;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class ClaimCitationBinderTest {

    private static Slot slot(String id, String question, boolean required, SlotStatus status) {
        var s = new Slot(id, "q1", question, required, List.of(question));
        s.status(status);
        return s;
    }

    @Test
    void otherSlotSharingEvidenceDoesNotSatisfyOmittedSideOfConflict() {
        var table = ClaimCitationBinder.buildTable(List.of(
                        slot("a", "退货期限", true, SlotStatus.CONFLICT),
                        slot("b", "保修方式", true, SlotStatus.SUPPORTED)),
                List.of(new DraftClaim("a1", "a", "甲规则规定七天", List.of("e1"), true),
                        new DraftClaim("a2", "a", "乙规则规定十五天", List.of("e2"), true),
                        new DraftClaim("b1", "b", "可寄修", List.of("e2"), true)),
                Map.of("e1", 1, "e2", 2), 2);
        var result = ClaimCitationBinder.bindForEmission("甲规则规定七天，可寄修[C1][C3]。", table, 2);
        assertThat(result.usedClaimNumbers()).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(result.sentences().getLast().text()).isEqualTo("乙规则规定十五天");
        assertThat(result.sentences().getLast().indices()).containsExactly(2);
    }

    @Test
    void sharedNumericReferenceCannotProveThatBothRequiredFactsWereAnswered() {
        var table = ClaimCitationBinder.buildTable(List.of(
                        slot("a", "配送方式", true, SlotStatus.SUPPORTED),
                        slot("b", "保修方式", true, SlotStatus.SUPPORTED)),
                List.of(new DraftClaim("a1", "a", "支持自提", List.of("e"), true),
                        new DraftClaim("b1", "b", "可寄修", List.of("e"), true)), Map.of("e", 1), 1);
        var result = ClaimCitationBinder.bindForEmission("支持自提[1]。", table, 1);
        assertThat(result.sentences()).extracting(s -> s.text()).containsExactly("支持自提", "可寄修");
        assertThat(result.sentences()).allMatch(s -> s.indices().equals(List.of(1)));
    }

    @Test
    void neverEmitsAlteredNumbersOrUncitedFabricationEvenWithRealMarkers() {
        var table = ClaimCitationBinder.buildTable(List.of(slot("s", "售价", true, SlotStatus.SUPPORTED)),
                List.of(new DraftClaim("c", "s", "商品售价299元", List.of("e"), true)), Map.of("e", 1), 1);
        for (String output : List.of("商品售价199元[C1]。", "商品售价199元[1]。", "商品售价199元。",
                "商品售价199元。商品售价299元[C1]。", "商品售价199元[C99]。", "商品售价299天[C1]。", "商品售价199元[C1][1]。")) {
            var result = ClaimCitationBinder.bindForEmission(output, table, 1);
            assertThat(result.sentences()).as(output).hasSize(1);
            assertThat(result.sentences().getFirst().text()).as(output).isEqualTo("商品售价299元");
            assertThat(result.sentences().getFirst().indices()).containsExactly(1);
        }
    }

    @Test
    void identicalFactsKeepTheirDistinctSourceIndices() {
        var table = ClaimCitationBinder.buildTable(List.of(slot("s", "保修期", true, SlotStatus.SUPPORTED)),
                List.of(new DraftClaim("a", "s", "整机保修一年", List.of("a"), true),
                        new DraftClaim("b", "s", "整机保修一年", List.of("b"), true)), Map.of("a", 1, "b", 2), 2);
        for (String answer : List.of("整机保修一年[C1]。整机保修一年[C2]。", "整机保修一年[1]。整机保修一年[2]。")) {
            var result = ClaimCitationBinder.bindForEmission(answer, table, 2);
            assertThat(result.sentences()).hasSize(1);
            assertThat(result.sentences().getFirst().indices()).containsExactly(1, 2);
        }
    }

    @Test
    void bindsMultiTagSharedEvidenceAndPreservesMoreThanFourCitationsWithoutTruncation() {
        var s1 = slot("s1", "综合规则与参数", true, SlotStatus.SUPPORTED);
        var c1 = new DraftClaim("c1", "s1", "条款A覆盖前三条依据", List.of("e1", "e2", "e3"), true);
        var c2 = new DraftClaim("c2", "s1", "条款B共享e2并补充e4与e5", List.of("e2", "e4", "e5"), true);
        var idToIndex = new LinkedHashMap<String, Integer>();
        idToIndex.put("e1", 1);
        idToIndex.put("e2", 2);
        idToIndex.put("e3", 3);
        idToIndex.put("e4", 4);
        idToIndex.put("e5", 5);

        var table = ClaimCitationBinder.buildTable(List.of(s1), List.of(c1, c2), idToIndex, 5);
        assertThat(table.size()).isEqualTo(2);

        var res = ClaimCitationBinder.bind("综合结论由条款A和条款B共同支撑[C1][C2]。", table, 5);
        assertThat(res.mode()).isEqualTo(ClaimCitationBinder.Mode.CLAIM_TAGGED);
        assertThat(res.invalidCitation()).isZero();
        assertThat(res.unsupported()).isFalse();
        assertThat(res.hasIssues()).isFalse();
        assertThat(res.sentences()).hasSize(1);
        assertThat(res.sentences().getFirst().indices()).containsExactly(1, 2, 3, 4, 5);
        assertThat(CitationParser.renderSentence(res.sentences().getFirst()))
                .isEqualTo("综合结论由条款A和条款B共同支撑[1][2][3][4][5]。");
    }

    @Test
    void excludesUnmappedOrUnauthorizedEvidenceWhenBuildingClaimTable() {
        var s1 = slot("s1", "已授权槽位", true, SlotStatus.SUPPORTED);
        var s2 = slot("s2", "被撤权槽位", true, SlotStatus.SUPPORTED);
        var c1 = new DraftClaim("c1", "s1", "已授权事实", List.of("ev-ok", "ev-revoked"), true);
        var c2 = new DraftClaim("c2", "s2", "仅依赖已撤权证据的事实", List.of("ev-revoked"), true);

        var table = ClaimCitationBinder.buildTable(List.of(s1, s2), List.of(c1, c2), Map.of("ev-ok", 1), 1);
        assertThat(table.size()).isEqualTo(1);
        assertThat(table.get(1).sourceIndices()).containsExactly(1);
        assertThat(table.requiredGroundedSlotIds()).containsExactly("s1");
    }

    @Test
    void rejectsForgedOutOfBoundsMalformedAndMixedNumericTagsWhilePreservingProseBrackets() {
        var s1 = slot("s1", "VIP退货期限", true, SlotStatus.SUPPORTED);
        var c1 = new DraftClaim("c1", "s1", "[VIP]会员支持15天无理由退货", List.of("e1"), true);
        var table = ClaimCitationBinder.buildTable(List.of(s1), List.of(c1), Map.of("e1", 1, "e2", 2), 2);

        // Mixed [C1][2] + forged [C99] + malformed [C-1] + prose bracket [VIP]
        var res = ClaimCitationBinder.bind("[VIP]会员支持15天无理由退货[C1][2][C99][C-1]。", table, 2);
        assertThat(res.mode()).isEqualTo(ClaimCitationBinder.Mode.CLAIM_TAGGED);
        assertThat(res.invalidCitation()).isEqualTo(3);
        assertThat(res.hasIssues()).isTrue();
        assertThat(res.sentences()).hasSize(1);
        assertThat(res.sentences().getFirst().text()).isEqualTo("[VIP]会员支持15天无理由退货");
        assertThat(res.sentences().getFirst().indices()).containsExactly(1);
    }

    @Test
    void deduplicatesIdenticalSentencesAndSupportsPureNumericCompatibility() {
        var s1 = slot("s1", "普通订单退货", true, SlotStatus.SUPPORTED);
        var c1 = new DraftClaim("c1", "s1", "普通订单支持7天无理由退货", List.of("e1"), true);
        var table = ClaimCitationBinder.buildTable(List.of(s1), List.of(c1), Map.of("e1", 1), 1);

        var taggedDup = ClaimCitationBinder.bind("普通订单支持7天无理由退货[C1]。普通订单支持7天无理由退货[C1]。", table, 1);
        assertThat(taggedDup.sentences()).hasSize(1);
        assertThat(taggedDup.sentences().getFirst().indices()).containsExactly(1);

        var numericCompat = ClaimCitationBinder.bind("普通订单支持7天无理由退货[1]。普通订单支持7天无理由退货[1]。", table, 1);
        assertThat(numericCompat.mode()).isEqualTo(ClaimCitationBinder.Mode.NUMERIC_COMPAT);
        assertThat(numericCompat.invalidCitation()).isZero();
        assertThat(numericCompat.unsupported()).isFalse();
        assertThat(numericCompat.sentences()).hasSize(1);
        assertThat(numericCompat.sentences().getFirst().indices()).containsExactly(1);
    }

    @Test
    void supplementsMissingRequiredSlotWithoutAttachingUnrelatedCitationToOriginalSentence() {
        var sKb = slot("s1", "机械键盘A价格", true, SlotStatus.SUPPORTED);
        var sMouse = slot("s2", "无线鼠标B价格", true, SlotStatus.SUPPORTED);
        var cKb = new DraftClaim("c1", "s1", "机械键盘A售价299元", List.of("ev-kb"), true);
        var cMouse = new DraftClaim("c2", "s2", "无线鼠标B售价199元", List.of("ev-mouse"), true);
        var table = ClaimCitationBinder.buildTable(
                List.of(sKb, sMouse), List.of(cKb, cMouse),
                Map.of("ev-kb", 1, "ev-mouse", 2), 2);

        // Model compares two products but only tags keyboard [C1], omitting mouse [C2].
        var res = ClaimCitationBinder.bind("机械键盘A售价299元，比无线鼠标B更贵[C1]。", table, 2);
        assertThat(res.missingRequiredSlotIds()).containsExactly("s2");
        assertThat(res.supplementedSlotIds()).containsExactly("s2");
        assertThat(res.missingRequiredSupport()).isFalse();
        assertThat(res.sentences()).hasSize(2);
        // Original sentence keeps ONLY [1]; unrelated [2] is NOT attached to it.
        assertThat(res.sentences().get(0).text()).isEqualTo("机械键盘A售价299元，比无线鼠标B更贵");
        assertThat(res.sentences().get(0).indices()).containsExactly(1);
        // Missing required slot is deterministically supplemented with its real verified source [2].
        assertThat(res.sentences().get(1).text()).isEqualTo("无线鼠标B售价199元");
        assertThat(res.sentences().get(1).indices()).containsExactly(2);
    }

    @Test
    void degradesSafelyWhenMissingRequiredSlotCannotBeSupplementedDueToTextCollision() {
        var s1 = slot("s1", "槽位1", true, SlotStatus.SUPPORTED);
        var s2 = slot("s2", "槽位2", true, SlotStatus.SUPPORTED);
        var c1 = new DraftClaim("c1", "s1", "商品A售价299元", List.of("e1"), true);
        var c2 = new DraftClaim("c2", "s2", "商品B支持7天退货", List.of("e2"), true);
        var table = ClaimCitationBinder.buildTable(List.of(s1, s2), List.of(c1, c2), Map.of("e1", 1, "e2", 2), 2);

        // Model wrote c2's exact text but mis-tagged it with [C1], so deterministic supplement collides on text.
        var res = ClaimCitationBinder.bind("商品B支持7天退货[C1]。", table, 2);
        assertThat(res.missingRequiredSlotIds()).containsExactly("s2");
        assertThat(res.supplementedSlotIds()).isEmpty();
        assertThat(res.missingRequiredSupport()).isTrue();
        assertThat(res.hasIssues()).isTrue();
        // Still never attaches [2] blindly onto the mis-tagged sentence.
        assertThat(res.sentences()).hasSize(1);
        assertThat(res.sentences().getFirst().indices()).containsExactly(1);
    }

    @Test
    void supplementsOmittedSideOfConflictSlotInTaggedMode() {
        var s1 = slot("s1", "退货期限", true, SlotStatus.CONFLICT);
        var c1 = new DraftClaim("c1", "s1", "规则A规定仅支持7天无理由退货", List.of("e1"), true);
        var c2 = new DraftClaim("c2", "s1", "规则B规定支持15天无理由退货", List.of("e2"), true);
        var table = ClaimCitationBinder.buildTable(List.of(s1), List.of(c1, c2), Map.of("e1", 1, "e2", 2), 2);

        var res = ClaimCitationBinder.bind("规则A规定仅支持7天无理由退货[C1]。", table, 2);
        assertThat(res.supplementedSlotIds()).containsExactly("s1");
        assertThat(res.sentences()).hasSize(2);
        assertThat(res.sentences().get(0).indices()).containsExactly(1);
        assertThat(res.sentences().get(1).text()).isEqualTo("规则B规定支持15天无理由退货");
        assertThat(res.sentences().get(1).indices()).containsExactly(2);
    }

    @Test
    void endToEndFinalAnswerUsesClaimTagsSupplementsPolicySlotAndEmitsNumericCitations() {
        var answerPromptRef = new AtomicReference<String>("");
        String evProduct = AgenticRagService.canonicalEvidenceId("doc-prod", 1, "c-prod");
        String evPolicy = AgenticRagService.canonicalEvidenceId("doc-policy", 1, "c-policy");

        var harness = new MiniHarness(RagMode.LIVE, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"耳机X价格是多少","constraints":[]},
                           {"id":"q2","question":"拆封耳机退货政策是什么","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"耳机X售价","required":true,"queryHints":["耳机X 售价"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"拆封耳机退货政策","required":true,"queryHints":["拆封 耳机 退货政策"]}
                         ]}""", 100, 80);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"耳机X售价399元","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"拆封耳机非质量问题不支持7天无理由退货","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(evProduct, evPolicy), 120, 80);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已支持","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已支持","rewriteHint":""}
                        ]}""", 80, 50);
            }
            answerPromptRef.set(inv.messages().getLast().content());
            // Simulate LLM only tagging product [C1] and forgetting policy [C2].
            return new ModelBackend.Result("耳机X售价399元[C1]。", 120, 30);
        });

        harness.seedDoc("doc-prod", "耳机参数表.pdf", Map.of("c-prod", "耳机X售价399元，支持蓝牙5.3。"));
        harness.seedDoc("doc-policy", "售后政策.pdf", Map.of("c-policy", "拆封耳机非质量问题不支持7天无理由退货。"));

        var res = harness.chat.ask(new AskRequest("耳机X多少钱，拆封后非质量问题能7天无理由退货吗？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        // Prompt includes local [C1]/[C2] tags.
        assertThat(res.agentic().roundTraces().getLast().verifiedClaims())
                .hasSize(2).allMatch(c -> Boolean.TRUE.equals(c.boundInAnswer()));
        assertThat(answerPromptRef.get()).contains("[C1]").contains("[C2]");
        // External answer uses pure numeric citations [1]/[2], never leaking [C1]/[C2].
        assertThat(res.answer()).contains("[1]").contains("[2]").doesNotContain("[C1]").doesNotContain("[C2]");
        assertThat(res.answer()).contains("耳机X售价399元[1]").contains("拆封耳机非质量问题不支持7天无理由退货[2]");
        assertThat(res.citations()).extracting(CitationItem::docId).containsExactlyInAnyOrder("doc-prod", "doc-policy");
    }

    @Test
    void mockModeFallbackContinuesToEmitValidNumericCitations() {
        var harness = new MiniHarness(RagMode.MOCK, inv -> new ModelBackend.Result("", 10, 10));
        harness.seedDoc("doc-ret", "售后规则.pdf", Map.of("c-ret", "普通订单支持7天无理由退货。"));

        var res = harness.chat.ask(new AskRequest("普通订单无理由退货期限是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.answer()).contains("[1]").doesNotContain("[C1]");
        assertThat(res.citations()).hasSize(1);
        assertThat(res.citations().getFirst().docId()).isEqualTo("doc-ret");
    }

    private static final class MiniHarness {
        final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final MockRepository repo = new MockRepository(json);
        final MockDocStore store = new MockDocStore(json);
        final MockCacheService cache = new MockCacheService(meters);
        final MockDistributedLock lock = new MockDistributedLock();
        final RagProperties ragProps;
        final EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
        final RerankClient rerank;
        final ModelGateway gateway;
        final HybridRetrievalService retrieval;
        final AnswerVerifier verifier = new AnswerVerifier(meters);
        final AgenticRagService agentic;
        final ChatService chat;

        MiniHarness(RagMode mode, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
            this.ragProps = Phase3Fixtures.properties(mode);
            var mockProps = Phase3Fixtures.properties(RagMode.MOCK);
            RateLimiterService limiter = bucket -> {};
            this.rerank = new RerankClient(mockProps, req -> {
                throw new AssertionError("No live HTTP in offline tests");
            }, meters);
            ModelBackend backend = (invocation, onDelta, cancel) -> {
                cancel.throwIfCancelled();
                var result = backendFn.apply(invocation);
                if (onDelta != null && result != null && result.text() != null) {
                    onDelta.accept(result.text());
                }
                return result;
            };
            this.gateway = new ModelGateway(ragProps, limiter, meters, backend);
            this.retrieval = new HybridRetrievalService(repo, store, cache, embed, rerank, gateway, ragProps, json, meters);
            var agenticProps = new AgenticProperties(true, 3, 2, 2, 8, 60_000L, 32_000, 4_000, 1, 4, 4, 480)
                    .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
            this.agentic = new AgenticRagService(agenticProps, ragProps, repo, retrieval, gateway, verifier);
            this.chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);
        }

        void seedDoc(String docId, String name, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "pdf", 1024, "sha-" + docId, 1,
                    DocumentStatus.INDEXED, PipelineType.POLICY_CLAUSE, "native", "policy_clause",
                    1, chunks.size(), 0, null, "general", List.of("all"), now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, ChunkKind.TEXT,
                        entry.getValue(), entry.getValue(), null,
                        List.of(new ChunkPosition(1, List.of(10d, 200d, 20d, 60d), List.of(595d, 842d))),
                        List.of("测试"), JsonNullable.undefined(), 20, 1, false,
                        new ChunkMeta("native", PipelineType.POLICY_CLAUSE, null, null, null, null, null, null, null, null));
                items.add(chunk);
                float[] vec = embed.embed(List.of(entry.getValue())).getFirst();
                indexed.add(new IndexedChunk(chunk, vec, "general", List.of("all"), true));
            }
            repo.insertDocument(doc);
            repo.saveDocument(doc, items, List.of(), Map.of());
            store.upsertChunks(indexed, () -> {});
        }
    }
}
