package com.ragworkbench.generate.agentic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.*;

class AgenticRagOnlineTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    private static final class Harness {
        final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final MockRepository repo = new MockRepository(json);
        final MockDocStore store = new MockDocStore(json);
        final MockCacheService cache = new MockCacheService(meters);
        final MockDistributedLock lock = new MockDistributedLock();
        final RagProperties ragProps;
        final AgenticProperties agenticProps;
        final EmbeddingClient embed;
        final RerankClient rerank;
        final ModelGateway gateway;
        final HybridRetrievalService retrieval;
        final AnswerVerifier verifier;
        final AgenticRagService agentic;
        final ChatService chat;

        Harness(RagMode mode, AgenticProperties agenticProps, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
            this.ragProps = Phase3Fixtures.properties(mode);
            this.agenticProps = agenticProps;
            var mockProps = Phase3Fixtures.properties(RagMode.MOCK);
            RateLimiterService limiter = bucket -> {};
            this.embed = texts -> texts.stream().map(text -> EmbeddingClient.mockEmbedding(text, 128)).toList();
            this.rerank = new RerankClient(mockProps, request -> {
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
            this.verifier = new AnswerVerifier(meters);
            this.agentic = new AgenticRagService(agenticProps, ragProps, repo, retrieval, gateway, verifier);
            this.chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);
        }

        void seedDoc(String docId, String name, int version, String dept, List<String> roles, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "pdf", 1024, "sha-" + docId + "-v" + version, version,
                    DocumentStatus.INDEXED, PipelineType.POLICY_CLAUSE, "pdfbox-native", "policy_clause",
                    2, chunks.size(), 0, null, dept, roles, now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, ChunkKind.TEXT,
                        entry.getValue(), entry.getValue(), null,
                        List.of(new ChunkPosition(1, List.of(10d, 200d, 20d, 60d), List.of(595d, 842d))),
                        List.of("售后政策"), JsonNullable.undefined(), 20, 1, false,
                        new ChunkMeta("pdfbox-native", PipelineType.POLICY_CLAUSE, null, null, null, null, null, null, null, null));
                items.add(chunk);
                float[] vec = embed.embed(List.of(entry.getValue())).getFirst();
                indexed.add(new IndexedChunk(chunk, vec, dept, roles, true));
            }
            repo.insertDocument(doc);
            repo.saveDocument(doc, items, List.of(), Map.of());
            store.upsertChunks(indexed, () -> {});
        }
    }

    @Test
    void basicRequestSemanticsUnchangedAndFastModeConflictRejected() {
        var modelCalls = new AtomicInteger();
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480);
        var h = new Harness(RagMode.LIVE, props, inv -> {
            modelCalls.incrementAndGet();
            return new ModelBackend.Result("促销商品因质量问题支持七天退货[1]。", 40, 20);
        });
        h.seedDoc("doc-return", "售后规则.pdf", 1, "general", List.of("all"),
                Map.of("c-ret", "促销商品拆封后因质量问题支持七天无理由退货。"));

        var session = h.chat.createSession("测试", null);
        // 1. mode omitted + fastMode=false stays BASIC (no agentic plan/draft/sca calls, no stage events)
        var events = new ArrayList<ChatEvent>();
        h.chat.stream(new ChatRequest(session.sessionId(), "促销商品质量问题能退货吗", null, false, false, null, null, null, true, null),
                events::add, new CancellationToken());
        assertThat(events).noneMatch(e -> e instanceof ChatEvent.Stage);
        assertThat(events.stream().filter(e -> e instanceof ChatEvent.Done).count()).isEqualTo(1);
        assertThat(modelCalls.get()).isLessThanOrEqualTo(2); // router (maybe) + single generation

        // 2. deep + fastMode=true conflict rejected clearly
        assertThatThrownBy(() -> h.chat.validateMode(ChatMode.DEEP, true))
                .isInstanceOf(RagException.class)
                .satisfies(e -> assertThat(((RagException) e).detail().code()).isEqualTo("INVALID_REQUEST"));

        // 3. invalid mode rejected at enum deserialization
        assertThatThrownBy(() -> ChatMode.fromValue("ultra-auto"))
                .isInstanceOf(IllegalArgumentException.class);

        // 4. deep disabled by configuration fails explicitly (never pretends deep succeeded)
        var disabledProps = new AgenticProperties(false, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480);
        var disabled = new Harness(RagMode.MOCK, disabledProps, inv -> new ModelBackend.Result("ok", 10, 10));
        assertThatThrownBy(() -> disabled.chat.ask(new AskRequest("测试", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken()))
                .isInstanceOf(RagException.class)
                .satisfies(e -> assertThat(((RagException) e).detail().code()).isEqualTo("DEEP_MODE_DISABLED"));
    }

    @Test
    void firstRoundSufficientSkipsRewriteAndEmitsUniqueTerminalEvent() {
        var h = new Harness(RagMode.MOCK, AgenticProperties.defaults(), inv -> new ModelBackend.Result("", 10, 10));
        h.seedDoc("doc-1", "售后规则.pdf", 1, "general", List.of("all"),
                Map.of("c-1", "促销商品拆封后因质量问题申请退货，退货运费由商家全额承担。"));

        var session = h.chat.createSession("首轮充分", null);
        var events = new ArrayList<ChatEvent>();
        h.chat.stream(new ChatRequest(session.sessionId(), "促销商品质量问题退货运费由谁承担", null, false, false,
                null, null, null, true, ChatMode.DEEP), events::add, new CancellationToken());

        var stageNames = events.stream().filter(ChatEvent.Stage.class::isInstance)
                .map(e -> ((ChatEvent.Stage) e).stage()).toList();
        assertThat(stageNames).contains("plan", "prefetch", "research", "draft", "sca", "answer");
        assertThat(stageNames).doesNotContain("rewrite");
        assertThat(events.stream().filter(ChatEvent.Done.class::isInstance).count()).isEqualTo(1);
        var citations = events.stream().filter(ChatEvent.Citations.class::isInstance)
                .map(e -> ((ChatEvent.Citations) e).items()).findFirst().orElseThrow();
        assertThat(citations).hasSize(1);
        assertThat(citations.getFirst().docId()).isEqualTo("doc-1");
        assertThat(citations.getFirst().docVersion()).isEqualTo(1);
    }

    @Test
    void targetedRewriteFillsOnlyMissingSlotAndDeduplicatesMultiDocEvidence() {
        var rewriteCalls = new AtomicInteger();
        var draftCalls = new AtomicInteger();
        String evFreight = AgenticRagService.canonicalEvidenceId("doc-freight", 1, "c-freight");
        String evCoupon = AgenticRagService.canonicalEvidenceId("doc-coupon", 1, "c-coupon");

        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480);
        var h = new Harness(RagMode.LIVE, props, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"促销商品因质量问题退货运费谁承担","constraints":["促销商品","质量问题"]},
                           {"id":"q2","question":"退货后满减优惠券能否退回","constraints":["优惠券"]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"质量问题退货运费承担方","required":true,"queryHints":["质量问题退货运费承担"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"优惠券退回规则","required":true,"queryHints":["神秘未命中词条XYZ"]}
                         ]}""", 120, 90);
            }
            if (sys.contains("证据核验草稿生成器")) {
                int call = draftCalls.incrementAndGet();
                if (call == 1) {
                    return new ModelBackend.Result("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"质量问题退货运费由商家承担","evidenceIds":["%s"],"directEvidence":true}],
                             "gaps":[{"slotId":"s2","reason":"首轮未检索到优惠券规则","kind":"missing","hint":"满减优惠券退回"}]}"""
                            .formatted(evFreight), 150, 80);
                }
                return new ModelBackend.Result("""
                        {"claims":[
                           {"claimId":"c1","slotId":"s1","conclusion":"质量问题退货运费由商家承担","evidenceIds":["%s"],"directEvidence":true},
                           {"claimId":"c2","slotId":"s2","conclusion":"质量问题全额退货后未使用且未过期的满减优惠券原路退回","evidenceIds":["%s"],"directEvidence":true}
                         ],"gaps":[]}""".formatted(evFreight, evCoupon), 180, 100);
            }
            if (sys.contains("充分性审查器")) {
                if (draftCalls.get() == 1) {
                    return new ModelBackend.Result("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"运费规则已确认","rewriteHint":""},
                              {"slotId":"s2","status":"missing","reason":"缺少优惠券退回条款","rewriteHint":"满减优惠券退回规则"}
                            ]}""", 120, 60);
                }
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"运费规则已确认","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"优惠券退回规则已确认","rewriteHint":""}
                        ]}""", 120, 60);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCalls.incrementAndGet();
                // Verify rewrite prompt ONLY lists missing slot s2, NOT supported slot s1
                String userMsg = inv.messages().getLast().content();
                assertThat(userMsg).contains("s2").doesNotContain("\"slotId\":\"s1\"");
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s2","query":"满减优惠券 原路退回 规则"}]}""", 100, 40);
            }
            return new ModelBackend.Result("促销商品因质量问题退货运费由商家承担[1]。全额退货后未过期满减优惠券原路退回[2]。", 160, 50);
        });

        h.seedDoc("doc-freight", "运费政策.pdf", 1, "general", List.of("all"),
                Map.of("c-freight", "促销商品拆封后因质量问题退货，退货运费由商家承担。"));
        h.seedDoc("doc-noise", "词条索引.pdf", 1, "general", List.of("all"),
                Map.of("c-noise", "神秘未命中词条XYZ 仅用于内部归档编号，不涉及任何优惠券规则。"));
        h.seedDoc("doc-coupon", "优惠券规则.pdf", 1, "general", List.of("all"),
                Map.of("c-coupon", "因质量问题全额退货后，未过期的满减优惠券原路退回账户。"));

        var result = h.chat.ask(new AskRequest("促销商品拆封后因质量问题退货，运费谁承担，优惠券能否退回",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(rewriteCalls.get()).isEqualTo(1);
        assertThat(result.agentic()).isNotNull();
        assertThat(result.agentic().rounds()).isEqualTo(2);
        assertThat(result.agentic().coveredSlots()).isEqualTo(2);
        assertThat(result.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(result.citations()).hasSize(2);
        assertThat(result.citations()).extracting(CitationItem::docId).containsExactlyInAnyOrder("doc-freight", "doc-coupon");
        // Verify stateless ask did NOT create any fake session
        assertThat(h.repo.sessions()).isEmpty();
    }

    @Test
    void forgedEvidenceIdIsRejectedAndRefusedWhenNoRealEvidenceSupportsClaim() {
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480);
        var h = new Harness(RagMode.LIVE, props, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"海外直邮税费规则","constraints":["海外直邮"]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"海外直邮税费","required":true,"queryHints":["海外直邮税费"]}]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"海外直邮免税","evidenceIds":["forged-doc:v99:fake-chunk"],"directEvidence":true}],
                         "gaps":[]}""", 80, 60);
            }
            if (sys.contains("充分性审查器")) {
                // Model falsely self-reports sufficient! Server deterministic gate MUST override it!
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"自称充分","rewriteHint":""}]}""", 60, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s1","query":"海外直邮税费"}]}""", 60, 30);
            }
            return new ModelBackend.Result("不应到达生成", 20, 10);
        });
        h.seedDoc("doc-other", "本地配送.pdf", 1, "general", List.of("all"),
                Map.of("c-local", "同城冷链配送满99元免运费。"));

        var result = h.chat.ask(new AskRequest("海外直邮税费怎么算", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(result.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(result.answer()).isEqualTo(AnswerVerifier.REFUSAL);
        assertThat(result.citations()).isEmpty();
        assertThat(result.agentic().coveredSlots()).isZero();
        assertThat(result.agentic().terminationReason()).isEqualTo("duplicate_queries");
    }

    @Test
    void conflictSlotListsBothEvidencesWithoutRewritingAwayConflict() {
        var rewriteCalls = new AtomicInteger();
        String evA = AgenticRagService.canonicalEvidenceId("doc-a", 1, "c-a");
        String evB = AgenticRagService.canonicalEvidenceId("doc-b", 1, "c-b");

        var h = new Harness(RagMode.LIVE, AgenticProperties.defaults(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"赠品是否需要随退货退回","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"赠品退回规则","required":true,"queryHints":["赠品 退货 退回"]}]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                           {"claimId":"c1","slotId":"s1","conclusion":"旧规则允许保留赠品无需退回","evidenceIds":["%s"],"directEvidence":true},
                           {"claimId":"c2","slotId":"s1","conclusion":"新规则要求赠品必须一并退回否则扣款","evidenceIds":["%s"],"directEvidence":true}
                         ],
                         "gaps":[{"slotId":"s1","reason":"两份规则对赠品退回要求矛盾","kind":"conflict","hint":""}]}"""
                        .formatted(evA, evB), 140, 90);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"conflict","reason":"两份文档存在冲突","rewriteHint":""}]}""", 80, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCalls.incrementAndGet();
                return new ModelBackend.Result("{\"queries\":[]}", 40, 20);
            }
            return new ModelBackend.Result("规则A允许保留赠品无需退回[1]。规则B要求赠品必须一并退回否则扣款[2]。", 120, 45);
        });
        h.seedDoc("doc-a", "2024售后规范.pdf", 1, "general", List.of("all"),
                Map.of("c-a", "促销退货时旧规则允许保留赠品无需退回。"));
        h.seedDoc("doc-b", "2026售后规范.pdf", 1, "general", List.of("all"),
                Map.of("c-b", "促销退货时新规则要求赠品必须一并退回否则扣款。"));

        var result = h.chat.ask(new AskRequest("退货时赠品需要退回吗", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(rewriteCalls.get()).isZero();
        assertThat(result.agentic().conflictSlots()).isEqualTo(1);
        assertThat(result.agentic().terminationReason()).isEqualTo("conflict_detected");
        assertThat(result.citations()).hasSize(2);
        assertThat(result.verification().notice()).contains("冲突");
    }

    @Test
    void malformedPlanRepairsOnceAndDegradesSafelyOnDoubleFailure() {
        // Case A: 1 malformed JSON -> 1 repair succeeds
        var planCallsA = new AtomicInteger();
        var hA = new Harness(RagMode.LIVE, AgenticProperties.defaults(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                if (planCallsA.incrementAndGet() == 1) return new ModelBackend.Result("{not-valid-json", 40, 15);
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修期限","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"保修期限","required":true,"queryHints":["保修期限"]}]}""", 60, 50);
            }
            if (sys.contains("证据核验草稿生成器")) {
                String ev = AgenticRagService.canonicalEvidenceId("doc-w", 1, "c-w");
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"整机保修两年","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(ev), 80, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}""", 50, 30);
            }
            return new ModelBackend.Result("整机保修两年[1]。", 60, 20);
        });
        hA.seedDoc("doc-w", "保修说明.pdf", 1, "general", List.of("all"), Map.of("c-w", "本产品提供整机保修两年服务。"));
        var repaired = hA.chat.ask(new AskRequest("保修期限多久", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());
        assertThat(planCallsA.get()).isEqualTo(2);
        assertThat(repaired.agentic().degradedToBasic()).isFalse();
        assertThat(repaired.citations()).hasSize(1);

        // Case B: 2 malformed JSONs -> safe degrade to basic with explicit degradation notice
        var planCallsB = new AtomicInteger();
        var hB = new Harness(RagMode.LIVE, AgenticProperties.defaults(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                planCallsB.incrementAndGet();
                return new ModelBackend.Result("broken-json", 40, 15);
            }
            return new ModelBackend.Result("本产品提供整机保修两年服务[1]。", 60, 20);
        });
        hB.seedDoc("doc-w", "保修说明.pdf", 1, "general", List.of("all"), Map.of("c-w", "本产品提供整机保修两年服务。"));
        var session = hB.chat.createSession("降级测试", null);
        var events = new ArrayList<ChatEvent>();
        hB.chat.stream(new ChatRequest(session.sessionId(), "保修期限多久", null, false, false, null, null, null, true, ChatMode.DEEP),
                events::add, new CancellationToken());
        assertThat(planCallsB.get()).isEqualTo(2);
        assertThat(events).anyMatch(e -> e instanceof ChatEvent.Stage s && "degraded".equals(s.stage()) && Boolean.TRUE.equals(s.degraded()));
        var verification = events.stream().filter(ChatEvent.Verification.class::isInstance)
                .map(ChatEvent.Verification.class::cast).findFirst().orElseThrow();
        assertThat(verification.notice()).contains("降级");
        assertThat(events.stream().filter(ChatEvent.Done.class::isInstance).count()).isEqualTo(1);
    }

    @Test
    void budgetEnforcesRetrievalAndTokenReservationLimitsAndRespectsCancellation() {
        var tightProps = new AgenticProperties(true, 6, 3, 2, 2, 60_000L, 5000, 3000, 0, 4, 4, 480);
        var cancel = new CancellationToken();
        var budget = new AgenticBudget(tightProps, cancel);

        // Retrieval cap = 2
        assertThat(budget.tryReserveRetrieval()).isTrue();
        assertThat(budget.tryReserveRetrieval()).isTrue();
        assertThat(budget.tryReserveRetrieval()).isFalse();

        // Non-answer token cap = 5000 - 3000 = 2000; answer cap = 5000 (reserved 3000 preserved for final answer!)
        assertThat(budget.tryReserveModel(List.of(new LlmCompletionRequest.Message("user", "abc")), 1500, false)).isTrue();
        assertThat(budget.tryReserveModel(List.of(new LlmCompletionRequest.Message("user", "abc")), 1000, false)).isFalse();
        assertThat(budget.tryReserveModel(List.of(new LlmCompletionRequest.Message("user", "abc")), 2000, true)).isTrue();

        // Cancellation blocks any further reservation and aborts execution
        cancel.cancel();
        assertThat(budget.tryReserveModel(List.of(new LlmCompletionRequest.Message("user", "abc")), 100, true)).isFalse();

        var h = new Harness(RagMode.MOCK, AgenticProperties.defaults(), inv -> new ModelBackend.Result("ok", 10, 10));
        h.seedDoc("doc-1", "说明.pdf", 1, "general", List.of("all"), Map.of("c-1", "测试内容。"));
        assertThatThrownBy(() -> h.chat.ask(new AskRequest("测试内容", false, null, null, null, null, 5, true, ChatMode.DEEP), cancel))
                .isInstanceOf(CancellationException.class);
    }

    @Test
    void midFlightAclRevocationAndVersionUpgradeExcludeStaleEvidenceAndMcpMatchesChatAcl() {
        var holder = new Harness[1];
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480);
        var h = new Harness(RagMode.LIVE, props, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"财务审批额度","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"财务审批额度","required":true,"queryHints":["财务审批额度"]}]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                // Simulate mid-flight ACL revocation & version bump right before Draft commits!
                var old = holder[0].repo.document("doc-fin").orElseThrow();
                var upgraded = new DocumentItem(old.id(), old.name(), old.ext(), old.bytes(), old.sha256(),
                        old.version() + 1, old.status(), old.pipelineType(), old.parser(), old.chunker(),
                        old.pageCount(), old.chunkCount(), old.needsReviewCount(), old.errorMsg(),
                        "finance", List.of("admin"), old.createdAt(), System.currentTimeMillis());
                holder[0].repo.saveDocument(upgraded);
                String oldEv = AgenticRagService.canonicalEvidenceId("doc-fin", 1, "c-fin");
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"审批额度十万元","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(oldEv), 80, 50);
            }
            return new ModelBackend.Result("{\"queries\":[]}", 40, 20);
        });
        holder[0] = h;
        h.seedDoc("doc-fin", "财务制度.pdf", 1, "finance", List.of("finance", "admin"),
                Map.of("c-fin", "财务审批额度上限为十万元。"));

        // Request by role=finance sees doc-fin v1 in prefetch, then v1 is revoked/upgraded mid-flight -> MUST be purged and refused!
        var revokedResult = h.chat.ask(new AskRequest("财务审批额度是多少", false, "finance", "finance",
                null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(revokedResult.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(revokedResult.citations()).isEmpty();

        // Stateless ask (used by MCP ask_knowledge_base) enforces identical ACL as chat:
        // doc-fin is now restricted to admin only, so guest/general MUST NOT leak doc-fin!
        var guestAsk = h.chat.ask(new AskRequest("财务审批额度是多少", false, "guest", "general",
                null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(guestAsk.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(guestAsk.answer()).doesNotContain("十万元");
        assertThat(h.repo.sessions()).isEmpty();
    }
}
