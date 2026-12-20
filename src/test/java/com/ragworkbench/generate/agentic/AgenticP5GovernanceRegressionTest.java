package com.ragworkbench.generate.agentic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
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

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end real-path regressions for:
 * 1. Draft & SCA view-scoped short IDs (E1..En), real-ID restoration, cross-view/invalid/mixed rejection,
 *    and duplicate Draft claim compaction.
 * 2. Genuine length truncation rejection, compact retry with adaptive AgenticBudget limits, reservedAnswerTokens
 *    protection, max 2 attempts, no extra model calls on final-answer truncation fallback, and sanitized diagnostics.
 * 3. FollowUpPolicy + SCA view anti-redundant follow-up governance without harming new facts, conflicts, or clarifications.
 */
class AgenticP5GovernanceRegressionTest {

    private static final class Harness {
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

        Harness(AgenticProperties props, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
            this(RagMode.LIVE, props, backendFn);
        }

        Harness(RagMode mode, AgenticProperties props, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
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
            this.agentic = new AgenticRagService(props, ragProps, repo, retrieval, gateway, verifier);
            this.chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);
        }

        void seedDoc(String docId, String name, ChunkKind kind, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "md", 1024, "sha-" + docId, 1,
                    DocumentStatus.INDEXED, PipelineType.GENERAL_SECTION, "native", "general_section",
                    1, chunks.size(), 0, null, "general", List.of("all"), now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, kind,
                        entry.getValue(), entry.getValue(), null,
                        List.of(new ChunkPosition(1, List.of(10d, 200d, 20d, 60d), List.of(595d, 842d))),
                        List.of("测试文档"), JsonNullable.undefined(), 20, 1, false,
                        new ChunkMeta("native", PipelineType.GENERAL_SECTION, null, null, null, null, null, null, null, null));
                items.add(chunk);
                float[] vec = embed.embed(List.of(entry.getValue())).getFirst();
                indexed.add(new IndexedChunk(chunk, vec, "general", List.of("all"), true));
            }
            repo.insertDocument(doc);
            repo.saveDocument(doc, items, List.of(), Map.of());
            store.upsertChunks(indexed, () -> {});
        }
    }

    private static AgenticProperties traceProps() {
        return new AgenticProperties(true, 4, 3, 2, 12, 60_000L, 32_000, 4_000, 1, 4, 4, 480)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
    }

    private static ModelBackend.Result stop(String text) {
        return new ModelBackend.Result(text, 80, 40, "stop", 0L);
    }

    private static String shortIdForDoc(String userJson, String docId) {
        try {
            JsonNode root = ProviderHttp.read(userJson);
            for (JsonNode ev : root.path("evidence")) {
                if (docId.equals(ev.path("docId").asText())) {
                    return ev.path("evidenceId").asText();
                }
            }
            return null;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void draftAndScaUseViewLocalShortIdsDeduplicateDraftClaimsAndRestoreRealCitations() throws Exception {
        var draftUserCaptured = new AtomicReference<String>("");
        var scaUserCaptured = new AtomicReference<String>("");
        var harness = new Harness(traceProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通订单退货期限","constraints":[]},
                           {"id":"q2","question":"活动订单退货期限","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通订单无理由退货期限","required":true,"queryHints":["普通订单 7天无理由退货"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"618活动商品退货期限","required":true,"queryHints":["618活动商品 15天无理由退货"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                draftUserCaptured.set(user);
                String eA = shortIdForDoc(user, "doc-a");
                String eB = shortIdForDoc(user, "doc-b");
                assertThat(eA).matches("^E[1-9]\\d*$");
                assertThat(eB).matches("^E[1-9]\\d*$");
                // Intentionally emit a duplicate claim on s1 (with trailing punctuation & spacing variation)
                // to verify Draft compaction merges duplicates into 1 claim!
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天无理由退货","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c1_dup","slotId":"s1","conclusion":"普通订单支持 7 天无理由退货。","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"618活动商品支持15天无理由退货","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}
                        """.formatted(eA, eA, eB));
            }
            if (sys.contains("充分性审查器")) {
                scaUserCaptured.set(user);
                String scaEA = shortIdForDoc(user, "doc-a");
                String scaEB = shortIdForDoc(user, "doc-b");
                assertThat(scaEA).matches("^E[1-9]\\d*$");
                assertThat(scaEB).matches("^E[1-9]\\d*$");
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","evidenceIds":["%s"],"rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已核实","evidenceIds":["%s"],"rewriteHint":""}
                        ]}
                        """.formatted(scaEA, scaEB));
            }
            return stop("普通订单支持7天无理由退货[C1]。618活动商品支持15天无理由退货[C2]。");
        });

        harness.seedDoc("doc-a", "normal.md", ChunkKind.TEXT, Map.of("c-normal", "普通订单支持7天无理由退货。"));
        harness.seedDoc("doc-b", "promo.md", ChunkKind.TEXT, Map.of("c-promo", "618活动商品支持15天无理由退货。"));

        var res = harness.chat.ask(new AskRequest("普通订单和618活动商品退货期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        // Draft input uses E1/E2 consistently in both slots.candidateEvidenceIds and evidence[].evidenceId
        JsonNode draftJson = ProviderHttp.read(draftUserCaptured.get());
        for (JsonNode ev : draftJson.path("evidence")) {
            assertThat(ev.path("evidenceId").asText()).matches("^E[1-9]\\d*$");
        }
        for (JsonNode sl : draftJson.path("slots")) {
            for (JsonNode cid : sl.path("candidateEvidenceIds")) {
                assertThat(cid.asText()).matches("^E[1-9]\\d*$");
            }
        }

        // SCA input receives deduplicated claims (2 instead of 3!) and view-local short IDs
        JsonNode scaJson = ProviderHttp.read(scaUserCaptured.get());
        assertThat(scaJson.path("claims")).hasSize(2);
        for (JsonNode c : scaJson.path("claims")) {
            for (JsonNode eid : c.path("evidenceIds")) {
                assertThat(eid.asText()).matches("^E[1-9]\\d*$");
            }
        }
        for (JsonNode ev : scaJson.path("evidence")) {
            assertThat(ev.path("evidenceId").asText()).matches("^E[1-9]\\d*$");
        }

        // Real canonical IDs restored for verification & final citations
        assertThat(res.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(res.citations()).extracting(CitationItem::docId).containsExactlyInAnyOrder("doc-a", "doc-b");
        assertThat(res.agentic().roundTraces().getFirst().verifiedClaims())
                .allSatisfy(vc -> assertThat(vc.validEvidenceIds()).allMatch(id -> id.contains(":v1:")));

        // MOCK mode exercises the exact same short-ID buildMockDraftJson -> real-ID restoration path cleanly
        var mockHarness = new Harness(RagMode.MOCK, traceProps(), inv -> stop("unused"));
        mockHarness.seedDoc("doc-m", "mock_policy.md", ChunkKind.TEXT, Map.of("c-m", "普通订单支持7天无理由退货。"));
        var mockRes = mockHarness.chat.ask(new AskRequest("普通订单支持几天无理由退货？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(mockRes.agentic().degradedToBasic()).isFalse();
        assertThat(mockRes.citations()).extracting(CitationItem::docId).containsExactly("doc-m");
    }

    @Test
    void rejectsCrossViewInvalidAndMixedReferencesInDraftAndSca() {
        // 1. Cross-view full ID rejection: pool has 3 docs, draftViewCap = 2 -> citing the 3rd doc's full ID MUST fail!
        var tightViewProps = new AgenticProperties(true, 4, 2, 2, 12, 60_000L, 32_000, 4_000, 1, 6, 4, 480,
                48, 2, 20, 12, 0, true, 500, 2, 900, 2)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var crossViewHarness = new Harness(tightViewProps, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"商品退货期限","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"商品退货期限","required":true,"queryHints":["商品 退货 期限"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                // Find which of the 3 seeded docs was excluded from the 2-item draft view and cite its REAL full ID!
                String excludedDoc = null;
                for (String candidate : List.of("doc-1", "doc-2", "doc-3")) {
                    if (shortIdForDoc(user, candidate) == null) {
                        excludedDoc = candidate;
                        break;
                    }
                }
                assertThat(excludedDoc).isNotNull();
                String crossViewRealId = AgenticRagService.canonicalEvidenceId(excludedDoc, 1, "c-" + excludedDoc);
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"商品支持7天无理由退货","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(crossViewRealId));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("不应生成");
        });
        crossViewHarness.seedDoc("doc-1", "a.md", ChunkKind.TEXT, Map.of("c-doc-1", "商品退货期限为7天无理由退货规则说明一。"));
        crossViewHarness.seedDoc("doc-2", "b.md", ChunkKind.TEXT, Map.of("c-doc-2", "商品退货期限为7天无理由退货规则说明二。"));
        crossViewHarness.seedDoc("doc-3", "c.md", ChunkKind.TEXT, Map.of("c-doc-3", "商品退货期限为7天无理由退货规则说明三。"));

        var crossRes = crossViewHarness.chat.ask(new AskRequest("商品退货期限是几天？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(crossRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(crossRes.agentic().coveredSlots()).isZero();
        assertThat(crossRes.citations()).isEmpty();

        // 2. Mixed short + full ID in Draft claim -> rejected cleanly (NOT rescued by fallback!)
        String realA = AgenticRagService.canonicalEvidenceId("doc-a", 1, "c-a");
        var mixedDraftHarness = new Harness(traceProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"普通订单退货期限","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"普通订单退货期限","required":true,"queryHints":["普通订单 7天退货"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天退货","evidenceIds":["E1","%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(realA));
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("不应生成");
        });
        mixedDraftHarness.seedDoc("doc-a", "a.md", ChunkKind.TEXT, Map.of("c-a", "普通订单支持7天退货。"));
        var mixedRes = mixedDraftHarness.chat.ask(new AskRequest("普通订单退货期限？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(mixedRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(mixedRes.agentic().coveredSlots()).isZero();

        // 3. Invalid out-of-view short ID in SCA slot evidenceIds -> SCA endorsement rejected!
        var invalidScaRefHarness = new Harness(traceProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"普通订单退货期限","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"普通订单退货期限","required":true,"queryHints":["普通订单 7天退货"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天退货","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","evidenceIds":["E99"],"rewriteHint":""}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("不应生成");
        });
        invalidScaRefHarness.seedDoc("doc-a", "a.md", ChunkKind.TEXT, Map.of("c-a", "普通订单支持7天退货。"));
        var scaInvalidRes = invalidScaRefHarness.chat.ask(new AskRequest("普通订单退货期限？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(scaInvalidRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(scaInvalidRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("sca_invalid_evidence_ref:out_of_view_short_id"));
    }

    @Test
    void rejectsLengthTruncatedOutputsRetriesCompactlyWithinAdaptiveBudgetAndFallsBackSafelyOnFinalAnswerTruncation() {
        // Long chunk so we can verify Draft/SCA compact retry actually compresses the retry payload smaller than attempt 1!
        var longText = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            longText.append("背景说明段落").append(i).append("：常规售后物流与包装管理规范说明文字用于测试压缩长度。");
        }
        longText.append("键盘K87内置电池容量为4000mAh，支持三模连接。");

        var planMaxTokens = new ArrayList<Integer>();
        var draftMaxTokens = new ArrayList<Integer>();
        var draftUserSizes = new ArrayList<Integer>();
        var scaMaxTokens = new ArrayList<Integer>();
        var scaUserSizes = new ArrayList<Integer>();
        var answerCalls = new AtomicInteger();

        var harness = new Harness(traceProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                planMaxTokens.add(inv.maxTokens());
                if (planMaxTokens.size() == 1) {
                    // Even though this JSON IS syntactically parseable, finishReason="length" MUST reject it!
                    return new ModelBackend.Result("""
                            {"needsClarification":false,"subQuestions":[{"id":"q1","question":"键盘K87电池容量"}],
                             "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","queryHints":["键盘K87 电池容量"]}]}
                            """, 90, 1200, "length", 100L);
                }
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87电池容量","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                draftMaxTokens.add(inv.maxTokens());
                draftUserSizes.add(user.length());
                if (draftMaxTokens.size() == 1) {
                    // Parseable JSON but finishReason="length" -> MUST be rejected and retried more compactly!
                    return new ModelBackend.Result("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量4000mAh","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}
                            """, 150, 1200, "length", 180L);
                }
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为4000mAh","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                scaMaxTokens.add(inv.maxTokens());
                scaUserSizes.add(user.length());
                if (scaMaxTokens.size() == 1) {
                    // Parseable JSON but finishReason="max_tokens" -> MUST be rejected and retried more compactly!
                    return new ModelBackend.Result("""
                            {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                            """, 130, 1000, "max_tokens", 120L);
                }
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""}]}
                        """);
            }
            // Final Answer returns finishReason="length" with truncated text -> MUST fall back to verified synthesis with 0 extra calls!
            answerCalls.incrementAndGet();
            return new ModelBackend.Result("键盘K87的电池容量为4000mAh[C1]，且支持三模连接但此处被截断", 160, 900, "length", 0L);
        });
        harness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", longText.toString()));

        var res = harness.chat.ask(new AskRequest("键盘K87电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        // Each stage retried at most once (max 2 attempts) and expanded maxOutputTokens within AgenticBudget
        assertThat(planMaxTokens).containsExactly(1200, 1800);
        assertThat(draftMaxTokens).containsExactly(1200, 1800);
        assertThat(scaMaxTokens).containsExactly(1000, 1600);
        assertThat(draftUserSizes.get(1)).isLessThan(draftUserSizes.get(0));
        assertThat(scaUserSizes.get(1)).isLessThan(scaUserSizes.get(0));

        // Final answer called ONLY ONCE (no extra model calls!), did NOT publish truncated prose, and preserved real citation
        assertThat(answerCalls.get()).isEqualTo(1);
        assertThat(res.answer()).contains("4000mAh").doesNotContain("此处被截断");
        assertThat(res.citations()).hasSize(1);
        assertThat(res.citations().getFirst().docId()).isEqualTo("doc-k");

        // Sanitized diagnostics recorded for every truncated attempt (without leaking raw content)
        var diags = res.agentic().stageCallDiagnostics();
        assertThat(diags).anyMatch(d -> "plan".equals(d.stage()) && d.attempt() == 1 && "OUTPUT_TRUNCATED".equals(d.failureType()));
        assertThat(diags).anyMatch(d -> "draft".equals(d.stage()) && d.attempt() == 1 && "OUTPUT_TRUNCATED".equals(d.failureType()));
        assertThat(diags).anyMatch(d -> "sca".equals(d.stage()) && d.attempt() == 1 && "OUTPUT_TRUNCATED".equals(d.failureType()));
        assertThat(diags).anyMatch(d -> "answer".equals(d.stage()) && d.attempt() == 1
                && "OUTPUT_TRUNCATED".equals(d.failureType()) && "final_answer_truncated_fallback".equals(d.failureDetail()));

        // Tight AgenticBudget: Draft truncation retry must respect maxTotalTokens - reservedAnswerTokens
        // so Final Answer still executes with its reserved budget!
        var tightDraftMaxTokens = new ArrayList<Integer>();
        var tightAnswerCalled = new AtomicInteger();
        var tightProps = new AgenticProperties(true, 4, 2, 2, 12, 60_000L, 6200, 4000, 1, 4, 4, 480)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var tightHarness = new Harness(tightProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87电池容量","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """, 100, 100, "stop", 0L);
            }
            if (sys.contains("草稿生成器")) {
                tightDraftMaxTokens.add(inv.maxTokens());
                if (tightDraftMaxTokens.size() == 1) {
                    return new ModelBackend.Result("{\"claims\":[", 200, 1200, "length", 0L);
                }
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为4000mAh","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""}]}
                        """);
            }
            tightAnswerCalled.incrementAndGet();
            return stop("键盘K87内置电池容量为4000mAh[C1]。");
        });
        tightHarness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", "键盘K87内置电池容量为4000mAh。"));
        var tightRes = tightHarness.chat.ask(new AskRequest("键盘K87电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        // Non-answer cap = 6200 - 4000 = 2200; Plan used 200, Draft attempt 1 used 1400 -> only ~600 remaining (< 1800)
        // so Draft retry never blindly asks for 1800 (either clamped <= 600 or skipped cleanly) while Final Answer succeeds!
        assertThat(tightDraftMaxTokens.getFirst()).isEqualTo(1200);
        if (tightDraftMaxTokens.size() > 1) {
            assertThat(tightDraftMaxTokens.get(1)).isLessThanOrEqualTo(600);
        }
        assertThat(tightAnswerCalled.get()).isEqualTo(1);
        assertThat(tightRes.answer()).contains("4000mAh");
        assertThat(tightRes.citations()).hasSize(1);
    }

    @Test
    void stopsRedundantFollowUpsOnNoSlotProgressWithoutHarmingConflictDiscoveryAndDisambiguation() {
        // Case A: Noise documents enter pool on Rewrite but produce ZERO slot progress -> stops at maxNoProgressRounds=2
        // instead of burning all 4 rounds!
        var rewriteCallsNoise = new AtomicInteger();
        var propsNoise = new AgenticProperties(true, 4, 4, 2, 12, 60_000L, 32_000, 4_000, 1, 1, 1, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var noiseHarness = new Harness(propsNoise, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修年限"},{"id":"q2","question":"海外退税比例"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"海外退税比例","required":true,"queryHints":["海外退税比例"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eW = shortIdForDoc(inv.messages().getLast().content(), "doc-w");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未找到海外退税比例","kind":"missing","hint":"海外退税"}]}
                        """.formatted(eW));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"新增噪声无关","rewriteHint":"退税 比率"}
                        ]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                int c = rewriteCallsNoise.incrementAndGet();
                return stop("{\"queries\":[{\"slotId\":\"s2\",\"query\":\"海外 退税 噪声主题" + c + "\"}]}");
            }
            return stop("整机保修2年[C1]。");
        });
        noiseHarness.seedDoc("doc-w", "w.md", ChunkKind.TEXT, Map.of("c-w", "本产品整机保修年限为2年。"));
        noiseHarness.seedDoc("doc-n1", "n1.md", ChunkKind.TEXT, Map.of("c-n1", "海外 退税 噪声主题1：此文档仅介绍仓储地址。"));
        noiseHarness.seedDoc("doc-n2", "n2.md", ChunkKind.TEXT, Map.of("c-n2", "海外 退税 噪声主题2：此文档仅介绍包装规格。"));
        noiseHarness.seedDoc("doc-n3", "n3.md", ChunkKind.TEXT, Map.of("c-n3", "海外 退税 噪声主题3：此文档仅介绍物流时间。"));

        var noiseRes = noiseHarness.chat.ask(new AskRequest("保修年限和海外退税比例分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        // Stopped early before burning round 4 rewrite!
        assertThat(rewriteCallsNoise.get()).isLessThanOrEqualTo(2);
        assertThat(noiseRes.agentic().rounds()).isLessThanOrEqualTo(3);
        assertThat(noiseRes.agentic().terminationReason())
                .isIn("sca_view_unchanged_no_progress", "no_new_evidence", "no_substantive_progress");
        assertThat(noiseRes.answer()).contains("保修2年").contains("未能找到充分依据");

        // Case B: Round 2 discovers a CONFLICT on s2 (coveredSlots still 1 -> NOT increased!),
        // must recognize conflict transition as progress and allow Round 3 disambiguation to resolve s2!
        var rewriteCallsConflict = new AtomicInteger();
        var propsConflict = new AgenticProperties(true, 4, 4, 2, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 1) // strict maxNoProgressRounds=1!
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var conflictHarness = new Harness(propsConflict, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修年限"},{"id":"q2","question":"退货期限"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"退货期限","required":true,"queryHints":["初始未命中词条AAA"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eW = shortIdForDoc(user, "doc-w");
                String e7 = shortIdForDoc(user, "doc-7");
                String e15 = shortIdForDoc(user, "doc-15");
                String eScope = shortIdForDoc(user, "doc-scope");
                if (eScope != null && e7 != null && e15 != null) {
                    return stop("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true},
                              {"claimId":"c2a","slotId":"s2","conclusion":"普通订单支持7天退货","evidenceIds":["%s","%s"],"directEvidence":true},
                              {"claimId":"c2b","slotId":"s2","conclusion":"VIP订单支持15天退货","evidenceIds":["%s","%s"],"directEvidence":true}
                            ],"gaps":[]}
                            """.formatted(eW, e7, eScope, e15, eScope));
                }
                if (e7 != null && e15 != null) {
                    return stop("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true},
                              {"claimId":"c2a","slotId":"s2","conclusion":"规则A不支持15天退货仅7天","evidenceIds":["%s"],"directEvidence":true},
                              {"claimId":"c2b","slotId":"s2","conclusion":"规则B支持15天退货","evidenceIds":["%s"],"directEvidence":true}
                            ],"gaps":[{"slotId":"s2","reason":"7天与15天冲突","kind":"conflict","hint":"适用范围 VIP"}]}
                            """.formatted(eW, e7, e15));
                }
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未检索到退货期限","kind":"missing","hint":"退货期限 天数"}]}
                        """.formatted(eW));
            }
            if (sys.contains("充分性审查器")) {
                if (shortIdForDoc(user, "doc-scope") != null) {
                    return stop("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                              {"slotId":"s2","status":"supported","reason":"适用范围已消歧","scopeResolved":true,"rewriteHint":""}
                            ]}
                            """);
                }
                if (shortIdForDoc(user, "doc-7") != null && shortIdForDoc(user, "doc-15") != null) {
                    return stop("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                              {"slotId":"s2","status":"conflict","reason":"存在7天与15天冲突","rewriteHint":"退货期限 适用范围 VIP说明"}
                            ]}
                            """);
                }
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"缺退货期限","rewriteHint":"无理由退货 期限 天数"}
                        ]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                int c = rewriteCallsConflict.incrementAndGet();
                if (c == 1) {
                    return stop("{\"queries\":[{\"slotId\":\"s2\",\"query\":\"无理由退货 规则A 规则B 天数\"}]}");
                }
                return stop("{\"queries\":[{\"slotId\":\"s2\",\"query\":\"适用范围 VIP订单 15天 普通订单 7天\"}]}");
            }
            return stop("整机保修2年[C1]。普通订单支持7天退货[C2]。VIP订单支持15天退货[C3]。");
        });
        conflictHarness.seedDoc("doc-w", "w.md", ChunkKind.TEXT, Map.of("c-w", "本产品整机保修年限为2年。"));
        conflictHarness.seedDoc("doc-7", "r7.md", ChunkKind.TEXT, Map.of("c-7", "无理由退货规则A：不支持15天退货，仅支持7天退货。"));
        conflictHarness.seedDoc("doc-15", "r15.md", ChunkKind.TEXT, Map.of("c-15", "无理由退货规则B：支持15天退货。"));
        conflictHarness.seedDoc("doc-scope", "scope.md", ChunkKind.TEXT, Map.of("c-scope", "适用范围说明：普通订单7天退货，VIP订单15天退货。"));

        var conflictRes = conflictHarness.chat.ask(new AskRequest("保修年限和退货期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        // Even with maxNoProgressRounds=1, discovering conflict on s2 in Round 2 is recognized as substantive progress
        // and allows Round 2 rewrite to retrieve doc-scope and resolve s2 in Round 3!
        assertThat(rewriteCallsConflict.get()).isEqualTo(2);
        assertThat(conflictRes.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(conflictRes.agentic().coveredSlots()).isEqualTo(2);
        assertThat(conflictRes.citations()).extracting(CitationItem::docId).contains("doc-w", "doc-7", "doc-15", "doc-scope");
    }

    @Test
    void viewSlotSignatureAndScaViewIdTrackSlotToVisibleEvidenceRelationsNotJustCounts() {
        var props = traceProps();
        var state = new AgenticModels.AgenticState("测试问题", "测试问题",
                new RetrievalFilters("all", "general", null), null, List.of());
        var s1 = new AgenticModels.Slot("s1", "q1", "槽位1", true, List.of("槽位1"));
        s1.status(AgenticModels.SlotStatus.SUPPORTED);
        var s2 = new AgenticModels.Slot("s2", "q2", "槽位2", true, List.of("槽位2"));
        s2.status(AgenticModels.SlotStatus.MISSING);
        state.slots().addAll(List.of(s1, s2));

        String id1 = AgenticRagService.canonicalEvidenceId("doc-1", 1, "c-1");
        String id2 = AgenticRagService.canonicalEvidenceId("doc-2", 1, "c-2");
        var hit1 = new RetrieveHit("c-1", "doc-1", "a.md", 1, ChunkKind.TEXT, "证据一内容", null,
                List.of(), List.of(), new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        var hit2 = new RetrieveHit("c-2", "doc-2", "b.md", 1, ChunkKind.TEXT, "证据二内容", null,
                List.of(), List.of(), new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        var e1 = new AgenticModels.EvidenceEntry(id1, hit1, "证据一内容", 0);
        var e2 = new AgenticModels.EvidenceEntry(id2, hit2, "证据二内容", 0);
        e1.addSlotId("s1");
        s1.addEvidenceId(id1);
        state.evidencePool().put(id1, e1);
        state.evidencePool().put(id2, e2);

        var view0 = List.of(e1, e2);
        String globalSig0 = EvidenceViewSelector.evidenceSignature(view0);
        String slotSig0 = EvidenceViewSelector.viewSlotSignature(view0, state.slots());
        String viewId0 = EvidenceViewSelector.selectScaView(state, props).viewId();

        // Adding a new slot->evidence link within the exact same visible pool changes signature & viewId
        s2.addEvidenceId(id1);
        String slotSig1 = EvidenceViewSelector.viewSlotSignature(view0, state.slots());
        String viewId1 = EvidenceViewSelector.selectScaView(state, props).viewId();
        assertThat(EvidenceViewSelector.evidenceSignature(view0)).isEqualTo(globalSig0);
        assertThat(slotSig1).isNotEqualTo(slotSig0);
        assertThat(viewId1).isNotEqualTo(viewId0);

        // Replacing s2's visible evidence [id1] -> [id2] keeps the exact same per-slot count (1) and global set,
        // yet MUST change both viewSlotSignature and ScaView.viewId!
        s2.removeEvidenceIds(Set.of(id1));
        s2.addEvidenceId(id2);
        String slotSig2 = EvidenceViewSelector.viewSlotSignature(view0, state.slots());
        String viewId2 = EvidenceViewSelector.selectScaView(state, props).viewId();
        assertThat(EvidenceViewSelector.evidenceSignature(view0)).isEqualTo(globalSig0);
        assertThat(slotSig2).isNotEqualTo(slotSig1);
        assertThat(viewId2).isNotEqualTo(viewId1);

        // Unchanged pool and unchanged slot->visible evidence links stay strictly identical (allows early stop)
        assertThat(EvidenceViewSelector.viewSlotSignature(view0, state.slots())).isEqualTo(slotSig2);
        assertThat(EvidenceViewSelector.selectScaView(state, props).viewId()).isEqualTo(viewId2);
    }

    @Test
    void reEvaluatesDraftAndScaWhenRewriteLinksExistingPoolEvidenceToMissingSlotWithoutNewChunks() throws Exception {
        var draftCalls = new AtomicInteger();
        var scaCalls = new AtomicInteger();
        var rewriteCalls = new AtomicInteger();
        var round1DraftUser = new AtomicReference<String>();
        var round2DraftUser = new AtomicReference<String>();

        var props = new AgenticProperties(true, 4, 3, 2, 12, 60_000L, 32_000, 4_000, 1, 2, 1, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(props, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"整机保修年限"},
                           {"id":"q2","question":"加购延期保障收费标准"}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"加购延期保障收费标准","required":true,"queryHints":["档案编码QQQ999 目录"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                int call = draftCalls.incrementAndGet();
                String eW = shortIdForDoc(user, "doc-w");
                String eB = shortIdForDoc(user, "doc-b");
                assertThat(eW).isNotNull();
                assertThat(eB).isNotNull();
                if (call == 1) {
                    round1DraftUser.set(user);
                    // Round 1: doc-b is already in the Draft view, NOT yet linked to s2 -> s2 remains missing!
                    return stop("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"整机免费保修2年","evidenceIds":["%s"],"directEvidence":true}
                            ],
                             "gaps":[{"slotId":"s2","reason":"当前候选证据未关联到延期保障费用","kind":"missing","hint":"延保年费"}]}
                            """.formatted(eW));
                }
                round2DraftUser.set(user);
                // Round 2: doc-b is now newly linked to s2 (same pool, 0 new chunks) -> Draft answers s2!
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"整机免费保修2年","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"加购延期保障（延保）年费收费标准为600元","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}
                        """.formatted(eW, eB));
            }
            if (sys.contains("充分性审查器")) {
                int call = scaCalls.incrementAndGet();
                if (call == 1) {
                    return stop("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                              {"slotId":"s2","status":"missing","reason":"未关联延期保障收费依据","rewriteHint":"延保年费 600元"}
                            ]}
                            """);
                }
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已核实","rewriteHint":""}
                        ]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCalls.incrementAndGet();
                return stop("""
                        {"queries":[{"slotId":"s2","query":"延保年费 600元 续保收费"}]}
                        """);
            }
            return stop("整机免费保修2年[C1]。延保年费为600元[C2]。");
        });

        // doc-w and doc-b are BOTH fetched by s1's prefetch ("保修年限"); doc-z1 and doc-z2 are fetched by s2's prefetch.
        // doc-b has zero lexical overlap with s2.factQuestion ("加购延期保障收费标准"), so Round 1 does NOT link doc-b to s2.
        harness.seedDoc("doc-w", "warranty.md", ChunkKind.TEXT, Map.of("c-w", "保修年限政策：本产品整机免费保修2年。"));
        harness.seedDoc("doc-b", "ext.md", ChunkKind.TEXT, Map.of("c-b", "保修年限附注：延保年费为600元，续保收费按年结算。"));
        harness.seedDoc("doc-z1", "idx1.md", ChunkKind.TEXT, Map.of("c-z1", "档案编码QQQ999 目录一：仅记录内部仓储编号。"));
        harness.seedDoc("doc-z2", "idx2.md", ChunkKind.TEXT, Map.of("c-z2", "档案编码QQQ999 目录二：仅记录内部物流编号。"));

        var res = harness.chat.ask(new AskRequest("保修年限和加购延期保障收费标准分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        // Verify exact counterexample precondition:
        // 1) Round 1 Draft ALREADY had doc-b in the global view, while s2.candidateEvidenceIds did NOT contain doc-b.
        JsonNode r1Draft = ProviderHttp.read(round1DraftUser.get());
        String r1DocBShort = shortIdForDoc(round1DraftUser.get(), "doc-b");
        assertThat(r1DocBShort).isNotNull();
        List<String> r1S2Candidates = new ArrayList<>();
        for (JsonNode sl : r1Draft.path("slots")) {
            if ("s2".equals(sl.path("slotId").asText())) {
                sl.path("candidateEvidenceIds").forEach(n -> r1S2Candidates.add(n.asText()));
            }
        }
        assertThat(r1S2Candidates).doesNotContain(r1DocBShort);

        // 2) Rewrite query retrieved doc-b from the EXISTING pool (newPoolEntries == 0) and added a valid slot link (newMissingSlotLinks > 0)!
        assertThat(rewriteCalls.get()).isEqualTo(1);
        assertThat(res.agentic().attemptedQueries())
                .anyMatch(q -> q.query().contains("延保年费") && q.newPoolEntries() == 0 && q.newMissingSlotLinks() > 0);

        // 3) Round 2 Draft & SCA MUST NOT be skipped despite unchanged global view IDs and researchAdded == 0!
        assertThat(draftCalls.get()).isEqualTo(2);
        assertThat(scaCalls.get()).isEqualTo(2);
        JsonNode r2Draft = ProviderHttp.read(round2DraftUser.get());
        String r2DocBShort = shortIdForDoc(round2DraftUser.get(), "doc-b");
        List<String> r2S2Candidates = new ArrayList<>();
        for (JsonNode sl : r2Draft.path("slots")) {
            if ("s2".equals(sl.path("slotId").asText())) {
                sl.path("candidateEvidenceIds").forEach(n -> r2S2Candidates.add(n.asText()));
            }
        }
        assertThat(r2S2Candidates).contains(r2DocBShort);

        // 4) Both slots verified and answered without missed content
        assertThat(res.agentic().evidenceCount()).isEqualTo(4);
        assertThat(res.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(res.agentic().coveredSlots()).isEqualTo(2);
        assertThat(res.answer()).contains("保修2年").contains("600元");
        assertThat(res.citations()).extracting(CitationItem::docId).containsExactlyInAnyOrder("doc-w", "doc-b");
    }

    @Test
    void earlyStopsUsePublicValidTerminationsAndKeepDetailedCauseInTraceAndDiagnostics() {
        Set<String> validTerminations = Set.of(
                "all_slots_supported",
                "clarification_needed",
                "conflict_detected",
                "no_rewritable_gap",
                "no_new_evidence",
                "no_substantive_progress",
                "duplicate_queries",
                "sca_view_unchanged_no_progress",
                "budget_or_timeout",
                "max_rounds_reached",
                "degraded_to_basic"
        );

        // Case A: Noise chunks keep entering pool & changing SCA view, yet slot progress stays 0 across maxNoProgressRounds=2.
        // Public terminationReason MUST be "no_substantive_progress" (in VALID_TERMINATIONS), while roundTraces retains "no_slot_progress".
        var propsNoSlotProgress = new AgenticProperties(true, 4, 4, 2, 12, 60_000L, 32_000, 4_000, 1, 1, 1, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var rewriteCallsA = new AtomicInteger();
        var harnessA = new Harness(propsNoSlotProgress, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修年限"},{"id":"q2","question":"海外退税比例"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"海外退税比例","required":true,"queryHints":["海外退税比例"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eW = shortIdForDoc(inv.messages().getLast().content(), "doc-w");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未找到海外退税比例","kind":"missing","hint":"海外退税"}]}
                        """.formatted(eW));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"新增文档无退税比例","rewriteHint":"海外退税 比率"}
                        ]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                int c = rewriteCallsA.incrementAndGet();
                return stop("{\"queries\":[{\"slotId\":\"s2\",\"query\":\"海外 退税 噪声说明" + c + "\"}]}");
            }
            return stop("整机保修2年[C1]。");
        });
        harnessA.seedDoc("doc-w", "w.md", ChunkKind.TEXT, Map.of("c-w", "本产品整机保修年限为2年。"));
        harnessA.seedDoc("doc-n1", "n1.md", ChunkKind.TEXT, Map.of("c-n1", "海外 退税 噪声说明1：仅介绍仓库编码。"));
        harnessA.seedDoc("doc-n2", "n2.md", ChunkKind.TEXT, Map.of("c-n2", "海外 退税 噪声说明2：仅介绍包装材料。"));
        harnessA.seedDoc("doc-n3", "n3.md", ChunkKind.TEXT, Map.of("c-n3", "海外 退税 噪声说明3：仅介绍门店营业时间。"));

        var resA = harnessA.chat.ask(new AskRequest("保修年限和海外退税比例分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resA.agentic().terminationReason()).isIn(validTerminations).isEqualTo("no_substantive_progress");
        assertThat(resA.agentic().roundTraces())
                .anyMatch(rt -> "no_slot_progress".equals(rt.rewriteReason()));

        // Case B: Rewrite output is truncated by length until maxNoProgressRounds=2.
        // Public terminationReason MUST be "no_substantive_progress" (in VALID_TERMINATIONS),
        // while roundTraces & stageCallDiagnostics retain exact "rewrite_output_truncated" diagnostics.
        var rewriteCallsB = new AtomicInteger();
        var harnessB = new Harness(propsNoSlotProgress, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修年限"},{"id":"q2","question":"海外退税比例"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"海外退税比例","required":true,"queryHints":["不存在词条XYZ"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eW = shortIdForDoc(inv.messages().getLast().content(), "doc-w");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"整机保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未找到海外退税比例","kind":"missing","hint":"海外退税"}]}
                        """.formatted(eW));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"无证据","rewriteHint":"海外退税"}
                        ]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCallsB.incrementAndGet();
                return new ModelBackend.Result("{\"queries\":[{\"slotId\":\"s2\",\"query\":\"海外退税", 90, 400, "length", 40L);
            }
            return stop("整机保修2年[C1]。");
        });
        harnessB.seedDoc("doc-w", "w.md", ChunkKind.TEXT, Map.of("c-w", "本产品整机保修年限为2年。"));

        var resB = harnessB.chat.ask(new AskRequest("保修年限和海外退税比例分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(rewriteCallsB.get()).isEqualTo(2);
        assertThat(resB.agentic().rounds()).isEqualTo(2);
        assertThat(resB.agentic().terminationReason()).isIn(validTerminations).isEqualTo("no_substantive_progress");
        assertThat(resB.agentic().roundTraces())
                .anyMatch(rt -> rt.rewriteReason() != null && rt.rewriteReason().contains("rewrite_output_truncated"));
        assertThat(resB.agentic().stageCallDiagnostics())
                .anyMatch(d -> "rewrite".equals(d.stage())
                        && "OUTPUT_TRUNCATED".equals(d.failureType())
                        && "rewrite_output_truncated".equals(d.failureDetail()));
    }
}
