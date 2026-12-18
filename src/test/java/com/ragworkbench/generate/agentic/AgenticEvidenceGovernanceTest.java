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
import com.ragworkbench.generate.agentic.AgenticModels.*;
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

import static org.assertj.core.api.Assertions.*;

/**
 * Offline verification & before-vs-after comparison for:
 * 1. Evidence Pool storage/view decoupling, capacity protection, and multi-slot query merging
 * 2. Zero-LLM keyword sentence-window lossy compression (default 5-sentence window + critical fact/table protection)
 * 3. Multi-round invalid-loop & no-progress governance
 * 4. Citation / bbox / ACL / doc-version consistency
 */
class AgenticEvidenceGovernanceTest {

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
            this.rerank = new RerankClient(mockProps, req -> { throw new AssertionError("offline"); }, meters);
            ModelBackend backend = (invocation, onDelta, cancel) -> {
                cancel.throwIfCancelled();
                var result = backendFn.apply(invocation);
                if (onDelta != null && result != null && result.text() != null) onDelta.accept(result.text());
                return result;
            };
            this.gateway = new ModelGateway(ragProps, limiter, meters, backend);
            this.retrieval = new HybridRetrievalService(repo, store, cache, embed, rerank, gateway, ragProps, json, meters);
            this.verifier = new AnswerVerifier(meters);
            this.agentic = new AgenticRagService(agenticProps, ragProps, repo, retrieval, gateway, verifier);
            this.chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);
        }

        void seedDoc(String docId, String name, int version, String dept, List<String> roles,
                     Map<String, String> chunks, ChunkKind kind) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "pdf", 2048, "sha-" + docId + "-v" + version, version,
                    DocumentStatus.INDEXED, PipelineType.POLICY_CLAUSE, "pdfbox-native", "policy_clause",
                    3, chunks.size(), 0, null, dept, roles, now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var pos = new ChunkPosition(2, List.of(48.5, 512.0, 120.25, 310.75), List.of(595.28, 841.89));
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, kind,
                        entry.getValue(), entry.getValue(), null, List.of(pos),
                        List.of("售后与赔付规范"), JsonNullable.undefined(), Math.max(10, entry.getValue().length() / 4), 1, false,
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
    void answerAtTailOfLongChunkIsPreservedByCompressionWhereasPrefixClipLosesIt() {
        var filler = new StringBuilder();
        for (int i = 1; i <= 22; i++) {
            filler.append("第").append(i).append("段背景介绍：平台致力于提升供应链履约效率，持续优化仓储分拣流程与包装环保标准，常规日用品遵循普通物流时效管理规范。");
        }
        String tailAnswer = "冷链生鲜订单签收后4小时内如发现变质，可凭清晰开箱照片申请全额赔付，单笔退款金额上限为¥5000。但超过4小时未报备或自行二次转运导致化冻的除外，不予赔付。";
        String longChunk = filler + tailAnswer;
        assertThat(longChunk.length()).isGreaterThan(1200);

        // Baseline comparison: legacy fixed prefix clips (700 for Draft / 500 for SCA) COMPLETELY lose the tail answer!
        assertThat(longChunk.substring(0, 700)).doesNotContain("¥5000").doesNotContain("4小时");
        assertThat(longChunk.substring(0, 500)).doesNotContain("¥5000").doesNotContain("4小时");

        var props = AgenticProperties.defaults();
        var hit = new RetrieveHit("c-long", "doc-cold", "冷链赔付手册.pdf", 1, ChunkKind.TEXT,
                longChunk, null, List.of(new ChunkPosition(2, List.of(48.5, 512.0, 120.25, 310.75), List.of(595.28, 841.89))),
                List.of("赔付规则"), new RetrieveScores(0.8, 0.85, 0.82, 0.9, 0.88));
        var entry = new EvidenceEntry("doc-cold:v1:c-long", hit, longChunk, 1);

        var compressed = ContextWindowCompressor.compress(entry, List.of("冷链生鲜变质赔付时限与金额上限是多少"), props, 900);
        assertThat(compressed.compressed()).isTrue();
        assertThat(compressed.text()).contains("4小时", "¥5000", "除外", "不予赔付");
        assertThat(compressed.compressedChars()).isLessThan(compressed.originalChars());
        assertThat(compressed.compressedEstTokens()).isLessThan(compressed.originalEstTokens());
        // Original entry content MUST remain untouched
        assertThat(entry.content()).isEqualTo(longChunk);

        // End-to-end Deep mode verification: Draft & Answer prompts receive tail answer AND citations preserve full original chunk + bbox!
        var capturedDraftPrompt = new AtomicReference<String>();
        String eid = AgenticRagService.canonicalEvidenceId("doc-cold", 1, "c-long");
        var h = new Harness(RagMode.LIVE, props, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"冷链生鲜变质赔付时限与金额上限","constraints":["冷链生鲜"]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"冷链生鲜变质赔付时限与金额上限","required":true,"queryHints":["冷链生鲜 变质 赔付 ¥5000"]}]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                capturedDraftPrompt.set(user);
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"冷链生鲜签收后4小时内变质可申请全额赔付，上限¥5000，超过4小时或二次转运除外","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(eid), 120, 70);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"时限、金额与例外条款均已核实","rewriteHint":""}]}""", 90, 40);
            }
            return new ModelBackend.Result("冷链生鲜订单签收后4小时内如发现变质可申请全额赔付，单笔退款上限为¥5000，超过4小时或自行二次转运的除外不予赔付[1]。", 140, 60);
        });
        h.seedDoc("doc-cold", "冷链赔付手册.pdf", 1, "general", List.of("all"), Map.of("c-long", longChunk), ChunkKind.TEXT);

        var result = h.chat.ask(new AskRequest("冷链生鲜变质赔付时限和金额上限是多少", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        // Draft LLM saw the tail answer despite original chunk being >1200 chars!
        assertThat(capturedDraftPrompt.get()).contains("¥5000", "4小时", "除外");
        assertThat(result.answer()).contains("¥5000", "4小时");
        assertThat(result.agentic().compression()).isNotNull();
        assertThat(result.agentic().compression().entriesCompressed()).isPositive();
        assertThat(result.agentic().compression().compressedChars())
                .isLessThan(result.agentic().compression().originalChars());
        // Citation & RetrieveHit provenance MUST retain full unmodified original chunk & exact PDF bbox!
        assertThat(result.citations()).hasSize(1);
        assertThat(result.citations().getFirst().chunkId()).isEqualTo("c-long");
        assertThat(result.citations().getFirst().docVersion()).isEqualTo(1);
        assertThat(result.citations().getFirst().positions()).singleElement()
                .satisfies(p -> assertThat(p.page()).isEqualTo(2));
        assertThat(h.repo.chunk("c-long").orElseThrow().content()).isEqualTo(longChunk);

        System.out.printf("[CMP-TailAnswer] origChars=%d compChars=%d origEstTok=%d compEstTok=%d legacy700HasAnswer=false newCompressorHasAnswer=true%n",
                compressed.originalChars(), compressed.compressedChars(),
                compressed.originalEstTokens(), compressed.compressedEstTokens());
    }

    @Test
    void multipleSlotsSharingSameQueryAndSameEvidenceKeepAllSlotLinksWithoutDuplicateRetrieval() {
        String eid = AgenticRagService.canonicalEvidenceId("doc-shared", 1, "c-shared");
        var capturedDraftPrompt = new AtomicReference<String>();
        var h = new Harness(RagMode.LIVE, AgenticProperties.defaults(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                // Two distinct slots intentionally share the EXACT SAME query hint!
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"保修年限是几年","constraints":[]},
                           {"id":"q2","question":"保修是否包含上门费","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"整机保修年限","required":true,"queryHints":["VX-900 保修政策"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"保修期间上门费承担方","required":true,"queryHints":["VX-900 保修政策"]}
                         ]}""", 100, 80);
            }
            if (sys.contains("证据核验草稿生成器")) {
                capturedDraftPrompt.set(inv.messages().getLast().content());
                return new ModelBackend.Result("""
                        {"claims":[
                           {"claimId":"c1","slotId":"s1","conclusion":"VX-900 整机免费保修3年","evidenceIds":["%s"],"directEvidence":true},
                           {"claimId":"c2","slotId":"s2","conclusion":"保修期内上门检测费与人工费全免","evidenceIds":["%s"],"directEvidence":true}
                         ],"gaps":[]}""".formatted(eid, eid), 140, 80);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"ok","rewriteHint":""}
                        ]}""", 90, 50);
            }
            return new ModelBackend.Result("VX-900 整机免费保修3年[1]。保修期内上门检测费与人工费全免[1]。", 120, 45);
        });
        h.seedDoc("doc-shared", "VX-900保修卡.pdf", 1, "general", List.of("all"),
                Map.of("c-shared", "VX-900 保修政策：整机免费保修3年，保修期内上门检测费与人工费全免。"), ChunkKind.TEXT);

        var result = h.chat.ask(new AskRequest("VX-900保修几年以及上门费谁承担", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());

        // Same query across 2 slots must execute only 1 retrieval (merged batch dedup) AND bind BOTH s1 & s2!
        assertThat(result.agentic().retrievalsUsed()).isEqualTo(1);
        assertThat(result.agentic().coveredSlots()).isEqualTo(2);
        assertThat(capturedDraftPrompt.get()).contains("\"slotId\":\"s1\"", "\"slotId\":\"s2\"");
        // Evidence entry carries both slotIds and final citations deduplicate to 1 source
        assertThat(result.citations()).hasSize(1);
        assertThat(result.citations().getFirst().chunkId()).isEqualTo("c-shared");
    }

    @Test
    void overlappingKeywordWindowsMergeInOriginalOrderAndProtectTablesNegationsAndNoHitFallback() {
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480,
                48, 16, 20, 12, 4, true, 120, 2, 900, 2);

        // 1. Overlapping windows: 12 sentences (~1080 chars), hits at index 4 and 6 -> [2..6] union [4..8] = single [2..8] in order!
        var sb = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i == 4) sb.append("第4句核心规则：企业采购发票需在每月25日前提交财务审核，逾期将顺延至次月结算周期处理。");
            else if (i == 6) sb.append("第6句补充规则：电子发票与纸质发票均需附带采购审批单编号及项目归属部门代码。");
            else sb.append("第").append(i).append("句常规行政与供应链背景说明文字用于拉长测试切片长度并验证多窗口合并去重与原文顺序保持规范要求。");
        }
        var hit = new RetrieveHit("c-win", "doc-inv", "发票制度.pdf", 1, ChunkKind.TEXT, sb.toString(), null,
                List.of(), List.of(), new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        var compressed = ContextWindowCompressor.compress(new EvidenceEntry("doc-inv:v1:c-win", hit, sb.toString(), 1),
                List.of("企业采购发票 电子发票 提交财务"), props, 480);
        assertThat(compressed.compressed()).isTrue();
        assertThat(compressed.retainedSentenceIndices()).containsExactly(2, 3, 4, 5, 6, 7, 8);
        assertThat(compressed.text().indexOf("第2句")).isLessThan(compressed.text().indexOf("第4句"));
        assertThat(compressed.text().indexOf("第4句")).isLessThan(compressed.text().indexOf("第6句"));
        assertThat(compressed.text().indexOf("第6句")).isLessThan(compressed.text().indexOf("第8句"));
        // Merged contiguous window must NOT duplicate overlapping sentences 4, 5, 6
        assertThat(compressed.text().split("第5句", -1).length - 1).isEqualTo(1);

        // 2. Table protection: Markdown table is preserved intact without sentence splitting
        String tableContent = "| 档位 | 年费 | 免费次数 | 例外条款 |\n"
                + "| --- | --- | --- | --- |\n"
                + "| 银卡 | ¥200 | 3次/年 | 不含偏远地区 |\n"
                + "| 金卡 | ¥600 | 12次/年 | 定制大件商品除外 |\n"
                + "| 黑金 | ¥1800 | 不限次 | 严禁商业代购转卖 |";
        var tableHit = new RetrieveHit("c-tbl", "doc-vip", "会员表.pdf", 1, ChunkKind.TABLE, tableContent, null,
                List.of(), List.of(), new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        var tableComp = ContextWindowCompressor.compress(new EvidenceEntry("doc-vip:v1:c-tbl", tableHit, tableContent, 1),
                List.of("金卡年费"), props, 300);
        assertThat(tableComp.tableProtected()).isTrue();
        assertThat(tableComp.text()).contains("| 档位 | 年费 |", "| --- |", "| 金卡 | ¥600 |");

        // 3. Negation & exception clause adjacent to hit is protected even when windowRadius == 0!
        var zeroRadiusProps = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480,
                48, 16, 20, 12, 4, true, 100, 0, 220, 2);
        String policy = "前导说明段落用于拉长总文本长度超过最小压缩阈值并包含无关历史修订记录信息。"
                + "另一段无关说明描述组织架构变更和内部办公流程细节。"
                + "标准商品支持7天无理由退货。"
                + "但生鲜、定制及已拆封软件除外，不予退货且需扣除¥30物流费。"
                + "尾段补充说明客服工作时间为工作日早九点至晚六点。";
        var polHit = new RetrieveHit("c-neg", "doc-neg", "退货.pdf", 1, ChunkKind.TEXT, policy, null,
                List.of(), List.of(), new RetrieveScores(0.8, 0.8, 0.8, 0.8, 0.8));
        var negComp = ContextWindowCompressor.compress(new EvidenceEntry("doc-neg:v1:c-neg", polHit, policy, 1),
                List.of("7天无理由退货"), zeroRadiusProps, 220);
        assertThat(negComp.text()).contains("7天无理由退货", "除外", "不予退货", "¥30");

        // 4. Safe fallback when NO keyword matches at all: retains head + protected fact/exception + tail (NOT blind prefix!)
        String noHitText = "第一章总则：本办法规范公司差旅报销审批。"
                + "常规文字填充段落一介绍日常行政考勤打卡说明与办公用品领用注意事项。"
                + "常规文字填充段落二介绍会议室预约与访客登记管理规定。"
                + "常规文字填充段落三介绍内部内网账号安全与密码轮换周期要求。"
                + "特例条款：2026年1月1日起高风险地区出差补贴上限¥800/天，未经总监审批不得报销。";
        var noHitComp = ContextWindowCompressor.compress(
                new EvidenceEntry("doc-fb:v1:c-fb", new RetrieveHit("c-fb", "doc-fb", "差旅.pdf", 1, ChunkKind.TEXT, noHitText,
                        null, List.of(), List.of(), new RetrieveScores(0.5, 0.5, 0.5, 0.5, 0.5)), noHitText, 1),
                List.of("完全无关的量子力学词汇"), zeroRadiusProps, 160);
        assertThat(noHitComp.text()).contains("第一章总则", "¥800", "不得报销");
    }

    @Test
    void multiRoundNoProgressGovernancePreservesSingleRoundRecoveryAndStopsEarlyOnRepeatedStagnation() {
        // Case A: Single unproductive rewrite round does NOT prematurely abort; Round 2 rewrite rescues the missing slot!
        String evA = AgenticRagService.canonicalEvidenceId("doc-a", 1, "c-a");
        String evB = AgenticRagService.canonicalEvidenceId("doc-b", 1, "c-b");
        var rewriteCallsA = new AtomicInteger();
        var propsA = new AgenticProperties(true, 6, 4, 3, 12, 60_000L, 32_000, 4_000, 1, 1, 2, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2);
        var hA = new Harness(RagMode.LIVE, propsA, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"A规则"},{"id":"q2","question":"B规则"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"延保费用","required":true,"queryHints":["未知代号ZZZ1"]}
                         ]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                String user = inv.messages().getLast().content();
                if (user.contains("延保年费600元")) {
                    return new ModelBackend.Result("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"标准保修2年","evidenceIds":["%s"],"directEvidence":true},
                              {"claimId":"c2","slotId":"s2","conclusion":"延保年费600元","evidenceIds":["%s"],"directEvidence":true}
                            ],"gaps":[]}""".formatted(evA, evB), 120, 70);
                }
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"标准保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"缺少延保费用","kind":"missing","hint":"延保费用"}]}""".formatted(evA), 100, 60);
            }
            if (sys.contains("充分性审查器")) {
                String user = inv.messages().getLast().content();
                if (user.contains("延保年费600元")) {
                    return new ModelBackend.Result("""
                            {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                                      {"slotId":"s2","status":"supported","reason":"ok","rewriteHint":""}]}""", 80, 40);
                }
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                                  {"slotId":"s2","status":"missing","reason":"缺延保费用","rewriteHint":"延保费用"}]}""", 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                int c = rewriteCallsA.incrementAndGet();
                if (c == 1) {
                    // Round 1 rewrite tries an unlucky angle that hits only existing noise -> 0 new missing-slot links!
                    return new ModelBackend.Result("""
                            {"queries":[{"slotId":"s2","query":"未知代号ZZZ2 归档"}]}""", 60, 30);
                }
                // Round 2 rewrite sees attemptedQueries failure and switches to the right angle!
                assertThat(inv.messages().getLast().content()).contains("attemptedQueries");
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s2","query":"延保年费 600元 付费方案"}]}""", 60, 30);
            }
            return new ModelBackend.Result("标准保修2年[1]。延保年费600元[2]。", 100, 40);
        });
        hA.seedDoc("doc-a", "保修.pdf", 1, "general", List.of("all"), Map.of("c-a", "标准保修年限为2年。"), ChunkKind.TEXT);
        hA.seedDoc("doc-noise", "归档.pdf", 1, "general", List.of("all"), Map.of("c-n", "未知代号ZZZ1 未知代号ZZZ2 归档目录。"), ChunkKind.TEXT);
        hA.seedDoc("doc-b", "延保.pdf", 1, "general", List.of("all"), Map.of("c-b", "延保付费方案：延保年费600元。"), ChunkKind.TEXT);

        var resA = hA.chat.ask(new AskRequest("保修年限和延保费用分别是多少", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());
        assertThat(rewriteCallsA.get()).isEqualTo(2);
        assertThat(resA.agentic().coveredSlots()).isEqualTo(2);
        assertThat(resA.agentic().terminationReason()).isEqualTo("all_slots_supported");

        // Case B: Consecutive 2 rounds with NO substantive progress terminate EARLY (maxRounds=5 -> stops at round 2!)
        var rewriteCallsB = new AtomicInteger();
        var propsB = new AgenticProperties(true, 6, 5, 3, 20, 60_000L, 32_000, 4_000, 1, 1, 2, 480,
                48, 16, 20, 12, 4, true, 500, 2, 900, 2);
        var hB = new Harness(RagMode.LIVE, propsB, inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"保修年限"},{"id":"q2","question":"不存在的火星配送费"}],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"保修年限","required":true,"queryHints":["保修年限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"火星配送费标准","required":true,"queryHints":["火星配送费"]}
                         ]}""", 80, 60);
            }
            if (sys.contains("证据核验草稿生成器")) {
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"标准保修2年","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s2","reason":"未找到火星配送费","kind":"missing","hint":"火星配送费"}]}""".formatted(evA), 100, 60);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""},
                                  {"slotId":"s2","status":"missing","reason":"无证据","rewriteHint":"火星运费"}]}""", 80, 40);
            }
            if (sys.contains("检索缺口改写器")) {
                int c = rewriteCallsB.incrementAndGet();
                return new ModelBackend.Result("""
                        {"queries":[{"slotId":"s2","query":"外星物流 航线费用 轮次%d"}]}""".formatted(c), 60, 30);
            }
            return new ModelBackend.Result("标准保修2年[1]。", 80, 30);
        });
        hB.seedDoc("doc-a", "保修.pdf", 1, "general", List.of("all"), Map.of("c-a", "标准保修年限为2年。"), ChunkKind.TEXT);

        var resB = hB.chat.ask(new AskRequest("保修年限和火星配送费是多少", false, null, null, null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());
        assertThat(rewriteCallsB.get()).isEqualTo(2); // Stopped after maxNoProgressRounds=2 instead of burning all 5 rounds!
        assertThat(resB.agentic().rounds()).isEqualTo(2);
        assertThat(resB.agentic().terminationReason()).isIn("no_new_evidence", "no_substantive_progress");
        // Partial answer with honest disclosure of missing slot — NEVER fabricates missing slot!
        assertThat(resB.answer()).contains("保修2年").contains("未能找到充分依据");
        assertThat(resB.verification().degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);

        System.out.printf("[CMP-LoopGovernance] maxRounds=5 stoppedAtRound=%d retrievalsUsed=%d termination=%s%n",
                resB.agentic().rounds(), resB.agentic().retrievalsUsed(), resB.agentic().terminationReason());
    }

    @Test
    void evidencePoolCapacityProtectsCitedAndTableEntriesAndMidFlightRevocationFailsClosed() {
        // 1. Evidence pool capacity management (maxEvidencePoolSize=4) protects cited & table entries
        var props = new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480,
                4, 16, 20, 12, 4, true, 500, 2, 900, 2);
        var state = new AgenticState("q", "q", new RetrievalFilters(null, null, null), null, List.of());
        var cited = entry("doc:v1:cited", ChunkKind.TEXT, 0.20, "已引用关键文本", 1);
        cited.addClaimId("c1");
        var table = entry("doc:v1:table", ChunkKind.TABLE, 0.25, "| A | B |\n| --- | --- |\n| 1 | 2 |", 1);
        var low1 = entry("doc:v1:low1", ChunkKind.TEXT, 0.10, "低分噪声1", 1);
        var low2 = entry("doc:v1:low2", ChunkKind.TEXT, 0.40, "中等文本2", 1);
        var highNew = entry("doc:v1:high", ChunkKind.TEXT, 0.95, "高分新证", 2);

        state.claims().add(new DraftClaim("c1", "s1", "结论", List.of(cited.evidenceId()), true));
        assertThat(EvidenceViewSelector.admitIntoPool(state, cited, props)).isTrue();
        assertThat(EvidenceViewSelector.admitIntoPool(state, table, props)).isTrue();
        assertThat(EvidenceViewSelector.admitIntoPool(state, low1, props)).isTrue();
        assertThat(EvidenceViewSelector.admitIntoPool(state, low2, props)).isTrue();
        assertThat(EvidenceViewSelector.admitIntoPool(state, highNew, props)).isTrue();

        assertThat(state.evidencePool()).hasSize(4);
        assertThat(state.evidencePool().keySet()).contains(cited.evidenceId(), table.evidenceId(), highNew.evidenceId());
        assertThat(state.evidencePool().keySet()).doesNotContain(low1.evidenceId());

        // 2. Mid-flight ACL revocation / version bump fails closed and never leaks revoked content
        String secEid = AgenticRagService.canonicalEvidenceId("doc-sec", 1, "c-sec");
        var hRef = new AtomicReference<Harness>();
        var h = new Harness(RagMode.LIVE, AgenticProperties.defaults(), inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return new ModelBackend.Result("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"内部返点比例"}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"内部返点比例","required":true,"queryHints":["内部返点比例"]}]}""", 60, 50);
            }
            if (sys.contains("证据核验草稿生成器")) {
                // Simulate mid-flight ACL revocation right after retrieval before SCA/Answer!
                var cur = hRef.get().repo.document("doc-sec").orElseThrow();
                var revoked = new DocumentItem(cur.id(), cur.name(), cur.ext(), cur.bytes(), cur.sha256(), cur.version() + 1,
                        cur.status(), cur.pipelineType(), cur.parser(), cur.chunker(), cur.pageCount(), cur.chunkCount(),
                        cur.needsReviewCount(), cur.errorMsg(), "executive", List.of("ceo"), cur.createdAt(), System.currentTimeMillis());
                hRef.get().repo.saveDocument(revoked);
                return new ModelBackend.Result("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"内部返点比例为12%%","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(secEid), 80, 50);
            }
            if (sys.contains("充分性审查器")) {
                return new ModelBackend.Result("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"ok","rewriteHint":""}]}""", 50, 30);
            }
            if (sys.contains("检索缺口改写器")) {
                return new ModelBackend.Result("{\"queries\":[]}", 30, 20);
            }
            return new ModelBackend.Result("内部返点比例为12%[1]。", 60, 30);
        });
        hRef.set(h);
        h.seedDoc("doc-sec", "返点.pdf", 1, "sales", List.of("sales"), Map.of("c-sec", "内部返点比例为12%。"), ChunkKind.TEXT);

        var revokedResult = h.chat.ask(new AskRequest("内部返点比例是多少", false, "sales", "sales", null, null, 5, true, ChatMode.DEEP),
                new CancellationToken());
        // Mid-flight version bump & role revocation purged the evidence pool before answer emission -> clean REFUSED!
        assertThat(revokedResult.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(revokedResult.answer()).isEqualTo(AnswerVerifier.REFUSAL);
        assertThat(revokedResult.citations()).isEmpty();
    }

    private static EvidenceEntry entry(String eid, ChunkKind kind, double score, String content, int round) {
        var hit = new RetrieveHit(eid, "doc", "doc.pdf", 1, kind, content, null, List.of(), List.of(),
                new RetrieveScores(score, score, score, score, score));
        return new EvidenceEntry(eid, hit, content, round);
    }
}
