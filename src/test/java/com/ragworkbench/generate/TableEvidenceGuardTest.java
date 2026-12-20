package com.ragworkbench.generate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.generate.agentic.AgenticRagService;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.RetrievalOptions;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase3Fixtures.properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Offline synthetic regressions for partial-table scope qualification and global extremum/ranking protection
 * across basic (ask + SSE) and deep (ask + SSE + verified-claim fallback), without falsely penalizing
 * normal row lookups, non-table documents, rule thresholds, or local comparisons.
 */
class TableEvidenceGuardTest {

    private static final String PARTIAL_TABLE_SNIPPET = """
            | SKU | 商品名称 | 日常价 | 618价 | 保修月数 | 单笔最高赔付 |
            | --- | --- | --- | --- | --- | --- |
            | SKU-BT01 | 蓝牙耳机 Pro | 299 | 249 | 12 | 50 |
            | SKU-KB02 | 机械键盘 K87 | 499 | 399 | 24 | 50 |""";

    @Test
    void classifiesGlobalTableExtremumQueriesWithoutFalsePositivesOnLookupsThresholdsOrLocalComparisons() {
        // Explicit global extremum / ranking queries MUST trigger (including bare "以上/以下/相比/对比")
        for (String globalQ : List.of(
                "价格表里最贵的商品是哪款？",
                "全表销量排名第一的是谁？",
                "所有商品中保修期最长的是哪款？",
                "表格中单价最低的是哪一项？",
                "哪款商品最便宜？",
                "全表最低价是多少？",
                "排名前3的型号是什么？",
                "Top 3 价格最高的商品是什么？",
                "价格100元以上的商品中哪款最贵？",
                "价格100元以下的商品中哪款最便宜？",
                "与其他商品相比，哪款最贵？",
                "与其余型号对比，哪款单价最低？",
                "在当前检索到的两行中，甲全表排名第一",
                "对比 SKU-BT01 和 SKU-KB02，全表最贵的是谁？")) {
            assertThat(TableEvidenceGuard.isGlobalTableExtremumQuery(globalQ))
                    .as("Should detect global extremum/ranking: %s", globalQ)
                    .isTrue();
            assertThat(TableEvidenceGuard.isGlobalTableExtremumAssertion(globalQ))
                    .as("Unified query/assertion check should match: %s", globalQ)
                    .isTrue();
        }

        // Normal row lookups, rule/schema thresholds (no field whitelist), local comparisons, and local rankings MUST NOT trigger
        for (String safeQ : List.of(
                "SKU-KB02 的日常价和 618 价是多少？",
                "编号 P-01 的活动价是多少？",
                "单笔最高赔付是多少元？",
                "表格中 SKU-BT01 的单笔最高赔付是多少？",
                "表格中 SKU-BT01 的最大承重是多少？",
                "最高承重 50kg 的型号单价是多少？",
                "SKU-BT01 的单笔最高赔付为 50 元。",
                "最长租期和最高封顶分别是多少？",
                "对比 SKU-BT01 和 SKU-KB02，哪款更贵？",
                "对比蓝牙耳机 Pro 和机械键盘 K87，哪款最贵？",
                "SKU-BT01 和 SKU-KB02 哪个价格最高？",
                "这两款商品中哪个最便宜？",
                "在当前检索到的表格片段里，价格最高的是哪款？",
                "只对当前检索到的这两行排名",
                "在当前检索到的两行中，甲排名第一",
                "SKU-BT01 与 SKU-KB02 相比，SKU-KB02 排名第一。")) {
            assertThat(TableEvidenceGuard.isGlobalTableExtremumQuery(safeQ))
                    .as("Should NOT false-positive on query: %s", safeQ)
                    .isFalse();
            assertThat(TableEvidenceGuard.isGlobalTableExtremumAssertion(safeQ))
                    .as("Should NOT false-positive on assertion: %s", safeQ)
                    .isFalse();
        }

        // Structural markdown header awareness: domain column header recognized without hardcoded whitelist
        var customTable = hit("t-motor", "doc-motor", "motors.xlsx", ChunkKind.TABLE,
                "| 型号 | 最高转速 |\n| --- | --- |\n| M-1 | 3000rpm |");
        var headers = TableEvidenceGuard.extractTableHeaders(List.of(customTable));
        assertThat(headers).contains("最高转速");
        assertThat(TableEvidenceGuard.isGlobalTableExtremumQuery("表格中 M-1 的最高转速是多少？", headers)).isFalse();
        assertThat(TableEvidenceGuard.isGlobalTableExtremumQuery("全表哪个型号的最高转速最高？", headers)).isTrue();
    }

    @Test
    void localRankingOnRetrievedRowsPassesInBasicAndDeepWithoutBeingBlocked() {
        var repo = new MockRepository(JSON);
        repo.insertDocument(tableDoc("doc-price", "pricing.xlsx"));
        var tableHit = hit("t1", "doc-price", "pricing.xlsx", ChunkKind.TABLE, PARTIAL_TABLE_SNIPPET);
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any()))
                .thenAnswer(call -> debugResult(call.<RetrieveRequest>getArgument(0).query(), List.of(tableHit)));

        String localRankAnswer = "在当前检索到的两行中，机械键盘 K87 排名第一[1]。";
        var gateway = mock(ModelGateway.class);
        when(gateway.complete(any(GatewayRequest.class), any())).thenReturn(localRankAnswer);
        var chat = new ChatService(properties(RagMode.MOCK), repo, retrieve, gateway,
                new MockDistributedLock(), new AnswerVerifier(new SimpleMeterRegistry()));

        var basicRes = chat.ask(new AskRequest("只对当前检索到的这两行排名", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(basicRes.answer()).contains("机械键盘 K87 排名第一[1]").contains(TableEvidenceGuard.PARTIAL_TABLE_SCOPE_NOTE);
        assertThat(basicRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(basicRes.citations()).hasSize(1);
        assertThat(basicRes.verification().gates().g2Citation()).isEqualTo(GateResult.PASS);

        var deepHarness = new DeepHarness(inv -> {
            String sys = inv.messages().getFirst().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"只对当前检索到的这两行排名","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"只对当前检索到的这两行排名","required":true,"queryHints":["蓝牙耳机 Pro 机械键盘 K87"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"在当前检索到的两行中，机械键盘 K87 排名第一，618价399元","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}""");
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"局部两行排名已核实\",\"rewriteHint\":\"\"}]}");
            }
            return stop("在当前检索到的两行中，机械键盘 K87 排名第一，618价399元[C1]。");
        });
        deepHarness.seedDoc("doc-price", "pricing.xlsx", ChunkKind.TABLE, Map.of("t1", PARTIAL_TABLE_SNIPPET));

        var deepRes = deepHarness.chat.ask(new AskRequest("只对当前检索到的这两行排名",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(deepRes.answer()).contains("在当前检索到的两行中，机械键盘 K87 排名第一").contains("[1]");
        assertThat(deepRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(deepRes.citations()).extracting(CitationItem::docId).containsExactly("doc-price");
    }

    @Test
    void mixedQueryPreservesRowAnswerReindexesSurvivingCitationAndNeverLeaksOverBasicSse() {
        var repo = new MockRepository(JSON);
        repo.insertDocument(tableDoc("doc-yi", "yi.xlsx"));
        repo.insertDocument(tableDoc("doc-jia", "jia.xlsx"));
        // Intentionally put doc-yi at [1] (dropped global claim) and doc-jia at [2] (kept row claim)
        // to prove re-indexing maps [2] -> [1] and binds the sole surviving CitationItem to doc-jia!
        var hitYi = hit("t-yi", "doc-yi", "yi.xlsx", ChunkKind.TABLE,
                "| 商品 | 单价 |\n| --- | --- |\n| 乙 | 399 |");
        var hitJia = hit("t-jia", "doc-jia", "jia.xlsx", ChunkKind.TABLE,
                "| 商品 | 单价 |\n| --- | --- |\n| 甲 | 249 |");

        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any()))
                .thenAnswer(call -> debugResult(call.<RetrieveRequest>getArgument(0).query(), List.of(hitYi, hitJia)));

        String twoSentenceOutput = "全表最贵的是乙，单价399元[1]。甲的单价是249元[2]。";
        String oneSentenceCommaOutput = "甲的单价是249元，另外全表最贵的是乙[2]。";

        var gateway = mock(ModelGateway.class);
        when(gateway.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
            String prompt = call.<GatewayRequest>getArgument(0).messages().getLast().content();
            return prompt.contains("另外") ? twoSentenceOutput : oneSentenceCommaOutput;
        });
        when(gateway.stream(any(GatewayRequest.class), any(), any())).thenAnswer(call -> {
            Consumer<String> onDelta = call.getArgument(1);
            onDelta.accept("全表最贵的是乙，单价399元[1]。");
            onDelta.accept("甲的单价是249元[2]。");
            return twoSentenceOutput;
        });

        var chat = new ChatService(properties(RagMode.MOCK), repo, retrieve, gateway,
                new MockDistributedLock(), new AnswerVerifier(new SimpleMeterRegistry()));

        // 1) Mixed query ("另外") with reversed source order [1]=yi(dropped), [2]=jia(kept -> re-indexed to [1])
        var askRes = chat.ask(new AskRequest("甲的单价是多少，另外全表最贵的是谁？",
                false, "reader", "ops", null, null, 5, false), new CancellationToken());
        assertThat(askRes.answer()).contains("甲的单价是249元[1]。");
        assertThat(askRes.answer()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(askRes.answer()).doesNotContain("全表最贵的是乙").doesNotContain("[2]");
        assertThat(askRes.citations()).hasSize(1);
        assertThat(askRes.citations().getFirst().index()).isEqualTo(1);
        assertThat(askRes.citations().getFirst().docId()).isEqualTo("doc-jia");
        assertThat(askRes.citations().getFirst().chunkId()).isEqualTo("t-jia");
        assertThat(askRes.verification().degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);
        assertThat(askRes.verification().notice()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);

        // 2) Mixed query with bare comma (no "另外") and single-sentence comma output preserves row clause & re-indexes
        var commaRes = chat.ask(new AskRequest("甲的单价是多少，全表最贵的是谁？",
                false, "reader", "ops", null, null, 5, false), new CancellationToken());
        assertThat(commaRes.answer()).contains("甲的单价是249元[1]。");
        assertThat(commaRes.answer()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(commaRes.answer()).doesNotContain("全表最贵的是乙").doesNotContain("[2]");
        assertThat(commaRes.citations()).singleElement().satisfies(c -> {
            assertThat(c.index()).isEqualTo(1);
            assertThat(c.docId()).isEqualTo("doc-jia");
        });

        // 3) Basic SSE /stream: zero misleading global tokens leaked before verification; sole citation re-indexed to doc-jia
        String sid = chat.createSession("mixed-sse", null).sessionId();
        var events = new ArrayList<ChatEvent>();
        chat.stream(new ChatRequest(sid, "甲的单价是多少，另外全表最贵的是谁？", null, false, false, "reader", "ops", null, null),
                events::add, new CancellationToken());
        String streamed = events.stream()
                .filter(ChatEvent.Token.class::isInstance)
                .map(e -> ((ChatEvent.Token) e).delta())
                .collect(Collectors.joining());
        assertThat(streamed).contains("甲的单价是249元[1]。").contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(streamed).doesNotContain("全表最贵的是乙").doesNotContain("[2]");
        assertThat(events).filteredOn(ChatEvent.Citations.class::isInstance).singleElement().satisfies(ev -> {
            var items = ((ChatEvent.Citations) ev).items();
            assertThat(items).hasSize(1);
            assertThat(items.getFirst().index()).isEqualTo(1);
            assertThat(items.getFirst().docId()).isEqualTo("doc-jia");
            assertThat(items.getFirst().chunkId()).isEqualTo("t-jia");
        });

        // 4) Direct TableEvidenceGuard.apply check on multi-source single-sentence mixed output [1][2]
        //    proving matching-index selection keeps only doc-jia ([2] -> re-indexed to [1]) and drops doc-yi ([1]).
        var directMixed = TableEvidenceGuard.apply(
                "甲的单价是多少，另外全表最贵的是谁？",
                List.of(new CitationParser.CitedSentence("甲的单价是249元，另外全表最贵的是乙", List.of(1, 2), "。")),
                List.of(hitYi, hitJia));
        assertThat(directMixed.blockedAny()).isTrue();
        assertThat(directMixed.fullStatsRequired()).isTrue();
        assertThat(directMixed.sentences()).singleElement().satisfies(s -> {
            assertThat(s.text()).isEqualTo("甲的单价是249元");
            assertThat(s.indices()).containsExactly(1);
        });
        assertThat(directMixed.sources()).extracting(RetrieveHit::docId).containsExactly("doc-jia");
        assertThat(directMixed.keptOriginalSourceIndices()).containsExactly(2);
    }

    @Test
    void deepMixedQueryKeepsFullTableNoticeAfterScaDropAndIgnoresStaleHistoricalFailures() {
        // 1) DEEP mixed query: s1 ("甲的单价") backed by TEXT doc PASSES SCA; s2 ("全表最贵的是谁") backed by TABLE is DROPPED in SCA.
        //    Final answer has ONLY TEXT source for s1, yet MUST keep FULL_TABLE_STATS_REQUIRED for dropped s2 (both /ask and SSE).
        var mixedDeep = new DeepHarness(inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"甲的单价是多少","constraints":[]},
                           {"id":"q2","question":"全表最贵的是谁","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"甲的单价是多少","required":true,"queryHints":["甲 单价"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"全表最贵的是谁","required":true,"queryHints":["商品 单价 价格表"]}
                         ]}""");
            }
            if (sys.contains("草稿生成器")) {
                String eText = shortIdForDoc(user, "doc-jia-spec");
                String eTable = shortIdForDoc(user, "doc-price-table");
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"甲的单价为249元","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"全表最贵的是乙，单价399元","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(eText, eTable));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"甲的单价已核实","rewriteHint":""},
                          {"slotId":"s2","status":"missing","reason":"局部表格无法确认全表极值","rewriteHint":""}
                        ]}""");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("甲的单价为249元[C1]。");
        });
        mixedDeep.seedDoc("doc-jia-spec", "jia_spec.md", ChunkKind.TEXT, Map.of("c-jia", "商品甲的当前单价为249元。"));
        mixedDeep.seedDoc("doc-price-table", "pricing.xlsx", ChunkKind.TABLE, Map.of("t-price",
                "| 商品 | 单价 |\n| --- | --- |\n| 甲 | 249 |\n| 乙 | 399 |"));

        var mixedAsk = mixedDeep.chat.ask(new AskRequest("甲的单价是多少，另外全表最贵的是谁？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(mixedAsk.answer()).contains("甲的单价为249元[1]。");
        assertThat(mixedAsk.answer()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(mixedAsk.answer()).doesNotContain("全表最贵的是乙").doesNotContain("未能找到充分依据");
        assertThat(mixedAsk.citations()).singleElement().satisfies(c -> {
            assertThat(c.index()).isEqualTo(1);
            assertThat(c.docId()).isEqualTo("doc-jia-spec");
        });
        assertThat(mixedAsk.agentic().finalGenerationEvidence()).singleElement()
                .satisfies(e -> assertThat(e.docId()).isEqualTo("doc-jia-spec"));
        assertThat(mixedAsk.verification().degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);

        // DEEP SSE on the same mixed query also emits verified row answer + full-table notice with zero misleading tokens
        String mixedSid = mixedDeep.chat.createSession("deep-mixed-sse", null).sessionId();
        var mixedEvents = new ArrayList<ChatEvent>();
        mixedDeep.chat.stream(new ChatRequest(mixedSid, "甲的单价是多少，另外全表最贵的是谁？", null, false, false,
                null, null, null, null, ChatMode.DEEP), mixedEvents::add, new CancellationToken());
        String mixedStreamed = mixedEvents.stream()
                .filter(ChatEvent.Token.class::isInstance)
                .map(e -> ((ChatEvent.Token) e).delta())
                .collect(Collectors.joining());
        assertThat(mixedStreamed).contains("甲的单价为249元[1]。").contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(mixedStreamed).doesNotContain("全表最贵的是乙");

        // 2) Irrelevant historical Round-1 partial-table failure MUST NOT override a normal Round-2 verified answer!
        var draftRound = new java.util.concurrent.atomic.AtomicInteger(0);
        var recoverNormalHarness = new DeepHarness(1, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"SKU-KB02 的 618 价是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"SKU-KB02 的 618 价是多少","required":true,"queryHints":["SKU-KB02 机械键盘 K87 日常价 618价"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                int r = draftRound.incrementAndGet();
                String eTable = shortIdForDoc(user, "doc-price");
                String eText = shortIdForDoc(user, "doc-kb-detail");
                if (r == 1) {
                    assertThat(eTable).as("Round 1 must retrieve table chunk doc-price").isNotNull();
                    // Round 1 mistakenly produces an unrequested global extremum assertion -> rejected in SCA!
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"全表最贵的商品是 SKU-KB02，618价为399元","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                            .formatted(eTable));
                }
                String eid = eText != null ? eText : eTable;
                return stop("""
                        {"claims":[{"claimId":"c2","slotId":"s1","conclusion":"SKU-KB02 618价为399元","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(eid));
            }
            if (sys.contains("充分性审查器")) {
                if (draftRound.get() == 1) {
                    return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"missing\",\"reason\":\"首轮误出全表结论\",\"rewriteHint\":\"SKU-KB02 详情 399\"}]}");
                }
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"已核实单行618价\",\"rewriteHint\":\"\"}]}");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[{\"slotId\":\"s1\",\"query\":\"SKU-KB02 详情页 活动价 399元\"}]}");
            }
            return stop("SKU-KB02 618价为399元[C1]。");
        });
        recoverNormalHarness.seedDoc("doc-price", "pricing.xlsx", ChunkKind.TABLE, Map.of("t1", PARTIAL_TABLE_SNIPPET));
        recoverNormalHarness.seedDoc("doc-price-note", "pricing_note.md", ChunkKind.TEXT,
                Map.of("c-note", "价格表说明：机械键盘与蓝牙耳机价格表按批次维护。"));
        recoverNormalHarness.seedDoc("doc-kb-detail", "kb_detail.md", ChunkKind.TEXT,
                Map.of("c-kb", "详情页核验说明：SKU-KB02 618价为399元。"));

        var normalRecovered = recoverNormalHarness.chat.ask(new AskRequest("SKU-KB02 的 618 价是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(draftRound.get()).isEqualTo(2);
        assertThat(normalRecovered.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> "partial_table_global_extremum_unsupported".equals(f.reason()));
        assertThat(normalRecovered.answer()).contains("SKU-KB02 618价为399元[1]");
        assertThat(normalRecovered.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(normalRecovered.verification().degradeLevel()).isEqualTo(DegradeLevel.NORMAL);
        assertThat(normalRecovered.verification().notice()).isNull();

        // 3) Irrelevant historical Round-1 partial-table failure MUST NOT override a Round-2 clarification!
        var clarifyRound = new java.util.concurrent.atomic.AtomicInteger(0);
        var clarifyHarness = new DeepHarness(1, inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"租用 SKU-KB02 需要多少费用","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"租用 SKU-KB02 总费用","required":true,"queryHints":["SKU-KB02 机械键盘 K87 日常价 618价"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                int r = clarifyRound.incrementAndGet();
                String eTable = shortIdForDoc(user, "doc-price");
                if (r == 1) {
                    assertThat(eTable).as("Round 1 must retrieve table chunk doc-price").isNotNull();
                    return stop("""
                            {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"全表最贵的商品是 SKU-KB02","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                            .formatted(eTable));
                }
                return stop("""
                        {"claims":[],
                         "gaps":[{"slotId":"s1","reason":"缺少租用天数","kind":"need_clarification","hint":"","clarificationQuestion":"请问您计划租用多少天？","missingParams":["租用天数"]}]}""");
            }
            if (sys.contains("充分性审查器")) {
                if (clarifyRound.get() == 1) {
                    return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"missing\",\"reason\":\"首轮断言无效\",\"rewriteHint\":\"租赁 日费 封顶\"}]}");
                }
                return stop("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"缺少租用天数","clarificationQuestion":"请问您计划租用多少天？","missingParams":["租用天数"],"rewriteHint":""}]}""");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[{\"slotId\":\"s1\",\"query\":\"设备租赁 收费标准 日费 封顶\"}]}");
            }
            return stop("请问您计划租用多少天？");
        });
        clarifyHarness.seedDoc("doc-price", "pricing.xlsx", ChunkKind.TABLE, Map.of("t1", PARTIAL_TABLE_SNIPPET));
        clarifyHarness.seedDoc("doc-price-note", "pricing_note.md", ChunkKind.TEXT,
                Map.of("c-note", "价格表说明：机械键盘与蓝牙耳机价格表按批次维护。"));
        clarifyHarness.seedDoc("doc-rental", "rental.md", ChunkKind.TEXT,
                Map.of("c-rent", "设备租赁收费标准：日费40元，单次封顶120元，需按租用天数计费。"));

        var clarifyRes = clarifyHarness.chat.ask(new AskRequest("租用 SKU-KB02 需要多少费用？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(clarifyRound.get()).isEqualTo(2);
        assertThat(clarifyRes.agentic().roundTraces().getFirst().verificationFailures())
                .anyMatch(f -> "partial_table_global_extremum_unsupported".equals(f.reason()));
        assertThat(clarifyRes.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(clarifyRes.answer()).contains("请问您计划租用多少天？");
        assertThat(clarifyRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
    }

    private static String shortIdForDoc(String userJson, String docId) {
        try {
            var root = ProviderHttp.read(userJson);
            for (var ev : root.path("evidence")) {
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
    void basicAskAndSseBlockGlobalExtremumOverPartialTableWithoutEmittingMisleadingTokensFirst() {
        var repo = new MockRepository(JSON);
        repo.insertDocument(tableDoc("doc-price", "pricing.xlsx"));
        var tableHit = hit("t1", "doc-price", "pricing.xlsx", ChunkKind.TABLE, PARTIAL_TABLE_SNIPPET);
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any()))
                .thenAnswer(call -> debugResult(call.<RetrieveRequest>getArgument(0).query(), List.of(tableHit)));

        String misleadingOutput = "价格表里最贵的商品是机械键盘 K87，618 价 399 元[1]。";
        var promptCaptured = new AtomicReference<String>("");
        var gateway = mock(ModelGateway.class);
        when(gateway.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
            GatewayRequest req = call.getArgument(0);
            promptCaptured.set(req.messages().getLast().content());
            return misleadingOutput;
        });
        when(gateway.stream(any(GatewayRequest.class), any(), any())).thenAnswer(call -> {
            // Stream two sentences to confirm AnswerStream buffers TABLE hits and emits ZERO misleading tokens first!
            Consumer<String> onDelta = call.getArgument(1);
            onDelta.accept(misleadingOutput);
            onDelta.accept("全表排名第一是机械键盘 K87[1]。");
            return misleadingOutput + "全表排名第一是机械键盘 K87[1]。";
        });

        var meters = new SimpleMeterRegistry();
        var chat = new ChatService(properties(RagMode.MOCK), repo, retrieve, gateway,
                new MockDistributedLock(), new AnswerVerifier(meters));

        // 1) Basic /ask
        var askRes = chat.ask(new AskRequest("价格表里最贵的商品是哪款？", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(promptCaptured.get()).contains("table（局部表格片段，非全表）");
        assertThat(askRes.answer()).isEqualTo(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(askRes.answer()).doesNotContain("机械键盘 K87").doesNotContain("[1]");
        assertThat(askRes.citations()).isEmpty();
        assertThat(askRes.verification().degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);
        assertThat(askRes.verification().notice()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);

        // 2) Basic SSE /stream: zero misleading tokens emitted, citations empty, verification degraded cleanly
        String sessionId = chat.createSession("table-test", null).sessionId();
        var events = new ArrayList<ChatEvent>();
        chat.stream(new ChatRequest(sessionId, "价格表里最贵的商品是哪款？", null, false, false, "reader", "ops", null, null),
                events::add, new CancellationToken());
        String streamedText = events.stream()
                .filter(ChatEvent.Token.class::isInstance)
                .map(e -> ((ChatEvent.Token) e).delta())
                .collect(Collectors.joining());
        assertThat(streamedText).isEqualTo(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(streamedText).doesNotContain("机械键盘 K87").doesNotContain("排名第一").doesNotContain("[1]");
        assertThat(events).filteredOn(ChatEvent.Citations.class::isInstance).singleElement()
                .isEqualTo(new ChatEvent.Citations(List.of()));
        assertThat(events).filteredOn(ChatEvent.Verification.class::isInstance).singleElement().satisfies(ev -> {
            var v = (ChatEvent.Verification) ev;
            assertThat(v.degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);
            assertThat(v.notice()).contains(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        });
    }

    @Test
    void basicPreservesNormalTableLookupLocalComparisonThresholdAndNonTableWithoutFalsePenalty() {
        var repo = new MockRepository(JSON);
        repo.insertDocument(tableDoc("doc-price", "pricing.xlsx"));
        repo.insertDocument(tableDoc("doc-text", "summary.md"));
        var tableHit = hit("t1", "doc-price", "pricing.xlsx", ChunkKind.TABLE, PARTIAL_TABLE_SNIPPET);
        var textHit = hit("c1", "doc-text", "summary.md", ChunkKind.TEXT, "全系列产品中定价最高的是旗舰款 999 元。");

        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            String q = call.<RetrieveRequest>getArgument(0).query();
            return debugResult(q, q.contains("旗舰") ? List.of(textHit) : List.of(tableHit));
        });

        var gateway = mock(ModelGateway.class);
        when(gateway.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
            String prompt = call.<GatewayRequest>getArgument(0).messages().getLast().content();
            String userQ = prompt.substring(Math.max(0, prompt.indexOf("【用户问题】")));
            if (userQ.contains("旗舰")) return "全系列产品中定价最高的是旗舰款 999 元[1]。";
            if (userQ.contains("单笔最高赔付")) return "SKU-BT01，蓝牙耳机 Pro，299，249，12，50[1]。";
            if (userQ.contains("对比")) return "对比 SKU-BT01 与 SKU-KB02，SKU-KB02 618 价 399 元高于 SKU-BT01 的 249 元[1]。";
            return "SKU-KB02，机械键盘 K87，499，399，24，50[1]。";
        });
        var chat = new ChatService(properties(RagMode.MOCK), repo, retrieve, gateway,
                new MockDistributedLock(), new AnswerVerifier(new SimpleMeterRegistry()));

        // 1) Normal row lookup on TABLE: keeps answer + [1] + NORMAL + partial-table scope note
        var rowRes = chat.ask(new AskRequest("SKU-KB02 的 618 价和日常价是多少？", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(rowRes.answer()).contains("399").contains("[1]").contains(TableEvidenceGuard.PARTIAL_TABLE_SCOPE_NOTE);
        assertThat(rowRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(rowRes.citations()).hasSize(1);
        assertThat(rowRes.verification().degradeLevel()).isEqualTo(DegradeLevel.NORMAL);

        // 2) Rule threshold on TABLE: NOT blocked and stays NORMAL
        var thresholdRes = chat.ask(new AskRequest("表格中 SKU-BT01 的单笔最高赔付是多少？", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(thresholdRes.answer()).contains("50").contains("[1]").contains(TableEvidenceGuard.PARTIAL_TABLE_SCOPE_NOTE);
        assertThat(thresholdRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(thresholdRes.citations()).hasSize(1);
        assertThat(thresholdRes.verification().degradeLevel()).isEqualTo(DegradeLevel.NORMAL);

        // 3) Local comparison on TABLE: NOT blocked by TableEvidenceGuard
        var localRes = chat.ask(new AskRequest("对比 SKU-BT01 和 SKU-KB02，哪款更贵？", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(localRes.answer()).contains("399").contains("249").contains("[1]").contains(TableEvidenceGuard.PARTIAL_TABLE_SCOPE_NOTE);
        assertThat(localRes.answer()).doesNotContain(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(localRes.citations()).hasSize(1);
        assertThat(localRes.verification().gates().g2Citation()).isEqualTo(GateResult.PASS);

        // 4) Non-table TEXT hit answering global question: completely untouched (no table note, no full-stats block)
        var textRes = chat.ask(new AskRequest("旗舰系列里最贵的是哪款？", false, "reader", "ops", null, null, 5, false),
                new CancellationToken());
        assertThat(textRes.answer()).isEqualTo("全系列产品中定价最高的是旗舰款 999 元[1]。");
        assertThat(textRes.citations()).hasSize(1);
        assertThat(textRes.verification().degradeLevel()).isEqualTo(DegradeLevel.NORMAL);
    }

    @Test
    void deepModeBlocksPartialTableGlobalExtremumInScaAndFinalAnswerAndKeepsVerifiedFallbackConsistent() {
        var draftPromptSeen = new AtomicReference<String>("");
        var finalPromptSeen = new AtomicReference<String>("");

        // 1) Deep mode: global extremum over TABLE blocked cleanly in both /ask and SSE /stream
        var globalHarness = new DeepHarness(inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"价格表里最贵的商品是哪款","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"价格表里最贵的商品是哪款","required":true,"queryHints":["价格表 商品 日常价 618价"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                draftPromptSeen.set(sys);
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"价格表里最贵的商品是 SKU-KB02，618价为399元","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}""");
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            return stop("价格表里最贵的商品是 SKU-KB02[C1]。");
        });
        globalHarness.seedDoc("doc-price", "pricing.xlsx", ChunkKind.TABLE, Map.of("t1", PARTIAL_TABLE_SNIPPET));

        var deepRes = globalHarness.chat.ask(new AskRequest("价格表里最贵的商品是哪款？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(draftPromptSeen.get()).contains("操作数与算式").contains("实际结果").contains("局部表格片段");
        assertThat(deepRes.answer()).isEqualTo(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(deepRes.citations()).isEmpty();
        assertThat(deepRes.agentic().finalGenerationEvidence()).isNullOrEmpty();
        assertThat(deepRes.verification().degradeLevel()).isEqualTo(DegradeLevel.PARTIAL_UNVERIFIED);

        // SSE in deep mode also emits zero misleading assertions
        String sid = globalHarness.chat.createSession("deep-table-sse", null).sessionId();
        var deepEvents = new ArrayList<ChatEvent>();
        globalHarness.chat.stream(new ChatRequest(sid, "价格表里最贵的商品是哪款？", null, false, false, null, null, null, null, ChatMode.DEEP),
                deepEvents::add, new CancellationToken());
        String deepStreamText = deepEvents.stream()
                .filter(ChatEvent.Token.class::isInstance)
                .map(e -> ((ChatEvent.Token) e).delta())
                .collect(Collectors.joining());
        assertThat(deepStreamText).isEqualTo(TableEvidenceGuard.FULL_TABLE_STATS_REQUIRED);
        assertThat(deepEvents).filteredOn(ChatEvent.Citations.class::isInstance).singleElement()
                .isEqualTo(new ChatEvent.Citations(List.of()));

        // 2) Deep mode: normal row lookup where Final Answer LLM embellishes "全表最贵" falls back to verified row claim cleanly
        var fallbackHarness = new DeepHarness(inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"SKU-KB02 的 618 价是多少","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"SKU-KB02 的 618 价","required":true,"queryHints":["SKU-KB02 618价"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"SKU-KB02 618价为399元","evidenceIds":["E1"],"directEvidence":true}],"gaps":[]}""");
            }
            if (sys.contains("充分性审查器")) {
                return stop("{\"slots\":[{\"slotId\":\"s1\",\"status\":\"supported\",\"reason\":\"ok\",\"rewriteHint\":\"\"}]}");
            }
            finalPromptSeen.set(user);
            // Final Answer LLM wrongly embellishes a row fact into a global extremum claim!
            return stop("全表最贵的商品是 SKU-KB02，618价为399元[C1]。");
        });
        fallbackHarness.seedDoc("doc-price", "pricing.xlsx", ChunkKind.TABLE, Map.of("t1", PARTIAL_TABLE_SNIPPET));

        var fbRes = fallbackHarness.chat.ask(new AskRequest("SKU-KB02 的 618 价是多少？",
                false, null, null, null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(finalPromptSeen.get()).contains("（局部表格片段，非全表）");
        assertThat(fbRes.answer()).contains("SKU-KB02 618价为399元[1]").contains(TableEvidenceGuard.PARTIAL_TABLE_SCOPE_NOTE);
        assertThat(fbRes.answer()).doesNotContain("全表最贵");
        assertThat(fbRes.citations()).extracting(CitationItem::docId).containsExactly("doc-price");
    }

    private static DocumentItem tableDoc(String id, String name) {
        long now = System.currentTimeMillis();
        return new DocumentItem(id, name, "xlsx", 1024, "sha-" + id, 1, DocumentStatus.INDEXED,
                PipelineType.GENERAL_SECTION, "native", "general_section", 1, 1, 0, null, "ops", List.of("reader"), now, now);
    }

    private static RetrieveHit hit(String chunkId, String docId, String docName, ChunkKind kind, String snippet) {
        return new RetrieveHit(chunkId, docId, docName, 1, kind, snippet, null,
                List.of(new ChunkPosition(1, List.of(0d, 0d, 100d, 50d), List.of(595d, 842d))),
                List.of("价格表"), new RetrieveScores(0.9, 0.9, 0.9, 0.9, 0.9));
    }

    private static RetrieveDebugResult debugResult(String query, List<RetrieveHit> hits) {
        return new RetrieveDebugResult(query, query, List.of(), List.of(),
                new RouteDecision(RouteIntent.FACT_LOOKUP, false, ModelComplexity.BALANCED, "test"),
                JsonNullable.undefined(), false, false, hits, hits, List.of(), false,
                new RetrievalFilters("reader", "ops", null), hits, hits, new RetrieveTimingsMs(1, 1, 1, 1, 1, 1, 1, 7));
    }

    private static ModelBackend.Result stop(String text) {
        return new ModelBackend.Result(text, 80, 40, "stop", 0L);
    }

    private static final class DeepHarness {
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

        DeepHarness(Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
            this(4, backendFn);
        }

        DeepHarness(int prefetchTopK, Function<ModelBackend.Invocation, ModelBackend.Result> backendFn) {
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
            var agenticProps = new AgenticProperties(true, 4, 2, 2, 12, 60_000L, 32_000, 4_000, 2, prefetchTopK, 4, 480)
                    .withVerificationOptions(AgenticProperties.VerificationProfile.STRICT, true);
            this.agentic = new AgenticRagService(agenticProps, ragProps, repo, retrieval, gateway, verifier);
            this.chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);
        }

        void seedDoc(String docId, String name, ChunkKind kind, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "xlsx", 1024, "sha-" + docId, 1,
                    DocumentStatus.INDEXED, PipelineType.GENERAL_SECTION, "native", "general_section",
                    1, chunks.size(), 0, null, "general", List.of("all"), now, now);
            var items = new ArrayList<ChunkItem>();
            var indexed = new ArrayList<IndexedChunk>();
            int ordinal = 1;
            for (var entry : chunks.entrySet()) {
                var chunk = new ChunkItem(entry.getKey(), docId, name, ordinal++, kind,
                        entry.getValue(), entry.getValue(), null,
                        List.of(new ChunkPosition(1, List.of(10d, 200d, 20d, 60d), List.of(595d, 842d))),
                        List.of("价格表"), JsonNullable.undefined(), 20, 1, false,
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
}
