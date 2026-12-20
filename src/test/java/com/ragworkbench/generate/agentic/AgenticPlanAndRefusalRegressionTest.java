package com.ragworkbench.generate.agentic;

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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class AgenticPlanAndRefusalRegressionTest {

    private static final class Harness {
        final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final MockRepository repo = new MockRepository(json);
        final MockDocStore store = new MockDocStore(json);
        final MockCacheService cache = new MockCacheService(meters);
        final MockDistributedLock lock = new MockDistributedLock();
        final RagProperties ragProps = Phase3Fixtures.properties(RagMode.LIVE);
        final EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
        final RerankClient rerank;
        final ModelGateway gateway;
        final HybridRetrievalService retrieval;
        final AnswerVerifier verifier = new AnswerVerifier(meters);
        final AgenticRagService agentic;
        final ChatService chat;

        Harness(AgenticProperties props, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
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

    private static AgenticProperties defaultProps() {
        return new AgenticProperties(true, 3, 2, 2, 8, 60_000L, 32_000, 4_000, 1, 4, 4, 480);
    }

    @Test
    void normalizesWrappedSnakeCaseAndMismatchedPlanWithoutDegrading() {
        var harness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                // Wrapped prose + snake_case keys + mismatched sub_question_id + >maxSubQuestions slots (4 > 3)
                return new ModelBackend.Result("""
                        以下是规划结果：
                        ```json
                        {
                          "needs_clarification": false,
                          "sub_questions": [
                            {"id": "q1", "question": "普通订单退货期限是多少？"},
                            {"id": "q2", "question": "活动订单退货期限是多少？"}
                          ],
                          "slots": [
                            {"slot_id": "s1", "sub_question_id": "bad-ref", "fact_question": "普通订单无理由退货期限", "query_hints": ["普通订单 7 天无理由退货"]},
                            {"slot_id": "s2", "fact_question": "活动订单无理由退货期限", "query_hints": ["618 活动商品 15 天无理由退货"]},
                            {"slot_id": "s3", "sub_question_id": "q2", "fact_question": "规则适用范围说明", "query_hints": ["退货规则 适用范围"]},
                            {"slot_id": "s4", "sub_question_id": "q2", "fact_question": "超出上限的第四槽位", "query_hints": ["冗余"]}
                          ]
                        }
                        ```
                        """, 120, 80);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天无理由退货","evidenceIds":["doc-a:v1:c-normal"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"618活动商品支持15天无理由退货","evidenceIds":["doc-b:v1:c-promo"],"directEvidence":true},
                          {"claimId":"c3","slotId":"s3","conclusion":"普通订单与618活动商品按订单类型分别适用不同规则","evidenceIds":["doc-b:v1:c-promo"],"directEvidence":true}
                        ],"gaps":[]}
                        """, 150, 90);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已支持","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已支持","rewriteHint":""},
                          {"slotId":"s3","status":"supported","reason":"已支持","rewriteHint":""}
                        ]}
                        """, 100, 60);
            }
            return new ModelBackend.Result("普通订单支持7天无理由退货[1]，618活动商品支持15天无理由退货[2]。", 200, 50);
        });
        harness.seedDoc("doc-a", "after_sales.md", ChunkKind.TEXT, Map.of("c-normal", "普通订单支持7天无理由退货。"));
        harness.seedDoc("doc-b", "promo_618.md", ChunkKind.TEXT, Map.of("c-promo", "618活动商品支持15天无理由退货，普通订单与618活动商品按订单类型分别适用不同规则。"));

        var res = harness.chat.ask(new AskRequest("普通订单和618活动订单退货期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.agentic()).isNotNull();
        assertThat(res.agentic().degradedToBasic()).isFalse();
        assertThat(res.agentic().totalSlots()).isEqualTo(3);
        assertThat(res.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(res.agentic().actualPromptTokens()).isGreaterThan(0L);
        assertThat(res.agentic().actualCompletionTokens()).isGreaterThan(0L);
        assertThat(res.usage()).isNotNull();
        assertThat(res.usage().promptTokens()).isEqualTo(res.agentic().actualPromptTokens());
        assertThat(res.usage().completionTokens()).isEqualTo(res.agentic().actualCompletionTokens());
    }

    @Test
    void retriesPlanWithSpecificErrorHintAndRecordsDegradeDiagnosticsWhenBothFail() {
        var planAttempts = new AtomicInteger();
        var secondPrompt = new AtomicReference<String>("");
        var harness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                int attempt = planAttempts.incrementAndGet();
                if (attempt == 2) {
                    secondPrompt.set(sys);
                }
                return new ModelBackend.Result("{ truncated json", 80, 40);
            }
            return new ModelBackend.Result("基础模式回答：普通订单7天[1]。", 100, 30);
        });
        harness.seedDoc("doc-a", "after_sales.md", ChunkKind.TEXT, Map.of("c-normal", "普通订单支持7天无理由退货。"));

        var res = harness.chat.ask(new AskRequest("普通订单无理由退货期限是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(planAttempts.get()).isEqualTo(2);
        assertThat(secondPrompt.get()).contains("plan_invalid_json");
        assertThat(res.agentic()).isNotNull();
        assertThat(res.agentic().degradedToBasic()).isTrue();
        assertThat(res.agentic().terminationReason()).isEqualTo("degraded_to_basic");
        assertThat(res.agentic().degradeReason()).isEqualTo("plan_invalid_output");
        assertThat(res.agentic().degradeStage()).isEqualTo("plan");
        assertThat(res.agentic().degradeErrorType()).isEqualTo("plan_invalid_json");
        assertThat(res.usage()).isNotNull();
        assertThat(res.usage().totalTokens()).isGreaterThan(0L);
    }

    @Test
    void refusesCleanlyWithoutUnrelatedTableCitationsWhenAllSlotsMissing() {
        var harness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"公司员工年度体检报销标准是多少？","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"公司员工年度体检报销标准是多少？","required":true,"queryHints":["员工年度体检报销标准"]}]}
                        """, 90, 60);
            }
            if (sys.contains("草稿生成器")) {
                // Even if Draft erroneously cites an unrelated table chunk, SCA marks s1 as MISSING.
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"当前只有商品价格表","evidenceIds":["doc-price:v1:t-price"],"directEvidence":false}],
                         "gaps":[{"slotId":"s1","reason":"无体检报销证据","kind":"missing","hint":"员工年度体检报销"}]}
                        """, 100, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"missing","reason":"可见原文仅为商品价格与运费表，无体检报销标准","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            throw new AssertionError("Should not invoke final LLM generation when all required slots are MISSING");
        });
        harness.seedDoc("doc-price", "pricing_and_shipping.xlsx", ChunkKind.TABLE,
                Map.of("t-price", "商品价格与运费表：SKU-MNT04 活动价 1599 元，基础运费 8 元。"));

        var res = harness.chat.ask(new AskRequest("公司员工年度体检报销标准是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(res.citations()).isEmpty();
        assertThat(res.answer()).contains("未找到");
        assertThat(res.answer()).doesNotContain("[1]");
    }

    @Test
    void partialAnswerCitesOnlyGroundedSlotsAndExcludesMissingSlotTables() {
        var harness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通订单退货期限","constraints":[]},
                           {"id":"q2","question":"员工体检报销标准","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通订单退货期限","required":true,"queryHints":["普通订单 7 天无理由退货"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"员工体检报销标准","required":true,"queryHints":["员工体检报销标准"]}
                         ]}
                        """, 100, 70);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天无理由退货","evidenceIds":["doc-a:v1:c-normal"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未找到员工体检报销依据","kind":"missing","hint":""}]}
                        """, 120, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已有原文支持","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"未找到员工体检报销依据","rewriteHint":""}
                        ]}
                        """, 90, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            return new ModelBackend.Result("普通订单支持7天无理由退货[1]。", 140, 30);
        });
        harness.seedDoc("doc-a", "after_sales.md", ChunkKind.TEXT, Map.of("c-normal", "普通订单支持7天无理由退货。"));
        harness.seedDoc("doc-price", "pricing_and_shipping.xlsx", ChunkKind.TABLE,
                Map.of("t-price", "员工体检报销标准无关的价格表：SKU-MNT04 活动价 1599 元。"));

        var res = harness.chat.ask(new AskRequest("普通订单退货期限和员工体检报销标准分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.evidenceLevel()).isNotEqualTo(EvidenceLevel.REFUSED);
        assertThat(res.citations()).hasSize(1);
        assertThat(res.citations().getFirst().docId()).isEqualTo("doc-a");
        assertThat(res.answer()).contains("普通订单支持7天无理由退货").contains("未能找到充分依据");
    }

    @Test
    void reservesFinalAnswerTimeAndBoundsFallbackTimeoutWithinOverallCallBudget() {
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480);
        var budget = new AgenticBudget(props, new CancellationToken());
        assertThat(budget.hasResearchTimeBudget()).isTrue();
        // Research timeout must stay within jsonCallTimeoutMs and preserve answerReserveMs.
        assertThat(budget.boundedResearchTimeoutMs(props.jsonCallTimeoutMs())).isLessThanOrEqualTo(props.jsonCallTimeoutMs());
        assertThat(budget.boundedTimeoutMs(props.answerTimeoutMs())).isLessThanOrEqualTo(props.answerTimeoutMs());

        // When total task timeout is tight (<= 2 * answerReserveMs), research reserve is capped proportionally.
        var tightProps = new AgenticProperties(true, 6, 3, 3, 12, 10_000L, 32_000, 4_000, 1, 6, 5, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2, 20_000, 35_000, 8_000);
        var tightBudget = new AgenticBudget(tightProps, new CancellationToken());
        assertThat(tightBudget.boundedResearchTimeoutMs(20_000)).isLessThanOrEqualTo(5_000);

        // Verify ModelGateway allocates fallback slice inside overall timeout (never 2x timeout).
        var invokedTimeouts = new java.util.ArrayList<Integer>();
        var gatewayProps = Phase3Fixtures.properties(RagMode.LIVE);
        var backend = (ModelBackend) (inv, sink, cancel) -> {
            invokedTimeouts.add(inv.timeoutMs());
            if (inv.tier() == com.ragworkbench.provider.LlmCompletionRequest.Tier.PREMIUM) {
                throw new RuntimeException(new java.io.IOException("simulated transient failure"));
            }
            return new ModelBackend.Result("fallback ok", 10, 5);
        };
        var gw = new com.ragworkbench.provider.ModelGateway(gatewayProps, bucket -> {},
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), backend);
        var res = gw.completeDetailed(new com.ragworkbench.provider.GatewayRequest(
                com.ragworkbench.provider.LlmCompletionRequest.Tier.PREMIUM,
                List.of(new com.ragworkbench.provider.LlmCompletionRequest.Message("user", "hi")),
                false, 100, "mock", null, false, 35_000), new CancellationToken());
        assertThat(res.text()).isEqualTo("fallback ok");
        assertThat(invokedTimeouts).hasSize(2);
        // Primary leaves a fallback slice (~8s) out of 35s, and fallback never exceeds remaining overall budget.
        assertThat(invokedTimeouts.get(0)).isBetween(26_000, 27_500);
        assertThat(invokedTimeouts.get(1)).isLessThanOrEqualTo(35_000);
    }

    @Test
    void multiDocConflictPromptsInstructCitingOriginalSourceDocumentsNotOnlySummary() {
        var draftPrompt = new AtomicReference<String>("");
        var answerSysPrompt = new AtomicReference<String>("");
        var answerUserPrompt = new AtomicReference<String>("");
        var harness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"普通订单和618活动订单退货期限差异","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"普通订单和618活动订单退货期限","required":true,"queryHints":["退货期限"]}]}
                        """, 100, 60);
            }
            if (sys.contains("草稿生成器")) {
                draftPrompt.set(sys);
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通订单7天、618活动订单15天",
                          "evidenceIds":["doc-a:v1:c-normal","doc-b:v1:c-promo"],"directEvidence":true}],"gaps":[]}
                        """, 120, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"双方原文均已覆盖","rewriteHint":"","scopeResolved":true}]}
                        """, 90, 40);
            }
            answerSysPrompt.set(sys);
            answerUserPrompt.set(inv.messages().getLast().content());
            return new ModelBackend.Result("普通订单支持7天无理由退货[1]。618活动订单支持15天无理由退货[2]。", 180, 40);
        });
        harness.seedDoc("doc-a", "after_sales.md", ChunkKind.TEXT, Map.of("c-normal", "普通订单支持7天无理由退货。"));
        harness.seedDoc("doc-b", "promo_618.md", ChunkKind.TEXT, Map.of("c-promo", "618活动商品支持15天无理由退货。"));

        var res = harness.chat.ask(new AskRequest("普通订单和618活动订单退货期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(draftPrompt.get()).contains("原始文档").contains("汇总");
        assertThat(answerSysPrompt.get()).contains("各方原始文档").contains("汇总");
        assertThat(answerUserPrompt.get()).contains("【多来源引用要求】");
        assertThat(res.citations()).hasSize(2);
    }

    @Test
    void draftFallbackDiversifiesSentencesAndScaRejectsIdenticalDuplicateSlotClaims() {
        // Case A: Draft LLM returns invalid JSON -> deterministic buildMockDraftJson must not repeat the same sentence across slots
        var seenAnswerPrompt = new AtomicReference<String>("");
        var harnessA = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"规则A的适用期限是多少","constraints":[]},
                           {"id":"q2","question":"规则B的适用期限是多少","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"规则A的适用期限","required":true,"queryHints":["规则A 适用期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"规则B的适用期限","required":true,"queryHints":["规则B 适用期限"]}
                         ]}
                        """, 100, 70);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("{ invalid json", 80, 30);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"ok","rewriteHint":""}
                        ]}
                        """, 90, 40);
            }
            seenAnswerPrompt.set(inv.messages().getLast().content());
            return new ModelBackend.Result("规则A适用期限为7天[1]。规则B适用期限为15天[2]。", 180, 40);
        });
        harnessA.seedDoc("doc-summary", "scope_summary.md", ChunkKind.TEXT,
                Map.of("c-sum", "规则A的适用期限为7天。\n规则B的适用期限为15天。"));
        harnessA.seedDoc("doc-rule-a", "rule_a.md", ChunkKind.TEXT,
                Map.of("c-a", "规则A的适用期限为7天，需保持完好。"));
        harnessA.seedDoc("doc-rule-b", "rule_b.md", ChunkKind.TEXT,
                Map.of("c-b", "规则B的适用期限为15天，仅限活动期内。"));

        var resA = harnessA.chat.ask(new AskRequest("规则A和规则B的适用期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(seenAnswerPrompt.get()).contains("规则A的适用期限为7天").contains("规则B的适用期限为15天");
        assertThat(resA.citations().stream().map(CitationItem::docId).distinct().count()).isGreaterThanOrEqualTo(2);

        // Case B: Draft erroneously copies the exact same single-sentence conclusion for 2 distinct slots -> SCA must NOT mark all_slots_supported
        var harnessB = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"方案甲的期限","constraints":[]},
                           {"id":"q2","question":"方案乙的期限","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"方案甲的期限","required":true,"queryHints":["方案甲 期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"方案乙的期限","required":true,"queryHints":["方案乙 期限"]}
                         ]}
                        """, 100, 70);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"方案甲的期限为7天","evidenceIds":["doc-sum:v1:c-s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"方案甲的期限为7天","evidenceIds":["doc-sum:v1:c-s"],"directEvidence":true}
                        ],"gaps":[]}
                        """, 120, 60);
            }
            if (sys.contains("充分性审查器")) {
                // Even if semantic SCA mistakenly says supported, deterministic cross-slot duplicate guard must reject s2!
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"ok","rewriteHint":""}
                        ]}
                        """, 90, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            // Also verify repeated sentence deduplication in final answer
            return new ModelBackend.Result("方案甲的期限为7天[1]。方案甲的期限为7天[1]。方案甲的期限为7天[1]。", 140, 30);
        });
        harnessB.seedDoc("doc-sum", "summary.md", ChunkKind.TEXT, Map.of("c-s", "方案甲的期限为7天，方案乙的期限为15天。"));

        var resB = harnessB.chat.ask(new AskRequest("方案甲和方案乙的期限分别是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resB.agentic()).isNotNull();
        assertThat(resB.agentic().terminationReason()).isNotEqualTo("all_slots_supported");
        assertThat(resB.agentic().coveredSlots()).isEqualTo(1);
        assertThat(resB.agentic().missingSlots()).isEqualTo(1);
        // Final answer must deduplicate verbatim repeated sentences
        assertThat(resB.answer().split("方案甲的期限为7天", -1).length - 1).isEqualTo(1);
    }

    @Test
    void scaSupportsUnitSynonymsAndDraftFallbackSkipsTableHeadersAndTriggersClarification() {
        // 1) Unit synonym grounding (毫安时 <-> mAh) + dense spec sentence covering 2 attributes
        var harnessSpec = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"无线鼠标支持哪些连接方式","constraints":[]},
                           {"id":"q2","question":"无线鼠标电池容量是多少毫安时","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"无线鼠标连接方式","required":true,"queryHints":["无线鼠标 连接方式"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"无线鼠标电池容量是多少毫安时","required":true,"queryHints":["无线鼠标 电池容量"]}
                         ]}
                        """, 100, 70);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"无线鼠标支持蓝牙和2.4G双模连接","evidenceIds":["doc-spec:v1:c-m1"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"无线鼠标电池容量为 3000 毫安时","evidenceIds":["doc-spec:v1:c-m1"],"directEvidence":true}
                        ],"gaps":[]}
                        """, 120, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"ok","rewriteHint":""}
                        ]}
                        """, 90, 40);
            }
            return new ModelBackend.Result("无线鼠标支持蓝牙和2.4G双模连接[1]。其内置电池容量为 3000mAh（3000 毫安时）[1]。", 140, 40);
        });
        harnessSpec.seedDoc("doc-spec", "device_spec.md", ChunkKind.TEXT,
                Map.of("c-m1", "- 无线鼠标：双模连接（蓝牙/2.4G），电池容量 3000mAh，净重 85g。"));
        var resSpec = harnessSpec.chat.ask(new AskRequest("无线鼠标支持哪些连接方式？电池容量是多少毫安时？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resSpec.agentic()).isNotNull();
        assertThat(resSpec.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(resSpec.agentic().coveredSlots()).isEqualTo(2);

        // 2) Table fallback must NEVER emit bare Markdown table header row and must mark unmentioned slot as MISSING
        var harnessTable = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"编号P-01的活动价是多少","constraints":[]},
                           {"id":"q2","question":"特殊保价险怎么收费","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"编号P-01的活动价","required":true,"queryHints":["P-01 活动价"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"特殊保价险怎么收费","required":true,"queryHints":["特殊保价险 收费"]}
                         ]}
                        """, 100, 70);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("{ broken json", 80, 30);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"无保价险依据","rewriteHint":""}
                        ]}
                        """, 90, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            return new ModelBackend.Result("编号 P-01 的活动价为 149 元[1]。关于特殊保价险收费，知识库中未找到相关依据[1]。", 140, 40);
        });
        harnessTable.seedDoc("doc-tbl", "catalog.xlsx", ChunkKind.TABLE,
                Map.of("t1", "| 编号 | 名称 | 类目 | 日常价 | 活动价 |\n| --- | --- | --- | --- | --- |\n| P-01 | 便携灯 | 家居 | 199 | 149 |"));
        var resTbl = harnessTable.chat.ask(new AskRequest("编号P-01的活动价是多少？另外特殊保价险怎么收费？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resTbl.answer()).doesNotContain("| 编号 | 名称 |");
        assertThat(resTbl.agentic().missingSlots()).isEqualTo(1);

        // 3) Clarification trigger via SCA even when deterministic slots are SUPPORTED
        var scaPromptCaptured = new AtomicReference<String>("");
        var harnessClarify = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"我这笔订单取消后多久到账","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"订单取消退款到账时间","required":true,"queryHints":["订单 退款 到账时间"]}]}
                        """, 100, 60);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"未发货2小时内退回，已签收质检后3工作日退回","evidenceIds":["doc-ref:v1:c-r1"],"directEvidence":true}],"gaps":[]}
                        """, 110, 60);
            }
            if (sys.contains("充分性审查器")) {
                scaPromptCaptured.set(sys);
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"请问您的订单目前是未发货还是已签收退货？","rewriteHint":""}]}
                        """, 90, 40);
            }
            if (sys.contains("企业知识库问答助手")) {
                throw new AssertionError("Should return clarification directly without final answer generation");
            }
            return new ModelBackend.Result("{}", 20, 5);
        });
        harnessClarify.seedDoc("doc-ref", "refund_rules.md", ChunkKind.TEXT,
                Map.of("c-r1", "未发货订单申请退款后 2 小时内退回；已签收退货包裹经质检通过后 3 个工作日内退回。"));
        var resClar = harnessClarify.chat.ask(new AskRequest("我这笔订单取消后多久到账？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(scaPromptCaptured.get()).contains("need_clarification").contains("deterministic=\"SUPPORTED\"");
        assertThat(resClar.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resClar.answer()).contains("请问");
    }

    @Test
    void scaRejectsHallucinatedNumberUnitMismatchAndSameDocProductConfusionEvenWithHighTextOverlap() {
        // Adversarial case 1: Wrong number (5000 vs 4000) despite high surrounding lexical overlap
        var wrongNumHarness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘X1电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘X1电池容量","required":true,"queryHints":["键盘X1 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘X1电池容量为 5000 毫安时","evidenceIds":["doc-k:v1:c-k1"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 80, 20);
        });
        wrongNumHarness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", "键盘X1支持三模连接，电池容量为 4000mAh。"));
        var resWrongNum = wrongNumHarness.chat.ask(new AskRequest("键盘X1电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resWrongNum.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resWrongNum.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);

        // Adversarial case 2: Unit mismatch (4000Wh vs 4000mAh) despite identical number and high text overlap
        var wrongUnitHarness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘X1电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘X1电池容量","required":true,"queryHints":["键盘X1 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘X1电池容量为 4000Wh","evidenceIds":["doc-k:v1:c-k1"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 80, 20);
        });
        wrongUnitHarness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", "键盘X1支持三模连接，电池容量为 4000mAh。"));
        var resWrongUnit = wrongUnitHarness.chat.ask(new AskRequest("键盘X1电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resWrongUnit.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resWrongUnit.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);

        // Adversarial case 3: Same-document multi-product numeric confusion (assigning B2's 5000mAh to A1)
        var confusedProdHarness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"型号A1电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"型号A1电池容量","required":true,"queryHints":["型号A1 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"型号A1的电池容量为 5000mAh","evidenceIds":["doc-multi:v1:c-m"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 60, 20);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 80, 20);
        });
        confusedProdHarness.seedDoc("doc-multi", "multi_products.md", ChunkKind.TEXT,
                Map.of("c-m", "- 型号A1：电池容量 2000mAh，售价 199 元。\n- 型号B2：电池容量 5000mAh，售价 499 元。"));
        var resConfused = confusedProdHarness.chat.ask(new AskRequest("型号A1电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resConfused.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resConfused.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
    }

    @Test
    void scaPassesOnlyVerifiedClaimsAndValidEvidenceToAnswerWithFullRoundObservability() {
        // 1) Default properties (evalTraceEnabled=false): MUST NOT expose internal roundTraces or finalGenerationEvidence!
        var defaultHarness = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87的电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为 4000mAh","evidenceIds":["doc-good:v1:c-good"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """, 80, 40);
            }
            return new ModelBackend.Result("键盘K87的内置电池容量为 4000mAh[1]。", 120, 30);
        });
        defaultHarness.seedDoc("doc-good", "kbd_good.md", ChunkKind.TEXT, Map.of("c-good", "### 2. 机械键盘 K87\n- 电池容量：4000mAh"));
        var defaultRes = defaultHarness.chat.ask(new AskRequest("键盘K87的电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(defaultRes.agentic()).isNotNull();
        assertThat(defaultRes.agentic().roundTraces()).isNull();
        assertThat(defaultRes.agentic().finalGenerationEvidence()).isNull();

        // 2) Eval-trace enabled: verified-only transfer, exact compressed generation excerpt, and full round observability
        var answerPromptCaptured = new AtomicReference<String>("");
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87的电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                // c1 is valid (doc-good:v1:c-good), c2 has a fabricated number 9999mAh on doc-bad:v1:c-bad
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为 4000mAh","evidenceIds":["doc-good:v1:c-good"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"键盘K87电池容量为 9999mAh","evidenceIds":["doc-bad:v1:c-bad"],"directEvidence":true}
                        ],"gaps":[]}
                        """, 110, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("企业知识库问答助手")) {
                answerPromptCaptured.set(inv.messages().get(1).content());
                return new ModelBackend.Result("键盘K87的内置电池容量为 4000mAh[1]。", 120, 30);
            }
            return new ModelBackend.Result("{}", 20, 5);
        });
        harness.seedDoc("doc-good", "kbd_good.md", ChunkKind.TEXT, Map.of("c-good", "### 2. 机械键盘 K87\n- 电池容量：4000mAh"));
        harness.seedDoc("doc-bad", "kbd_other.md", ChunkKind.TEXT, Map.of("c-bad", "### 3. 键盘 K87 外观说明\n- 配色：黑色"));
        var res = harness.chat.ask(new AskRequest("键盘K87的电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.agentic()).isNotNull();
        assertThat(res.agentic().terminationReason()).isEqualTo("all_slots_supported");
        // Final answer prompt & finalGenerationEvidence MUST NOT contain rejected claim c2 (9999mAh) or doc-bad!
        assertThat(answerPromptCaptured.get()).contains("4000mAh").doesNotContain("9999mAh").doesNotContain("kbd_other.md");
        assertThat(res.agentic().finalGenerationEvidence()).isNotNull().hasSize(1);
        assertThat(res.agentic().finalGenerationEvidence().getFirst().evidenceId()).isEqualTo("doc-good:v1:c-good");
        // finalGenerationEvidence content must match what was actually injected into the prompt
        assertThat(answerPromptCaptured.get()).contains(res.agentic().finalGenerationEvidence().getFirst().content());
        // Per-round observability must record candidateClaims, verifiedClaims, and c2 verificationFailures!
        assertThat(res.agentic().roundTraces()).isNotNull().hasSize(1);
        var rt = res.agentic().roundTraces().getFirst();
        assertThat(rt.candidateClaims()).hasSize(2);
        assertThat(rt.verifiedClaims()).hasSize(1);
        assertThat(rt.verifiedClaims().getFirst().claimId()).isEqualTo("c1");
        assertThat(rt.verificationFailures()).hasSize(1);
        assertThat(rt.verificationFailures().getFirst().claimId()).isEqualTo("c2");
        assertThat(rt.verificationFailures().getFirst().reason()).contains("unsupported_number:9999");

        // 3) Ablation Group A (STRICT) vs Group B (LEAN): low-lexical paraphrase blocked in A, passed in B, while numeric error still blocked in B
        var leanProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.LEAN, true);
        var leanHarness = new Harness(leanProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"回邮谁付","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"回邮承担方式","required":true,"queryHints":["包裹 物流开支 赔付"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"顾客自付回邮，险种封顶 12 元","evidenceIds":["doc-f:v1:c-f1"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"语义充分","rewriteHint":""}]}
                        """, 80, 40);
            }
            return new ModelBackend.Result("顾客自付回邮，险种封顶 12 元[1]。", 120, 30);
        });
        leanHarness.seedDoc("doc-f", "freight.md", ChunkKind.TEXT,
                Map.of("c-f1", "非质量瑕疵寄回包裹时物流开支须由消费者自行承担，若已投保则按保单限额赔付 12 元。"));
        var leanRes = leanHarness.chat.ask(new AskRequest("回邮谁付？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(leanRes.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(leanRes.agentic().coveredSlots()).isEqualTo(1);
    }

    @Test
    void leanModeFallsBackToStrictWhenSemanticScaFailsOrOmitsSlotAndScopeResolvedRequiresVerifiedClaims() {
        var leanProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.LEAN, true);
        String evText = "非质量瑕疵寄回包裹时物流开支须由消费者自行承担，若已投保则按保单限额赔付 12 元。";
        String lowLexicalClaim = "个人主观反悔发还货件时来回快递费归购方自理，买过险则最多补 12 块";

        // 1) LEAN mode + semantic SCA call throws -> MUST fall back to STRICT (reject low-lexical claim & record fallback reason)
        var scaErrorHarness = new Harness(leanProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"回邮谁付","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"回邮承担方式","required":true,"queryHints":["包裹 物流开支 赔付"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result(String.format("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["doc-f:v1:c-f1"],"directEvidence":true}],"gaps":[]}
                        """, lowLexicalClaim), 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                throw new RuntimeException("simulated semantic SCA outage");
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 40, 10);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 50, 10);
        });
        scaErrorHarness.seedDoc("doc-f", "freight.md", ChunkKind.TEXT, Map.of("c-f1", evText));
        var resErr = scaErrorHarness.chat.ask(new AskRequest("回邮谁付？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resErr.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resErr.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(resErr.agentic().roundTraces()).isNotNull().isNotEmpty();
        assertThat(resErr.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("lean_fallback_to_strict:semantic_sca_call_failed"));

        // 2) LEAN mode + semantic SCA returns malformed JSON -> MUST fall back to STRICT
        var scaBadJsonHarness = new Harness(leanProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"回邮谁付","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"回邮承担方式","required":true,"queryHints":["包裹 物流开支 赔付"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result(String.format("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["doc-f:v1:c-f1"],"directEvidence":true}],"gaps":[]}
                        """, lowLexicalClaim), 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("{ invalid json", 40, 10);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 40, 10);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 50, 10);
        });
        scaBadJsonHarness.seedDoc("doc-f", "freight.md", ChunkKind.TEXT, Map.of("c-f1", evText));
        var resBadJson = scaBadJsonHarness.chat.ask(new AskRequest("回邮谁付？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resBadJson.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resBadJson.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(resBadJson.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("lean_fallback_to_strict:semantic_sca_call_failed")
                        || f.reason().contains("lean_fallback_to_strict:semantic_sca_invalid_json"));

        // 3) LEAN mode + semantic SCA omits slot s1 -> MUST fall back to STRICT and record semantic_sca_slot_omitted
        var scaOmitHarness = new Harness(leanProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"回邮谁付","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"回邮承担方式","required":true,"queryHints":["包裹 物流开支 赔付"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result(String.format("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["doc-f:v1:c-f1"],"directEvidence":true}],"gaps":[]}
                        """, lowLexicalClaim), 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("{\"slots\":[]}", 40, 10);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 40, 10);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 50, 10);
        });
        scaOmitHarness.seedDoc("doc-f", "freight.md", ChunkKind.TEXT, Map.of("c-f1", evText));
        var resOmit = scaOmitHarness.chat.ask(new AskRequest("回邮谁付？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resOmit.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resOmit.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(resOmit.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("lean_fallback_to_strict:semantic_sca_slot_omitted"));

        // 4) Slot with ZERO verified claims MUST NOT be promoted to SUPPORTED even if semantic SCA sets scopeResolved=true
        var scopeResolvedNoClaimHarness = new Harness(defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """, 90, 50);
            }
            if (sys.contains("草稿生成器")) {
                // Claim fails numeric verification (9999mAh vs 4000mAh) -> 0 verified claims for s1
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为 9999mAh","evidenceIds":["doc-k:v1:c-k1"],"directEvidence":true}],"gaps":[]}
                        """, 100, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","scopeResolved":true,"reason":"model claims resolved","rewriteHint":""}]}
                        """, 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 40, 10);
            }
            return new ModelBackend.Result("知识库中未找到相关内容。", 50, 10);
        });
        scopeResolvedNoClaimHarness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", "### 2. 机械键盘 K87\n- 电池容量：4000mAh"));
        var resNoClaim = scopeResolvedNoClaimHarness.chat.ask(new AskRequest("键盘K87电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resNoClaim.agentic().coveredSlots()).isEqualTo(0);
        assertThat(resNoClaim.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
    }

    @Test
    void classifiesJsonFailuresPrioritizingFinishReasonRetriesDraftAndScaWithinBudgetAndRecordsDiagnostics() {
        // 1) Unit check on classifyJsonFailure: finishReason takes precedence over completionTokens >= maxOutputTokens
        var truncatedByFinishReason = new AgenticRagService.JsonCallOutcome("{\"claims\":[", 100, 480, 1000, "length", 200L, null);
        assertThat(AgenticRagService.classifyJsonFailure(truncatedByFinishReason, new java.io.IOException("eof"), null))
                .isEqualTo(AgenticRagService.JsonFailureType.OUTPUT_TRUNCATED);

        var stopAtMaxTokensIsFormatError = new AgenticRagService.JsonCallOutcome("not json", 100, 1000, 1000, "stop", null, null);
        assertThat(AgenticRagService.classifyJsonFailure(stopAtMaxTokensIsFormatError, new java.io.IOException("bad"), null))
                .isEqualTo(AgenticRagService.JsonFailureType.FORMAT_ERROR);

        var unknownFinishAtMaxTokensIsSuspected = new AgenticRagService.JsonCallOutcome("{\"claims\":[", 100, 1000, 1000, null, null, null);
        assertThat(AgenticRagService.classifyJsonFailure(unknownFinishAtMaxTokensIsSuspected, new java.io.IOException("eof"), null))
                .isEqualTo(AgenticRagService.JsonFailureType.SUSPECTED_TRUNCATED);

        var schemaMissing = new AgenticRagService.JsonCallOutcome("{}", 100, 20, 1000, "stop", null, null);
        assertThat(AgenticRagService.classifyJsonFailure(schemaMissing, null, "missing_slots_array"))
                .isEqualTo(AgenticRagService.JsonFailureType.SCHEMA_MISSING_FIELDS);

        var callError = new AgenticRagService.JsonCallOutcome(null, 0, 0, 1000, null, null, "TimeoutException");
        assertThat(AgenticRagService.classifyJsonFailure(callError, null, null))
                .isEqualTo(AgenticRagService.JsonFailureType.MODEL_CALL_ERROR);

        // 2) End-to-end: Plan multi-subject prompt + SCA maxTokens=1000 + Answer maxTokens=900 + Draft & SCA 1-time repair retry + diagnostics
        var planPrompt = new AtomicReference<String>("");
        var scaMaxTokens = new AtomicInteger(0);
        var answerMaxTokens = new AtomicInteger(0);
        var draftAttempt = new AtomicInteger(0);
        var scaAttempt = new AtomicInteger(0);
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                planPrompt.set(sys);
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87电池容量是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"键盘K87电池容量","required":true,"queryHints":["键盘K87 电池容量"]}]}
                        """, 90, 50, "stop", 0L);
            }
            if (sys.contains("草稿生成器")) {
                if (draftAttempt.incrementAndGet() == 1) {
                    return new ModelBackend.Result("{\"claims\":[{\"claimId\":\"c1\"", 100, 1200, "length", 320L);
                }
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"键盘K87电池容量为 4000mAh","evidenceIds":["doc-k:v1:c-k1"],"directEvidence":true}],"gaps":[]}
                        """, 110, 60, "stop", 0L);
            }
            if (sys.contains("充分性审查器")) {
                scaMaxTokens.set(inv.maxTokens());
                if (scaAttempt.incrementAndGet() == 1) {
                    return new ModelBackend.Result("{\"slots\":[]}", 80, 15, "stop", 0L);
                }
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已充分核实","rewriteHint":""}]}
                        """, 85, 35, "stop", 0L);
            }
            answerMaxTokens.set(inv.maxTokens());
            return new ModelBackend.Result("机械键盘 K87 电池容量为 4000mAh[1]。", 120, 30, "stop", 0L);
        });
        harness.seedDoc("doc-k", "kbd.md", ChunkKind.TEXT, Map.of("c-k1", "### 2. 机械键盘 K87\n- 电池容量：4000mAh"));
        var res = harness.chat.ask(new AskRequest("机械键盘K87电池容量是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(planPrompt.get()).contains("主体 × 维度");
        assertThat(scaMaxTokens.get()).isEqualTo(1000);
        assertThat(answerMaxTokens.get()).isEqualTo(900);
        assertThat(draftAttempt.get()).isEqualTo(2);
        assertThat(scaAttempt.get()).isEqualTo(2);
        assertThat(res.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(res.agentic().stageCallDiagnostics()).isNotNull();
        assertThat(res.agentic().stageCallDiagnostics()).anySatisfy(d -> {
            assertThat(d.stage()).isEqualTo("draft");
            assertThat(d.attempt()).isEqualTo(1);
            assertThat(d.finishReason()).isEqualTo("length");
            assertThat(d.reasoningTokens()).isEqualTo(320L);
            assertThat(d.failureType()).isEqualTo("OUTPUT_TRUNCATED");
        });
        assertThat(res.agentic().stageCallDiagnostics()).anySatisfy(d -> {
            assertThat(d.stage()).isEqualTo("sca");
            assertThat(d.attempt()).isEqualTo(1);
            assertThat(d.finishReason()).isEqualTo("stop");
            assertThat(d.failureType()).isEqualTo("SCHEMA_MISSING_FIELDS");
        });
    }

    private static ModelBackend.Result stopResult(String text) {
        return new ModelBackend.Result(text, 80, 40, "stop", 0L);
    }

    @Test
    void draftStaleClarificationDoesNotOverrideSemanticScaSupportedAndAllowsPartialAnswer() {
        // Reproduces ec-074: Draft flags s1 as need_clarification while emitting valid claim,
        // Semantic SCA overrules s1 -> supported and marks s2 -> missing.
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"普通非质量问题退货运费谁承担","constraints":[]},
                                         {"id":"q2","question":"退货保价费怎么算","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"普通非质量问题退货未买运费险运费承担方","required":true,"queryHints":["非质量问题 退货 运费"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"退货快递保价费计算方式","required":true,"queryHints":["退货 保价费"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通非质量问题退货由买家承担运费，不补贴一半。","evidenceIds":["doc-p:v1:c-p1"],"directEvidence":true}],
                         "gaps":[{"slotId":"s1","reason":"证据仅说明非质量问题买家承担运费，未说明是否618主会场下单","kind":"need_clarification","hint":""},
                                 {"slotId":"s2","reason":"证据中未提及保价费","kind":"missing","hint":"保价费"}]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"用户已明示普通非质量问题且未买运费险，由买家承担运费","rewriteHint":""},
                                  {"slotId":"s2","status":"missing","reason":"无保价费依据","rewriteHint":"快递保价费"}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("{\"queries\":[]}");
            }
            return stopResult("普通非质量问题退货由买家承担运费[1]。关于退货快递保价费，当前知识库未找到相关依据。");
        });
        harness.seedDoc("doc-p", "policy_v2.md", ChunkKind.TEXT, Map.of(
                "c-p1", "非质量问题退货由买家承担运费；如已购买运费险，按保单最高赔付 12 元。"));

        var res = harness.chat.ask(new AskRequest("普通非质量问题退货没买运费险平台补贴一半吗？保价费怎么算？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.agentic().terminationReason()).isNotEqualTo("clarification_needed");
        assertThat(res.agentic().coveredSlots()).isEqualTo(1);
        assertThat(res.agentic().clarification()).isNull();
        assertThat(res.citations()).isNotEmpty();
        assertThat(res.answer()).contains("买家承担运费").contains("保价费");
        assertThat(res.agentic().finalGenerationEvidence()).isNotEmpty();
    }

    @Test
    void semanticScaFailureKeepsDraftClarificationConservativelyEvenWithValidClaims() {
        // Constraint 2: when semantic SCA fails, do NOT guess user's specific branch even if Draft has valid claims!
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"我这笔订单取消后多久退款","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"我这笔订单取消后退款到账时效","required":true,"queryHints":["订单取消 退款到账"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"未发货订单取消后2小时内原路退回；已签收退货质检通过后3个工作日内退回。","evidenceIds":["doc-r:v1:c-r1"],"directEvidence":true}],
                         "gaps":[{"slotId":"s1","reason":"用户未提供订单发货状态","kind":"need_clarification","clarificationQuestion":"请您确认该订单目前是否已发货或已签收退货？","missingParams":["订单发货状态"]}]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                throw new RuntimeException("simulated semantic SCA outage");
            }
            return stopResult("不应在纯澄清场景进入最终生成");
        });
        harness.seedDoc("doc-r", "refund.md", ChunkKind.TEXT, Map.of(
                "c-r1", "未发货订单申请退款后 2 小时内自动原路退回；已签收退货包裹质检通过后 3 个工作日内原路退款。"));

        var res = harness.chat.ask(new AskRequest("我这笔订单取消后退款多久到账？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(res.agentic().clarification()).isNotNull();
        assertThat(res.agentic().clarification().required()).isTrue();
        assertThat(res.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(res.agentic().clarification().missingParams()).containsExactly("订单发货状态");
        assertThat(res.answer()).contains("是否已发货");
        assertThat(res.citations()).isEmpty();
    }

    @Test
    void mixedSlotsProducePartialAnswerWithoutDuplicateMissingNoticeAndRefreshPerRoundAndGuardEmptyConflict() {
        // Part A: s1=SUPPORTED, s2=MISSING (no evidence), s3=NEED_CLARIFICATION -> partial answer + distinct notices (Constraint 3)
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harnessA = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87保修期","constraints":[]},
                                         {"id":"q2","question":"保价费怎么算","constraints":[]},
                                         {"id":"q3","question":"我这笔订单退款多久到账","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"机械键盘K87保修期","required":true,"queryHints":["机械键盘K87 保修期"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"退货保价费计算规则","required":true,"queryHints":["退货 保价费"]},
                                  {"slotId":"s3","subQuestionId":"q3","factQuestion":"个人订单取消退款到账时效","required":true,"queryHints":["订单取消 退款时效"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"机械键盘 K87 保修期为 24 个月。","evidenceIds":["doc-m:v1:c-m1"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"无保价费证据","kind":"missing","hint":"保价费"},
                                 {"slotId":"s3","reason":"缺少发货状态","kind":"need_clarification","hint":""}]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                                  {"slotId":"s2","status":"missing","reason":"无依据","rewriteHint":"保价费"},
                                  {"slotId":"s3","status":"need_clarification","reason":"用户询问的是个人订单退款时效，未提供发货状态，需先澄清","clarificationQuestion":"请您确认该订单目前是否已发货？","missingParams":["订单发货状态"]}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("""
                        {"queries":[{"slotId":"s1","query":"不应调度已回答项"},
                                    {"slotId":"s2","query":"物流声明价值费率"},
                                    {"slotId":"s3","query":"不应调度待澄清项"},
                                    {"slotId":"unknown","query":"不应调度未知项"}]}
                        """);
            }
            return stopResult("机械键盘 K87 的保修期为 24 个月[1]。");
        });
        harnessA.seedDoc("doc-m", "catalog.md", ChunkKind.TEXT, Map.of(
                "c-m1", "机械键盘 K87（SKU-KB02）整机保修期为 24 个月。"));

        var resA = harnessA.chat.ask(new AskRequest("机械键盘K87保修几年？保价费怎么算？我这笔订单取消后多久退款？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(resA.citations()).isNotEmpty();
        assertThat(resA.agentic().finalGenerationEvidence()).isNotEmpty();
        assertThat(resA.agentic().roundTraces().getFirst().rewriteQueries()).containsExactly("物流声明价值费率");
        assertThat(resA.agentic().clarification()).isNotNull();
        assertThat(resA.agentic().clarification().required()).isTrue();
        assertThat(resA.agentic().clarification().partialAnswerProvided()).isTrue();
        assertThat(resA.agentic().clarification().missingParams()).containsExactly("订单发货状态");
        // Constraint 3: s2 gets missing-evidence notice, s3 gets clarification notice ONLY (NOT in missing-evidence notice!)
        assertThat(resA.answer()).contains("24 个月");
        assertThat(resA.answer()).contains("未能找到充分依据：退货保价费计算规则");
        assertThat(resA.answer()).doesNotContain("未能找到充分依据：个人订单取消退款到账时效");
        assertThat(resA.answer()).contains("需要进一步确认：请您确认该订单目前是否已发货？");
        assertThat(resA.answer()).doesNotContain("用户询问的是");

        // Part B: Round 1 clarification resolved in Round 2 -> per-round refresh clears stale clarification (Constraint 4)
        var scaRound = new AtomicInteger(0);
        var harnessB = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"键盘K87电芯参数","constraints":[]},
                                         {"id":"q2","question":"键盘K87保修期","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"内置电芯标称容量","required":true,"queryHints":["无关占位查询词"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"机械键盘K87保修期","required":true,"queryHints":["机械键盘K87 保修期"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                if (scaRound.get() == 0) {
                    return stopResult("""
                            {"claims":[{"claimId":"c2","slotId":"s2","conclusion":"机械键盘 K87 保修期为 24 个月。","evidenceIds":["doc-b:v1:c-b2"],"directEvidence":true}],
                             "gaps":[{"slotId":"s1","reason":"首轮未检索到电芯容量","kind":"missing","hint":"电芯容量"}]}
                            """);
                }
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"内置电芯标称容量为 4000mAh。","evidenceIds":["doc-b-bat:v1:c-b1"],"directEvidence":true},
                                   {"claimId":"c2","slotId":"s2","conclusion":"机械键盘 K87 保修期为 24 个月。","evidenceIds":["doc-b:v1:c-b2"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                if (scaRound.incrementAndGet() == 1) {
                    return stopResult("""
                            {"slots":[{"slotId":"s1","status":"missing","reason":"待补检","rewriteHint":"内置电芯标称容量 4000mAh"},
                                      {"slotId":"s2","status":"need_clarification","reason":"首轮疑似缺前提","clarificationQuestion":"请确认您的键盘型号？","missingParams":["商品型号"]}]}
                            """);
                }
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                                  {"slotId":"s2","status":"supported","reason":"已核实","rewriteHint":""}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("{\"queries\":[{\"slotId\":\"s1\",\"query\":\"内置电芯标称容量 4000mAh\"}]}");
            }
            return stopResult("内置电芯标称容量为 4000mAh[1]，机械键盘 K87 保修期为 24 个月[2]。");
        });
        harnessB.seedDoc("doc-b", "kbd2.md", ChunkKind.TEXT, Map.of(
                "c-b2", "机械键盘 K87 保修期为 24 个月。"));
        harnessB.seedDoc("doc-b-bat", "battery_spec.md", ChunkKind.TEXT, Map.of(
                "c-b1", "内置电芯标称容量为 4000mAh，支持快充。"));

        var resB = harnessB.chat.ask(new AskRequest("机械键盘K87电芯标称容量和保修期？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(scaRound.get()).isEqualTo(2);
        assertThat(resB.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(resB.agentic().clarification()).isNull();
        assertThat(resB.answer()).doesNotContain("需要进一步确认").doesNotContain("键盘型号");

        // Part C: Unresolved CONFLICT with ZERO verified claims + NEED_CLARIFICATION -> must NOT treat empty CONFLICT as answerable (Constraint 6)
        var harnessC = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"赠品扣款金额","constraints":[]},
                                         {"id":"q2","question":"我这笔订单能否15天退货","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"赠品未退回扣款金额","required":true,"queryHints":["赠品 扣款"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"个人订单15天无理由退货资格","required":true,"queryHints":["15天 无理由退货"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                // Deliberately cite an unauthorized/non-existent evidenceId on s1 so s1 has ZERO verified claims!
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"赠品扣款999元","evidenceIds":["forged-id"],"directEvidence":true},
                                   {"claimId":"c2","slotId":"s2","conclusion":"普通商品7天无理由退货","evidenceIds":["doc-c:v1:c-c1"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"conflict","reason":"模型误报冲突但无有效证据","rewriteHint":""},
                                  {"slotId":"s2","status":"need_clarification","reason":"用户未提供订单类型","clarificationQuestion":"请确认您的订单是否为VIP或618活动商品？","missingParams":["订单类型"]}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("{\"queries\":[]}");
            }
            return stopResult("不应生成无证据的空回答");
        });
        harnessC.seedDoc("doc-c", "ret.md", ChunkKind.TEXT, Map.of(
                "c-c1", "普通商品签收后 7 天内支持无理由退货，VIP 会员订单支持 15 天无理由退货。"));

        var resC = harnessC.chat.ask(new AskRequest("赠品扣款多少？我这笔订单能15天退吗？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resC.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resC.agentic().conflictSlots()).isEqualTo(0);
        assertThat(resC.agentic().clarification()).isNotNull();
        assertThat(resC.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(resC.citations()).isEmpty();
    }

    @Test
    void pureClarificationDeduplicatesMultiSlotsSanitizesInternalReasonAndUnifiesPlanClarification() {
        // Part A: Multi-slot pure clarification with third-person internal reason + duplicate question (Constraints 4 & Problem 3)
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harnessSca = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"我这笔订单能15天无理由退吗","constraints":[]},
                                         {"id":"q2","question":"退货能免费用运费险吗","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"个人订单15天无理由退货资格","required":true,"queryHints":["15天 无理由退货"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"个人订单运费险免费退货资格","required":true,"queryHints":["运费险 退货"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"普通商品7天无理由，VIP或618活动商品15天无理由。","evidenceIds":["doc-q:v1:c-q1"],"directEvidence":true},
                                   {"claimId":"c2","slotId":"s2","conclusion":"非质量问题买家承担运费，运费险最高赔付12元。","evidenceIds":["doc-q:v1:c-q2"],"directEvidence":true}],"gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                // s1 intentionally leaks third-person internal analysis and omits clarificationQuestion;
                // s2 includes a valid user-facing question + overlapping missingParam.
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"用户询问的是自身具体订单能否走15天无理由退货，但未提供订单类型及会员等级，需先澄清。","clarificationQuestion":"","missingParams":["订单类型","VIP会员等级"]},
                                  {"slotId":"s2","status":"need_clarification","reason":"用户未说明是否含运费险","clarificationQuestion":"请您确认该订单是否包含运费险以及退货原因？","missingParams":["订单类型","是否含运费险"]}]}
                        """);
            }
            return stopResult("不应进入最终生成");
        });
        harnessSca.seedDoc("doc-q", "rules.md", ChunkKind.TEXT, Map.of(
                "c-q1", "普通商品签收后 7 天内支持无理由退货，VIP 会员或 618 活动商品支持 15 天无理由退货。",
                "c-q2", "非质量问题退货由买家承担运费；如已购买运费险，按保单最高赔付 12 元。"));

        var resSca = harnessSca.chat.ask(new AskRequest("我买完东西现在想退货，能直接走15天无理由并且免费用运费险吗？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(resSca.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resSca.agentic().clarification()).isNotNull();
        assertThat(resSca.agentic().clarification().required()).isTrue();
        assertThat(resSca.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(resSca.agentic().clarification().missingParams())
                .containsExactly("订单类型", "VIP会员等级", "是否含运费险");
        assertThat(resSca.agentic().clarification().items()).hasSize(2);
        assertThat(resSca.answer()).contains("订单类型").contains("运费险");
        assertThat(resSca.answer()).doesNotContain("用户询问的是").doesNotContain("需先澄清");

        // Part B: Plan-stage direct clarification populates unified ClarificationInfo (Constraint 5)
        var harnessPlan = new Harness(traceProps, inv -> stopResult("""
                {"needsClarification":true,"missingSubject":true,
                 "clarificationQuestion":"请问您想咨询哪一款商品或哪一项具体售后政策？",
                 "missingParams":["具体商品或政策主题"],
                 "subQuestions":[],"slots":[]}
                """));
        var resPlan = harnessPlan.chat.ask(new AskRequest("这个呢？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resPlan.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resPlan.agentic().clarification()).isNotNull();
        assertThat(resPlan.agentic().clarification().required()).isTrue();
        assertThat(resPlan.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(resPlan.agentic().clarification().missingParams()).containsExactly("具体商品或政策主题");
        assertThat(resPlan.agentic().clarification().items()).hasSize(1);
        assertThat(resPlan.agentic().clarification().items().getFirst().slotId()).isEqualTo("plan");
        assertThat(resPlan.answer()).contains("请问您想咨询哪一款商品");
    }

    @Test
    void clarificationWithNoGroundedSlotsStillReportsIndependentMissingAndFailedSlotsWithoutDuplicatingClarifySlot() {
        // Edge case: ZERO grounded slots, while s1=NEED_CLARIFICATION, s2=MISSING (no evidence), s3=FAILED (retrieval error).
        var traceProps = defaultProps().withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var harness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"我这笔订单取消后退款多久到账","constraints":[]},
                                         {"id":"q2","question":"退货保价费怎么算","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"个人订单取消退款到账时效","required":true,"queryHints":["订单取消 退款时效"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"退货快递保价费计算方式","required":true,"queryHints":["退货 保价费"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"未发货2小时退回，已签收退货质检后3工作日退回。","evidenceIds":["doc-e:v1:c-e1"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"文档未涉及保价费","kind":"missing","hint":"保价费"}]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"用户未说明订单发货状态","clarificationQuestion":"请您确认该订单目前是否已发货或已签收退货？","missingParams":["订单发货状态"]},
                                  {"slotId":"s2","status":"missing","reason":"无保价费依据","rewriteHint":"保价费"}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("{\"queries\":[]}");
            }
            if (sys.contains("企业知识库问答助手")) {
                throw new AssertionError("Should not invoke final answer LLM when zero grounded slots exist");
            }
            return stopResult("{}");
        });
        harness.seedDoc("doc-e", "refund_only.md", ChunkKind.TEXT, Map.of(
                "c-e1", "未发货订单申请退款后 2 小时内自动原路退回；已签收退货包裹质检通过后 3 个工作日内原路退款。"));

        var res = harness.chat.ask(new AskRequest("我这笔订单取消后退款多久到账？另外退货保价费怎么算？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());

        assertThat(res.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(res.agentic().clarification()).isNotNull();
        assertThat(res.agentic().clarification().required()).isTrue();
        assertThat(res.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(res.agentic().clarification().missingParams()).containsExactly("订单发货状态");
        assertThat(res.citations()).isEmpty();
        assertThat(res.agentic().finalGenerationEvidence()).isNull();
        // Clarification question + independent MISSING notice preserved; NEED_CLARIFICATION slot NOT duplicated in missing notice!
        assertThat(res.answer()).contains("请您确认该订单目前是否已发货或已签收退货？");
        assertThat(res.answer()).contains("以下方面在当前授权文档中未能找到充分依据：退货快递保价费计算方式。");
        assertThat(res.answer()).doesNotContain("未能找到充分依据：个人订单取消退款到账时效");

        // Also cover NEED_CLARIFICATION + FAILED co-existing (with zero grounded slots):
        // Simulate a non-retryable retrieval failure ONLY on s2's query so s2 becomes SlotStatus.FAILED while s1 is NEED_CLARIFICATION.
        var failHarness = new Harness(traceProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stopResult("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"我这笔订单取消后退款多久到账","constraints":[]},
                                         {"id":"q2","question":"保税仓退货清关费","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"个人订单取消退款到账时效","required":true,"queryHints":["订单取消 退款时效"]},
                                  {"slotId":"s2","subQuestionId":"q2","factQuestion":"保税仓退货清关费规则","required":true,"queryHints":["故障子查询 清关费"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stopResult("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"未发货2小时退回，已签收退货质检后3工作日退回。","evidenceIds":["doc-e:v1:c-e1"],"directEvidence":true}],
                         "gaps":[]}
                        """);
            }
            if (sys.contains("充分性审查器")) {
                return stopResult("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"用户未说明订单发货状态","clarificationQuestion":"请您确认该订单目前是否已发货或已签收退货？","missingParams":["订单发货状态"]},
                                  {"slotId":"s2","status":"missing","reason":"检索失败","rewriteHint":""}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stopResult("{\"queries\":[]}");
            }
            if (sys.contains("企业知识库问答助手")) {
                throw new AssertionError("Should not invoke final answer LLM when zero grounded slots exist");
            }
            return stopResult("{}");
        });
        failHarness.seedDoc("doc-e", "refund_only.md", ChunkKind.TEXT, Map.of(
                "c-e1", "未发货订单申请退款后 2 小时内自动原路退回；已签收退货包裹质检通过后 3 个工作日内原路退款。"));
        var failRetrieval = org.mockito.Mockito.spy(failHarness.retrieval);
        org.mockito.Mockito.doAnswer(inv -> {
            RetrieveRequest req = inv.getArgument(0);
            if (req.query() != null && req.query().contains("故障子查询")) {
                throw new com.ragworkbench.error.RagException(
                        "SEARCH_BACKEND_ERROR", "mock retrieval failure",
                        org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, false, Map.of());
            }
            return inv.callRealMethod();
        }).when(failRetrieval).retrieve(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var agenticWithFail = new AgenticRagService(traceProps, failHarness.ragProps, failHarness.repo, failRetrieval, failHarness.gateway, failHarness.verifier);
        var chatWithFail = new ChatService(failHarness.ragProps, failHarness.repo, failRetrieval, failHarness.gateway, failHarness.lock, failHarness.verifier, agenticWithFail);

        var resFail = chatWithFail.ask(new AskRequest("我这笔订单取消后退款多久到账？另外保税仓退货清关费怎么算？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(resFail.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resFail.agentic().failedSlots()).isEqualTo(1);
        assertThat(resFail.agentic().clarification()).isNotNull();
        assertThat(resFail.agentic().clarification().partialAnswerProvided()).isFalse();
        assertThat(resFail.citations()).isEmpty();
        assertThat(resFail.answer()).contains("请您确认该订单目前是否已发货或已签收退货？");
        assertThat(resFail.answer()).contains("部分子查询执行异常未能核实：保税仓退货清关费规则。");
        assertThat(resFail.answer()).doesNotContain("未能找到充分依据：个人订单取消退款到账时效");
    }
}
