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
 * End-to-end synthetic cross-domain regressions for the semantic-gate mechanism:
 * 1. Weak-binding ambiguity, bounded calculation clamping, low lexical overlap, and local slot irrelevance
 *    deferred to the EXISTING Semantic SCA (no extra LLM calls) across both STRICT and LEAN profiles.
 * 2. Strict fail-closed degradation when SCA rejects, fails, truncates, omits a slot, returns an invalid/mismatched
 *    reference, is skipped on budget exhaustion, or when a slot contains multiple ambiguous claims (no cross-borrowing).
 * 3. Hard-check safety counterexamples (strong attribute misbinding, trailing unsupported number, cross-entity leak,
 *    temporal mismatch, contradicted user premise, slot-irrelevant + unsupported number) NEVER promoted even if SCA affirms.
 */
class AgenticSemanticGateTest {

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

        void seedDoc(String docId, String name, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "md", 1024, "sha-" + docId, 1,
                    DocumentStatus.INDEXED, PipelineType.GENERAL_SECTION, "native", "general_section",
                    1, chunks.size(), 0, null, "general", List.of("all"), now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, ChunkKind.TEXT,
                        entry.getValue(), entry.getValue(), null,
                        List.of(new ChunkPosition(1, List.of(10d, 200d, 20d, 60d), List.of(595d, 842d))),
                        List.of("测试规范"), JsonNullable.undefined(), 20, 1, false,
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

    private static AgenticProperties props(AgenticProperties.VerificationProfile profile) {
        return new AgenticProperties(true, 4, 2, 2, 12, 60_000L, 32_000, 4_000, 1, 4, 4, 480)
                .withVerificationOptions(profile, true);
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
    void weakBindingAndBoundedCalculationConfirmedByExistingScaInBothProfilesWithNoExtraCalls() throws Exception {
        for (var profile : List.of(AgenticProperties.VerificationProfile.STRICT, AgenticProperties.VerificationProfile.LEAN)) {
            // Domain 1: Finance/Contract late fee with split-field cap (5% calculation clamped to 50元)
            var modelCalls = new AtomicInteger();
            var scaUserCaptured = new AtomicReference<String>("");
            var contractHarness = new Harness(props(profile), inv -> {
                modelCalls.incrementAndGet();
                String sys = inv.messages().getFirst().content();
                String user = inv.messages().getLast().content();
                if (sys.contains("深度检索规划器")) {
                    return stop("""
                            {"needsClarification":false,"clarificationQuestion":"",
                             "subQuestions":[{"id":"q1","question":"合同C1欠款2000元滞纳金是多少","constraints":[]}],
                             "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"合同C1欠款2000元滞纳金","required":true,"queryHints":["合同C1 滞纳金 单笔封顶"]}]}
                            """);
                }
                if (sys.contains("草稿生成器")) {
                    String e1 = shortIdForDoc(user, "doc-contract");
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"合同 C1 欠款 2000 元按 5%% 计算滞纳金为 100 元，超过封顶限制，最终滞纳金为 50 元。","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                            """.formatted(e1));
                }
                if (sys.contains("充分性审查器")) {
                    scaUserCaptured.set(user);
                    String e1 = shortIdForDoc(user, "doc-contract");
                    return stop("""
                            {"slots":[{"slotId":"s1","status":"supported","reason":"封顶50元与计算均符原文","evidenceIds":["%s"],"rewriteHint":""}]}
                            """.formatted(e1));
                }
                return stop("合同 C1 欠款 2000 元按 5% 计算滞纳金为 100 元，超过单笔封顶，最终滞纳金为 50 元[C1]。");
            });
            contractHarness.seedDoc("doc-contract", "contract_c1.md", Map.of(
                    "c-1", "### 合同 C1\n- 滞纳金：按欠款金额的 5% 计算，单笔最低 5 元\n- 单笔封顶：50 元"));

            var res = contractHarness.chat.ask(new AskRequest("合同 C1 欠款 2000 元逾期，滞纳金是多少？",
                    false, null, null, null, null, 5, false, ChatMode.DEEP), new CancellationToken());

            assertThat(res.agentic().terminationReason()).as("profile=%s", profile).isEqualTo("all_slots_supported");
            assertThat(res.agentic().coveredSlots()).isEqualTo(1);
            assertThat(res.citations()).extracting(CitationItem::docId).containsExactly("doc-contract");
            assertThat(res.answer()).contains("50");
            // Plan + Draft + SCA + Answer = exactly 4 Agentic model calls (ZERO extra calls!)
            assertThat(res.agentic().modelCalls()).isEqualTo(4);
            assertThat(modelCalls.get()).isEqualTo(4);
            // SCA actually received NEEDS_SEMANTIC_REVIEW and the candidate's evidence in its review view
            JsonNode scaJson = ProviderHttp.read(scaUserCaptured.get());
            assertThat(scaJson.path("slots").get(0).path("deterministic").asText()).isEqualTo("NEEDS_SEMANTIC_REVIEW");
            assertThat(shortIdForDoc(scaUserCaptured.get(), "doc-contract")).isNotNull();

            // Domain 2: IT Ops SLA weak partial bigram collision (故障响应时长 15min vs 排障截止 60min)
            var slaCalls = new AtomicInteger();
            var slaHarness = new Harness(props(profile), inv -> {
                slaCalls.incrementAndGet();
                String sys = inv.messages().getFirst().content();
                String user = inv.messages().getLast().content();
                if (sys.contains("深度检索规划器")) {
                    return stop("""
                            {"needsClarification":false,"clarificationQuestion":"",
                             "subQuestions":[{"id":"q1","question":"节点S1故障解决时长是多少","constraints":[]}],
                             "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                            """);
                }
                if (sys.contains("草稿生成器")) {
                    String e1 = shortIdForDoc(user, "doc-sla");
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"节点 S1 故障解决时长为 60 分钟。","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                            """.formatted(e1));
                }
                if (sys.contains("充分性审查器")) {
                    return stop("""
                            {"slots":[{"slotId":"s1","status":"supported","reason":"排障截止60分钟对应故障解决时长","rewriteHint":""}]}
                            """);
                }
                return stop("节点 S1 故障解决时长为 60 分钟[C1]。");
            });
            slaHarness.seedDoc("doc-sla", "ops_sla.md", Map.of(
                    "c-sla", "### 节点 S1\n- 故障响应时长：15 分钟\n- 排障截止：60 分钟"));

            var slaRes = slaHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                    false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
            assertThat(slaRes.agentic().terminationReason()).as("profile=%s", profile).isEqualTo("all_slots_supported");
            assertThat(slaRes.agentic().coveredSlots()).isEqualTo(1);
            assertThat(slaRes.citations()).extracting(CitationItem::docId).containsExactly("doc-sla");
            assertThat(slaCalls.get()).isEqualTo(4);
        }
    }

    @Test
    void strictLowLexicalAndSlotIrrelevanceConfirmedByScaAndBlockedWhenRejected() throws Exception {
        // Cross-domain HR travel expense paraphrase: zero CJK char overlap with both evidence and slotQuestion
        String evText = "外勤公务差旅下榻须按职级标准核销，特大都市单晚定额 600 元，超额由雇员自负。";
        String slotQ = "外勤公务差旅下榻核销标准";
        String paraphrase = "出差开房报账有顶线，北上广深每夜最多给 600 块，多花部分个人掏腰包。";

        // Confirm directly that STRICT NumericEvidenceVerifier defers (does not deterministically pass) this paraphrase
        var directCheck = NumericEvidenceVerifier.verify(
                paraphrase,
                new AgenticModels.EvidenceEntry("doc-hr:v1:c-hr",
                        new RetrieveHit("c-hr", "doc-hr", "travel_policy.md", 1, ChunkKind.TEXT, evText, null, List.of(), List.of("测试规范"), null),
                        evText, 1),
                "特大都市外勤下榻核销定额多少？", slotQ, true);
        assertThat(directCheck.supported()).isFalse();
        assertThat(directCheck.needsSemanticConfirmation()).isTrue();

        // 1) STRICT mode + clean SCA affirmation -> PROMOTED (no extra Agentic/SCA calls)
        var scaCallsConfirmed = new AtomicInteger();
        var scaUserCaptured = new AtomicReference<String>("");
        var confirmHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"特大都市外勤下榻核销定额多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"%s","required":true,"queryHints":["外勤 公务差旅 下榻 核销"]}]}
                        """.formatted(slotQ));
            }
            if (sys.contains("草稿生成器")) {
                String e1 = shortIdForDoc(user, "doc-hr");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(paraphrase, e1));
            }
            if (sys.contains("充分性审查器")) {
                scaCallsConfirmed.incrementAndGet();
                scaUserCaptured.set(user);
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"语义与金额600元均符合原文","rewriteHint":""}]}
                        """);
            }
            return stop("特大都市外勤下榻每夜最多报销 600 元，超额个人自理[C1]。");
        });
        confirmHarness.seedDoc("doc-hr", "travel_policy.md", Map.of("c-hr", evText));

        var okRes = confirmHarness.chat.ask(new AskRequest("特大都市外勤下榻核销定额多少？",
                false, null, null, null, null, 5, false, ChatMode.DEEP), new CancellationToken());
        assertThat(okRes.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(okRes.agentic().coveredSlots()).isEqualTo(1);
        assertThat(okRes.citations()).extracting(CitationItem::docId).containsExactly("doc-hr");
        assertThat(okRes.agentic().modelCalls()).isEqualTo(4);
        assertThat(scaCallsConfirmed.get()).isEqualTo(1);
        JsonNode scaJson = ProviderHttp.read(scaUserCaptured.get());
        assertThat(scaJson.path("slots").get(0).path("deterministic").asText()).isEqualTo("NEEDS_SEMANTIC_REVIEW");

        // 2) STRICT mode + SCA rejects ("missing") -> REFUSED cleanly
        var rejectHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"特大都市外勤下榻核销定额多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"%s","required":true,"queryHints":["外勤 公务差旅 下榻 核销"]}]}
                        """.formatted(slotQ));
            }
            if (sys.contains("草稿生成器")) {
                String e1 = shortIdForDoc(user, "doc-hr");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(paraphrase, e1));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"missing","reason":"语义不充分","rewriteHint":""}]}
                        """);
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("不应生成");
        });
        rejectHarness.seedDoc("doc-hr", "travel_policy.md", Map.of("c-hr", evText));

        var rejRes = rejectHarness.chat.ask(new AskRequest("特大都市外勤下榻核销定额多少？",
                false, null, null, null, null, 5, false, ChatMode.DEEP), new CancellationToken());
        assertThat(rejRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(rejRes.agentic().coveredSlots()).isZero();
        assertThat(rejRes.citations()).isEmpty();
        assertThat(rejRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("irrelevant_to_slot")
                        && f.reason().contains("semantic_gate_blocked:semantic_sca_not_supported"));
    }

    @Test
    void degradesSafelyWhenScaFailsTruncatesOmitsSlotMismatchesEvidenceOrRunsOutOfBudget() {
        String slaText = "### 节点 S1\n- 故障响应时长：15 分钟\n- 排障截止：60 分钟";
        String weakClaim = "节点 S1 故障解决时长为 60 分钟。";

        // 1) SCA call throws exception -> MUST NOT promote (in BOTH STRICT and LEAN!)
        for (var profile : List.of(AgenticProperties.VerificationProfile.STRICT, AgenticProperties.VerificationProfile.LEAN)) {
            var failHarness = new Harness(props(profile), inv -> {
                String sys = inv.messages().getFirst().content();
                String user = inv.messages().getLast().content();
                if (sys.contains("深度检索规划器")) {
                    return stop("""
                            {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1故障解决时长"}],
                             "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                            """);
                }
                if (sys.contains("草稿生成器")) {
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                            """.formatted(weakClaim, shortIdForDoc(user, "doc-sla")));
                }
                if (sys.contains("充分性审查器")) {
                    throw new RuntimeException("simulated SCA outage");
                }
                if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
                throw new AssertionError("Must not generate answer on SCA failure");
            });
            failHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
            var res = failHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                    false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
            assertThat(res.evidenceLevel()).as("profile=%s", profile).isEqualTo(EvidenceLevel.REFUSED);
            assertThat(res.agentic().coveredSlots()).isZero();
            assertThat(res.agentic().roundTraces().getFirst().verificationFailures())
                    .anyMatch(f -> f.reason().contains("semantic_gate_blocked:semantic_sca_call_failed"));
        }

        // 2) SCA truncated (finishReason="length" on both attempts, even if JSON happens to parse!) -> MUST NOT promote!
        var truncHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1故障解决时长"}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(weakClaim, shortIdForDoc(user, "doc-sla")));
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result(
                        "{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\"}]}",
                        80, 1000, "length", 0L);
            }
            if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
            throw new AssertionError("Must not generate answer on truncated SCA");
        });
        truncHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
        var truncRes = truncHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(truncRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(truncRes.agentic().coveredSlots()).isZero();
        assertThat(truncRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("semantic_gate_blocked:semantic_sca_output_truncated"));

        // 3) SCA omits another slot (s2 omitted while s1 is marked supported) -> incomplete SCA MUST NOT promote deferred s1!
        var omitHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,
                         "subQuestions":[{"id":"q1","question":"节点S1故障解决时长"},{"id":"q2","question":"节点S1备件库位置"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"节点S1备件库位置","required":true,"queryHints":["节点S1 备件库"]}
                         ]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"无备件库信息","kind":"missing","hint":"备件库"}]}
                        """.formatted(weakClaim, shortIdForDoc(user, "doc-sla")));
            }
            if (sys.contains("充分性审查器")) {
                // Intentionally omits s2 on both attempts!
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
            throw new AssertionError("Incomplete SCA omitting a slot must not promote deferred s1");
        });
        omitHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
        var omitRes = omitHarness.chat.ask(new AskRequest("节点 S1 故障解决时长和备件库位置？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(omitRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(omitRes.agentic().coveredSlots()).isZero();
        assertThat(omitRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("semantic_gate_blocked:semantic_sca_incomplete"));

        // 4) SCA returns evidenceIds pointing to a DIFFERENT doc than the candidate's verified evidence -> MUST NOT promote!
        for (String scenario : List.of("wrong", "empty", "scalar", "duplicate")) {
            var mismatchEvHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
                String sys = inv.messages().getFirst().content();
                String user = inv.messages().getLast().content();
                if (sys.contains("深度检索规划器")) {
                    return stop("""
                            {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1故障解决时长"}],
                             "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                            """);
                }
                if (sys.contains("草稿生成器")) {
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                            """.formatted(weakClaim, shortIdForDoc(user, "doc-sla")));
                }
                if (sys.contains("充分性审查器")) {
                    String wrongShort = shortIdForDoc(user, "doc-other");
                    assertThat(wrongShort).isNotNull();
                    String verdict = switch (scenario) {
                        case "empty" -> "\"evidenceIds\":[]";
                        case "scalar" -> "\"claimIds\":\"c1\"";
                        case "duplicate" -> "\"reason\":\"ok\"},{\"slotId\":\"s1\",\"status\":\"supported\"";
                        default -> "\"evidenceIds\":[\"" + wrongShort + "\"]";
                    };
                    return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\"," + verdict + "}]}");
                }
                if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
                throw new AssertionError("SCA citing a different evidence doc must not promote deferred claim");
            });
            mismatchEvHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
            mismatchEvHarness.seedDoc("doc-other", "ops_notes.md", Map.of("c-other", "节点 S1 运维排障 值班表说明文档。"));
            var mismatchEvRes = mismatchEvHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                    false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
            assertThat(mismatchEvRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
            assertThat(mismatchEvRes.agentic().coveredSlots()).isZero();
            assertThat(mismatchEvRes.agentic().roundTraces().getFirst().verificationFailures())
                    .anyMatch(f -> f.reason().contains("semantic_gate_blocked:" + ("wrong".equals(scenario) ? "semantic_sca_claim_or_evidence_mismatch" : "sca_invalid_evidence_ref")));
        }

        // 5) SCA skipped due to tight non-answer token budget (unreviewed) -> MUST NOT promote!
        // Non-answer cap = 6800 - 4000 = 2800: enough for Plan (est ~1400, actual 400) and Draft (est ~1600, actual 2300),
        // leaving only 100 tokens before SCA (est ~1400 -> budget_exhausted at SCA!).
        var tightBudgetProps = new AgenticProperties(true, 4, 2, 2, 12, 60_000L, 6800, 4000, 1, 4, 4, 480)
                .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
        var budgetHarness = new Harness(tightBudgetProps, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1故障解决时长"}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                        """, 200, 200, "stop", 0L);
            }
            if (sys.contains("草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                        """.formatted(weakClaim, shortIdForDoc(user, "doc-sla")), 1100, 1200, "stop", 0L);
            }
            if (sys.contains("充分性审查器")) {
                throw new AssertionError("Budget should be exhausted before SCA runs");
            }
            return stop("{}");
        });
        budgetHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
        var budgetRes = budgetHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                false, null, null, null, null, 5, false, ChatMode.DEEP), new CancellationToken());
        assertThat(budgetRes.agentic().degradedToBasic()).isFalse();
        assertThat(budgetRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(budgetRes.agentic().coveredSlots()).isZero();
        assertThat(budgetRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> f.reason().contains("semantic_gate_blocked:semantic_sca_budget_or_null_response")
                        || f.reason().contains("semantic_gate_blocked:semantic_sca_budget_exhausted"));
    }

    @Test
    void blocksMultiClaimCrossBorrowingAndAllHardCheckSafetyCounterexamplesEvenWhenScaAffirms() {
        String slaText = "### 节点 S1\n- 故障响应时长：15 分钟\n- 排障截止：60 分钟\n- 生效日期：2026-01-01\n"
                + "### 节点 S2\n- 故障响应时长：30 分钟\n- 排障截止：120 分钟";

        // 1) Multi-claim cross-borrowing Case A: c1 (verified) + c2 (deferred weak-binding on doc-park) in same slot
        //    -> ONLY c1 enters verifiedClaims & finalGenerationEvidence; c2 is BLOCKED!
        var answerPromptCaptured = new AtomicReference<String>("");
        var borrowVerifiedHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1运维时效"}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障响应与排障时效","required":true,"queryHints":["节点S1 故障响应时长 排障截止"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eSla = shortIdForDoc(user, "doc-sla");
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"节点 S1 故障响应时长为 15 分钟。","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"节点 S1 故障解决时长为 60 分钟。","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}
                        """.formatted(eSla, eSla));
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            answerPromptCaptured.set(user);
            return stop("节点 S1 故障响应时长为 15 分钟[C1]。");
        });
        borrowVerifiedHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
        var borrowResA = borrowVerifiedHarness.chat.ask(new AskRequest("节点 S1 运维时效是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(borrowResA.agentic().coveredSlots()).isEqualTo(1);
        var verifiedIdsA = borrowResA.agentic().roundTraces().getFirst().verifiedClaims().stream()
                .map(AgenticModels.VerifiedClaimTrace::claimId).toList();
        assertThat(verifiedIdsA).containsExactly("c1");
        assertThat(borrowResA.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> "c2".equals(f.claimId()) && f.reason().contains("ambiguous_multi_claim_slot"));
        assertThat(answerPromptCaptured.get()).doesNotContain("故障解决时长为 60 分钟");

        // 2) Multi-claim cross-borrowing Case B: TWO deferred claims in the same slot -> NEITHER promoted -> REFUSED!
        var twoDeferredHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"subQuestions":[{"id":"q1","question":"节点S1故障解决时长"}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"节点S1故障解决时长","required":true,"queryHints":["节点S1 故障 排障截止"]}]}
                        """);
            }
            if (sys.contains("草稿生成器")) {
                String eSla = shortIdForDoc(user, "doc-sla");
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"节点 S1 故障解决时长为 60 分钟。","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"节点 S1 故障修复时长为 60 分钟。","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}
                        """.formatted(eSla, eSla));
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
            throw new AssertionError("Ambiguous multi-deferred slot must not promote");
        });
        twoDeferredHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
        var twoDefRes = twoDeferredHarness.chat.ask(new AskRequest("节点 S1 故障解决时长是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(twoDefRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(twoDefRes.agentic().coveredSlots()).isZero();

        // 3) Hard-check safety counterexamples: NEVER promoted even when SCA returns clean "supported"!
        record Attack(String name, String userQ, String slotQ, String claim) {}
        var attacks = List.of(
                new Attack("strong_attribute_misbinding",
                        "节点 S1 故障响应时长是多少？", "节点 S1 故障响应时长",
                        "节点 S1 故障响应时长为 60 分钟。"),
                new Attack("weak_binding_plus_trailing_unsupported_number",
                        "节点 S1 故障解决时长是多少？", "节点 S1 故障解决时长",
                        "节点 S1 故障解决时长为 60 分钟，补偿积分 999 分。"),
                new Attack("cross_entity_weak_binding",
                        "节点 S1 故障解决时长是多少？", "节点 S1 故障解决时长",
                        "节点 S1 故障解决时长为 120 分钟。"),
                new Attack("temporal_mismatch",
                        "节点 S1 生效日期是什么时候？", "节点 S1 生效日期",
                        "节点 S1 生效日期为 2025-01-01。"),
                new Attack("contradicted_user_premise",
                        "节点 S1 故障响应时长是 60 分钟吗？", "节点 S1 故障响应时长",
                        "是的，节点 S1 故障响应时长为 60 分钟。"),
                new Attack("slot_irrelevant_with_unsupported_number",
                        "节点 S1 故障响应时长是多少？", "节点 S1 故障响应时长",
                        "巡检备件预算上限为 888 元。")
        );

        for (var profile : List.of(AgenticProperties.VerificationProfile.STRICT, AgenticProperties.VerificationProfile.LEAN)) {
            for (var attack : attacks) {
                var attackHarness = new Harness(props(profile), inv -> {
                    String sys = inv.messages().getFirst().content();
                    String user = inv.messages().getLast().content();
                    if (sys.contains("深度检索规划器")) {
                        return stop("""
                                {"needsClarification":false,"subQuestions":[{"id":"q1","question":"%s"}],
                                 "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"%s","required":true,"queryHints":["节点S1 故障响应时长 排障截止 生效日期"]}]}
                                """.formatted(attack.userQ(), attack.slotQ()));
                    }
                    if (sys.contains("草稿生成器")) {
                        String eSla = shortIdForDoc(user, "doc-sla");
                        return stop("""
                                {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"%s","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}
                                """.formatted(attack.claim(), eSla));
                    }
                    if (sys.contains("充分性审查器")) {
                        // Even an over-optimistic SCA returning supported MUST NOT bypass hard checks!
                        return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"误判放行\",\"rewriteHint\":\"\"}]}");
                    }
                    if (sys.contains("检索缺口改写器")) return stop("{\"queries\":[]}");
                    throw new AssertionError("Hard-check attack " + attack.name() + " must NEVER reach answer generation");
                });
                attackHarness.seedDoc("doc-sla", "ops_sla.md", Map.of("c-sla", slaText));
                var res = attackHarness.chat.ask(new AskRequest(attack.userQ(),
                        false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
                assertThat(res.evidenceLevel())
                        .as("attack=%s profile=%s", attack.name(), profile)
                        .isEqualTo(EvidenceLevel.REFUSED);
                assertThat(res.agentic().coveredSlots())
                        .as("attack=%s profile=%s", attack.name(), profile)
                        .isZero();
                assertThat(res.citations()).isEmpty();
            }
        }
    }
}
