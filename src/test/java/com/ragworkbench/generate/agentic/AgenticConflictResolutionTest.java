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
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class AgenticConflictResolutionTest {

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

    private static AgenticProperties defaultProps() {
        return new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 2, 1, 2, 480);
    }

    private static ModelBackend.Result returnPlan() {
        return new ModelBackend.Result("""
                {"needsClarification":false,"clarificationQuestion":"",
                 "subQuestions":[{"id":"q1","question":"商品无理由退货期限是几天","constraints":[]}],
                 "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"无理由退货期限","required":true,"queryHints":["无理由退货 期限 天数"]}]}""", 60, 50);
    }

    private static int findIndex(String userPrompt, String docName) {
        var m = java.util.regex.Pattern.compile("\\[(\\d+)]\\s*《" + java.util.regex.Pattern.quote(docName) + "》").matcher(userPrompt);
        return m.find() ? Integer.parseInt(m.group(1)) : 1;
    }

    @Test
    void resolvableConflictTriggersTargetedRewriteAndPreservesBothCitations() {
        var rewriteCalls = new AtomicInteger();
        var draftCalls = new AtomicInteger();
        String ev7 = AgenticRagService.canonicalEvidenceId("doc-7", 1, "c-7");
        String ev15 = AgenticRagService.canonicalEvidenceId("doc-15", 1, "c-15");
        String evScope = AgenticRagService.canonicalEvidenceId("doc-scope", 1, "c-scope");

        var h = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().size() > 1 ? inv.messages().get(1).content() : "";
            if (sys.contains("深度检索规划器")) return returnPlan();
            if (sys.contains("证据核验草稿生成器")) {
                if (draftCalls.incrementAndGet() == 1 || !user.contains("doc-scope")) {
                    return new ModelBackend.Result("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"规则A不支持15天退货，仅支持7天无理由退货","evidenceIds":["%s"],"directEvidence":true},
                              {"claimId":"c2","slotId":"s1","conclusion":"规则B支持15天无理由退货","evidenceIds":["%s"],"directEvidence":true}
                            ],
                            "gaps":[{"slotId":"s1","reason":"7天与15天退货规则冲突","kind":"conflict","hint":"适用范围 VIP 大促"}]}"""
                            .formatted(ev7, ev15), 120, 80);
                }
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通订单支持7天无理由退货","evidenceIds":["%s","%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"VIP及大促活动订单支持15天无理由退货","evidenceIds":["%s","%s"],"directEvidence":true}
                        ],
                        "gaps":[]}""".formatted(ev7, evScope, ev15, evScope), 140, 90);
            }
            if (sys.contains("充分性审查器")) {
                if (!user.contains("doc-scope")) {
                    return new ModelBackend.Result("""
                            {"slots":[{"slotId":"s1","status":"conflict","reason":"7天与15天存在冲突，需确认适用范围","rewriteHint":"退货期限 适用范围 生效日期 VIP会员 大促"}]}""", 80, 50);
                }
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"已通过适用范围说明消歧","rewriteHint":"","scopeResolved":true}]}""", 80, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCalls.incrementAndGet();
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s1","query":"VIP会员 大促活动 适用范围 生效日期 退货"}]}""", 60, 40);
            }
            int i7 = findIndex(user, "基础售后规则.pdf");
            int i15 = findIndex(user, "活动售后公告.pdf");
            int iScope = findIndex(user, "规则适用范围说明.pdf");
            return new ModelBackend.Result("普通订单支持7天无理由退货[%d][%d]。VIP及大促活动订单支持15天无理由退货[%d][%d]。"
                    .formatted(i7, iScope, i15, iScope), 100, 40);
        });

        h.seedDoc("doc-7", "基础售后规则.pdf", 1, "general", List.of("all"),
                Map.of("c-7", "规则A：商品无理由退货期限为7天，不支持15天退货。"));
        h.seedDoc("doc-15", "活动售后公告.pdf", 1, "general", List.of("all"),
                Map.of("c-15", "规则B：商品无理由退货期限为15天，支持15天无理由退货。"));
        h.seedDoc("doc-scope", "规则适用范围说明.pdf", 1, "general", List.of("all"),
                Map.of("c-scope", "自2026年1月1日生效，适用范围划分：普通订单适用7天无理由退货，VIP会员与大促活动订单适用15天无理由退货。"));

        var resp = h.chat.ask(new AskRequest("无理由退货期限是几天", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(rewriteCalls.get()).isEqualTo(1);
        assertThat(resp.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(resp.agentic().conflictSlots()).isZero();
        assertThat(resp.citations()).extracting(CitationItem::docId).contains("doc-7", "doc-15", "doc-scope");
        assertThat(resp.answer()).contains("7天").contains("15天");
    }

    @Test
    void persistentConflictStopsCleanlyAndListsBothSides() {
        var rewriteCalls = new AtomicInteger();
        String ev7 = AgenticRagService.canonicalEvidenceId("doc-7", 1, "c-7");
        String ev15 = AgenticRagService.canonicalEvidenceId("doc-15", 1, "c-15");

        var h = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) return returnPlan();
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"文档A规定仅支持7天无理由退货","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"文档B规定支持15天无理由退货","evidenceIds":["%s"],"directEvidence":true}
                        ],
                        "gaps":[{"slotId":"s1","reason":"两份文档冲突","kind":"conflict","hint":""}]}"""
                        .formatted(ev7, ev15), 100, 70);
            }
            if (sys.contains("充分性审查器")) {
                int r = rewriteCalls.get();
                String hint = r == 0 ? "退货 生效版本 适用范围" : (r == 1 ? "退货 例外条款 说明" : "");
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"conflict","reason":"仍无消歧依据","rewriteHint":"%s"}]}""".formatted(hint), 80, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                int r = rewriteCalls.incrementAndGet();
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s1","query":"%s"}]}"""
                        .formatted(r == 1 ? "退货 生效版本 适用范围" : "退货 例外条款 补充说明"), 60, 40);
            }
            String user = inv.messages().size() > 1 ? inv.messages().get(1).content() : "";
            int i7 = findIndex(user, "旧版规则.pdf");
            int i15 = findIndex(user, "新版公告.pdf");
            return new ModelBackend.Result("文档A规定仅支持7天无理由退货[%d]。文档B规定支持15天无理由退货[%d]。".formatted(i7, i15), 90, 40);
        });

        h.seedDoc("doc-7", "旧版规则.pdf", 1, "general", List.of("all"),
                Map.of("c-7", "文档A规定商品无理由退货期限仅支持7天。"));
        h.seedDoc("doc-15", "新版公告.pdf", 1, "general", List.of("all"),
                Map.of("c-15", "文档B规定商品无理由退货期限支持15天。"));

        var resp = h.chat.ask(new AskRequest("无理由退货期限是几天", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(rewriteCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(resp.agentic().conflictSlots()).isEqualTo(1);
        assertThat(resp.agentic().terminationReason())
                .isIn("no_new_evidence", "no_substantive_progress", "duplicate_queries", "conflict_detected", "max_rounds_reached");
        assertThat(resp.citations()).hasSize(2);
        assertThat(resp.verification().notice()).contains("冲突");
    }

    @Test
    void missingUserOrderContextTriggersNeedClarification() {
        var rewriteCalls = new AtomicInteger();
        String ev7 = AgenticRagService.canonicalEvidenceId("doc-7", 1, "c-7");
        String ev15 = AgenticRagService.canonicalEvidenceId("doc-15", 1, "c-15");

        var h = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) return returnPlan();
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通订单7天退货","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"VIP订单15天退货","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(ev7, ev15), 100, 70);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"请问您的订单是普通订单还是VIP会员订单？","rewriteHint":""}]}""", 80, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                rewriteCalls.incrementAndGet();
                return new ModelBackend.Result("{\"queries\":[]}", 30, 15);
            }
            return new ModelBackend.Result("不应到达最终生成", 20, 10);
        });

        h.seedDoc("doc-7", "普通规则.pdf", 1, "general", List.of("all"),
                Map.of("c-7", "普通订单支持7天无理由退货。"));
        h.seedDoc("doc-15", "会员规则.pdf", 1, "general", List.of("all"),
                Map.of("c-15", "VIP订单支持15天无理由退货。"));

        var resp = h.chat.ask(new AskRequest("无理由退货期限是几天", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(rewriteCalls.get()).isZero();
        assertThat(resp.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(resp.answer()).contains("普通订单").contains("VIP");
    }

    @Test
    void unauthorizedDisambiguationDocNeverLeaksAndKeepsConflictHonest() {
        String ev7 = AgenticRagService.canonicalEvidenceId("doc-7", 1, "c-7");
        String ev15 = AgenticRagService.canonicalEvidenceId("doc-15", 1, "c-15");

        var h = new Harness(defaultProps(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) return returnPlan();
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"规则A为7天无理由退货","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"规则B为15天无理由退货","evidenceIds":["%s"],"directEvidence":true}
                        ],
                        "gaps":[{"slotId":"s1","reason":"冲突","kind":"conflict","hint":""}]}""".formatted(ev7, ev15), 100, 70);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"conflict","reason":"未找到可见消歧文档","rewriteHint":"机密 内部适用范围 VIP"}]}""", 80, 50);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s1","query":"内部适用范围 VIP 15天 机密"}]}""", 50, 30);
            }
            return new ModelBackend.Result("规则A为7天无理由退货[1]，规则B为15天无理由退货[2]。", 80, 30);
        });

        h.seedDoc("doc-7", "公开规则A.pdf", 1, "general", List.of("all"),
                Map.of("c-7", "规则A规定无理由退货期限为7天。"));
        h.seedDoc("doc-15", "公开规则B.pdf", 1, "general", List.of("all"),
                Map.of("c-15", "规则B规定无理由退货期限为15天。"));
        h.seedDoc("doc-secret", "内部法务消歧.pdf", 1, "legal", List.of("admin"),
                Map.of("c-secret", "机密内部适用范围：VIP 15天退货仅限内测黑卡用户。"));

        var resp = h.chat.ask(new AskRequest("无理由退货期限是几天", false, "employee", "general", null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(resp.citations()).extracting(CitationItem::docId).doesNotContain("doc-secret");
        assertThat(resp.answer()).doesNotContain("内测黑卡");
        assertThat(resp.agentic().conflictSlots()).isEqualTo(1);
    }

    @Test
    void budgetExhaustionAndDuplicateRewriteStopCleanly() {
        String ev7 = AgenticRagService.canonicalEvidenceId("doc-7", 1, "c-7");
        String ev15 = AgenticRagService.canonicalEvidenceId("doc-15", 1, "c-15");
        var tightProps = new AgenticProperties(true, 6, 2, 1, 12, 60_000L, 32_000, 4_000, 2, 1, 2, 480);

        var h = new Harness(tightProps, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) return returnPlan();
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"7天退货","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s1","conclusion":"15天退货","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[{"slotId":"s1","reason":"冲突","kind":"conflict","hint":""}]}""".formatted(ev7, ev15), 80, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"conflict","reason":"冲突","rewriteHint":"退货 适用范围"}]}""", 70, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s1","query":"无理由退货 期限 天数"}]}""", 40, 20);
            }
            return new ModelBackend.Result("存在7天退货[1]和15天退货[2]两种表述。", 60, 30);
        });

        h.seedDoc("doc-7", "规则A.pdf", 1, "general", List.of("all"), Map.of("c-7", "无理由退货期限7天。"));
        h.seedDoc("doc-15", "规则B.pdf", 1, "general", List.of("all"), Map.of("c-15", "无理由退货期限15天。"));

        var resp = h.chat.ask(new AskRequest("无理由退货期限是几天", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        assertThat(resp.agentic().terminationReason())
                .isIn("budget_or_timeout", "duplicate_queries", "max_rounds_reached");
        assertThat(resp.agentic().retrievalsUsed()).isLessThanOrEqualTo(1);
    }
}
