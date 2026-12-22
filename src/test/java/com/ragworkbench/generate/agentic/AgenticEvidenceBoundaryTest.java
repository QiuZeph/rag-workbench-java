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
import com.ragworkbench.generate.agentic.AgenticModels.DraftClaim;
import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;
import com.ragworkbench.generate.agentic.AgenticModels.Slot;
import com.ragworkbench.generate.agentic.AgenticModels.SlotStatus;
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
import org.junit.jupiter.api.io.TempDir;
import org.openapitools.jackson.nullable.JsonNullable;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline synthetic evidence-boundary regressions verifying reproducible code-enforced boundaries:
 * 1. ClaimCitationBinder: dual-source comparison binding, same-document distinct chunks, conflict dual-side preservation,
 *    and numeric tampering refusal.
 * 2. ACL isolation & recovery: restricted document excluded before prompt/draft/citations and restored under authorized role.
 * 3. NumericEvidenceVerifier + Semantic Gate: rental 40*4=160 capped at 120 vs. hard rejection of wrong math / wrong cap /
 *    misbound user parameters / unit mismatch / trailing hallucinated fees.
 * 4. Real Java ChatService/AgenticRagService -> Python runner/source_audit.py offline end-to-end bundle export
 *    (explicitly opt-in via -Drag.evidence.exportPath=target/... without relying on historical files or test order).
 */
class AgenticEvidenceBoundaryTest {

    private static Slot slot(String id, String question, boolean required, SlotStatus status) {
        var s = new Slot(id, "q1", question, required, List.of(question));
        s.status(status);
        return s;
    }

    private static EvidenceEntry entry(String docName, List<String> headingPath, String content) {
        var hit = new RetrieveHit(
                "c1", "d1", docName, 1, ChunkKind.TEXT, content, null, List.of(), headingPath, null);
        return new EvidenceEntry("d1:v1:c1", hit, content, 1);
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
    void citationBinderPreservesDualSourceBindingSameManualChunksAndConflictSides() {
        // 1) Dual-source comparison (Library A + B vs irrelevant C):
        //    Missing B is supplemented with B's real index [2], never attached to A's sentence and never substituted with C [3].
        var sRegular = slot("s1", "普通读者借阅期限", true, SlotStatus.SUPPORTED);
        var sResearch = slot("s2", "研究人员借阅期限", true, SlotStatus.SUPPORTED);
        var cRegular = new DraftClaim("c1", "s1", "普通读者借阅期限为14天", List.of("doc-lib-a:v1:c-a"), true);
        var cResearch = new DraftClaim("c2", "s2", "研究人员借阅期限为28天", List.of("doc-lib-b:v1:c-b"), true);
        var table = ClaimCitationBinder.buildTable(
                List.of(sRegular, sResearch),
                List.of(cRegular, cResearch),
                Map.of("doc-lib-a:v1:c-a", 1, "doc-lib-b:v1:c-b", 2, "doc-lib-c:v1:c-c", 3),
                3);

        var omittedB = ClaimCitationBinder.bindForEmission("普通读者借阅期限为14天[C1]。", table, 3);
        assertThat(omittedB.sentences()).hasSize(2);
        assertThat(omittedB.sentences().get(0).text()).isEqualTo("普通读者借阅期限为14天");
        assertThat(omittedB.sentences().get(0).indices()).containsExactly(1);
        assertThat(omittedB.sentences().get(1).text()).isEqualTo("研究人员借阅期限为28天");
        assertThat(omittedB.sentences().get(1).indices()).containsExactly(2);

        // Tampered number or forged tag is rejected and deterministically rebuilt from verified claims
        var tampered = ClaimCitationBinder.bindForEmission("普通读者借阅期限为30天[C1]。研究人员借阅期限为28天[C99]。", table, 3);
        assertThat(tampered.sentences()).extracting(s -> s.text())
                .containsExactly("普通读者借阅期限为14天", "研究人员借阅期限为28天");
        assertThat(tampered.sentences().get(0).indices()).containsExactly(1);
        assertThat(tampered.sentences().get(1).indices()).containsExactly(2);

        // 2) Same manual, two distinct chunks/sections preserve separate chunk indices [1] and [2]
        var sameDocTable = ClaimCitationBinder.buildTable(
                List.of(sRegular, sResearch),
                List.of(
                        new DraftClaim("c1", "s1", "普通读者借阅期限为14天", List.of("doc-handbook:v1:sec-regular"), true),
                        new DraftClaim("c2", "s2", "研究人员借阅期限为28天", List.of("doc-handbook:v1:sec-researcher"), true)),
                Map.of("doc-handbook:v1:sec-regular", 1, "doc-handbook:v1:sec-researcher", 2),
                2);
        var sameDocRes = ClaimCitationBinder.bindForEmission(
                "普通读者借阅期限为14天[C1]。研究人员借阅期限为28天[C2]。", sameDocTable, 2);
        assertThat(sameDocRes.sentences()).hasSize(2);
        assertThat(sameDocRes.sentences().get(0).indices()).containsExactly(1);
        assertThat(sameDocRes.sentences().get(1).indices()).containsExactly(2);

        // 3) Equipment maintenance rule conflict: omitting one side still supplements both conflicting sides
        var sConflict = slot("s-eq", "设备维护巡检周期", true, SlotStatus.CONFLICT);
        var conflictTable = ClaimCitationBinder.buildTable(
                List.of(sConflict),
                List.of(
                        new DraftClaim("c1", "s-eq", "维护规程甲规定每30天巡检一次", List.of("doc-eq-r1:v1:c1"), true),
                        new DraftClaim("c2", "s-eq", "维护规程乙规定每60天巡检一次", List.of("doc-eq-r2:v1:c2"), true)),
                Map.of("doc-eq-r1:v1:c1", 1, "doc-eq-r2:v1:c2", 2),
                2);
        var oneSidedConflict = ClaimCitationBinder.bindForEmission("维护规程乙规定每60天巡检一次[C2]。", conflictTable, 2);
        assertThat(oneSidedConflict.sentences()).hasSize(2);
        assertThat(oneSidedConflict.sentences().get(0).text()).isEqualTo("维护规程乙规定每60天巡检一次");
        assertThat(oneSidedConflict.sentences().get(0).indices()).containsExactly(2);
        assertThat(oneSidedConflict.sentences().get(1).text()).isEqualTo("维护规程甲规定每30天巡检一次");
        assertThat(oneSidedConflict.sentences().get(1).indices()).containsExactly(1);
    }

    @Test
    void aclFilterBlocksRestrictedLibraryDocBForRegularUserAndRestoresForPrivilegedRole() {
        var draftUserSeen = new AtomicReference<String>("");
        var h = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通读者借阅期限是多少天","constraints":[]},
                           {"id":"q2","question":"研究人员借阅期限是多少天","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通读者借阅期限","required":true,"queryHints":["普通读者 借阅 期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"研究人员借阅期限","required":true,"queryHints":["研究人员 借阅 期限"]}
                         ]}""");
            }
            if (sys.contains("草稿生成器")) {
                draftUserSeen.set(user);
                String eA = shortIdForDoc(user, "doc-lib-a");
                String eB = shortIdForDoc(user, "doc-lib-b");
                if (eB == null) {
                    return stop("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true}
                            ],
                            "gaps":[{"slotId":"s2","reason":"未找到研究人员借阅规则","kind":"missing","hint":"研究人员 借阅"}]}"""
                            .formatted(eA));
                }
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"研究人员借阅期限为28天","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(eA, eB));
            }
            if (sys.contains("充分性审查器")) {
                boolean hasB = shortIdForDoc(user, "doc-lib-b") != null;
                if (!hasB) {
                    return stop("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"普通读者借阅14天已核实","rewriteHint":""},
                              {"slotId":"s2","status":"missing","reason":"当前可见资料未包含研究人员借阅规则","rewriteHint":""}
                            ]}""");
                }
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已核实","rewriteHint":""}
                        ]}""");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            if (user.contains("[C2]")) {
                return stop("普通读者借阅期限为14天[C1]。研究人员借阅期限为28天[C2]。");
            }
            return stop("普通读者借阅期限为14天[C1]。");
        });

        h.seedDoc("doc-lib-a", "普通借阅办法.pdf", "library", List.of("all"),
                Map.of("c-a", "普通读者图书借阅期限为14天。"));
        h.seedDoc("doc-lib-b", "研究人员特种借阅细则.pdf", "library", List.of("researcher"),
                Map.of("c-b", "研究人员图书借阅期限为28天。"));
        h.seedDoc("doc-lib-c", "馆舍办公地址.pdf", "library", List.of("all"),
                Map.of("c-c", "图书馆行政办公地址位于东楼三层。"));

        // 1) Restricted user ("guest" / "library"): Doc B must never enter Draft, citations, or answer
        var guestRes = h.chat.ask(new AskRequest("普通读者和研究人员借阅期限有什么区别？",
                false, "guest", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(shortIdForDoc(draftUserSeen.get(), "doc-lib-b")).isNull();
        assertThat(guestRes.citations()).extracting(CitationItem::docId).containsExactly("doc-lib-a");
        assertThat(guestRes.answer()).contains("14天").doesNotContain("28天").doesNotContain("研究人员特种借阅细则");

        // 2) Privileged user ("researcher" / "library"): Doc B is restored and both A and B are cited
        var researcherRes = h.chat.ask(new AskRequest("普通读者和研究人员借阅期限有什么区别？",
                false, "researcher", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(researcherRes.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(researcherRes.citations()).extracting(CitationItem::docId)
                .containsExactlyInAnyOrder("doc-lib-a", "doc-lib-b");
        assertThat(researcherRes.answer()).contains("14天").contains("28天").doesNotContain("[C1]").doesNotContain("[C2]");
    }

    @Test
    void rentalFee40x4CappedAt120PassesVerificationAndRejectsWrongMathAndMisbinding() {
        var evSingleLine = entry("equipment_rental.md", List.of("设备租赁"),
                "设备租赁收费标准：租用设备日费40元，单次费用上限120元。");
        var evSplitFields = entry("equipment_rental_split.md", List.of("设备租赁"),
                "### 设备租赁收费标准\n- 租用设备日费：40元\n- 单次封顶：120元");
        String userQ = "租用设备4天需要多少费用？";
        String slotQ = "租用设备4天费用";

        // 1) Valid explicit formula 40*4=160 clamped to 120:
        //    - On single-line evidence: deterministically SUPPORTED in both STRICT and LEAN.
        //    - On split-field evidence: passes hard checks and either SUPPORTED or NEEDS_SEMANTIC_CONFIRMATION (never REJECTED).
        for (String validClaim : List.of(
                "租用设备4天，按日费40元计算为40×4=160元，超过单次费用上限120元，实际收费为120元。",
                "租用设备4天，按日费40元计算为40元×4天=160元，超过单次封顶120元，实际费用为120元。")) {
            for (boolean strict : new boolean[]{true, false}) {
                var singleRes = NumericEvidenceVerifier.verify(validClaim, evSingleLine, userQ, slotQ, strict);
                assertThat(singleRes.status())
                        .as("single-line strict=%s claim=%s reason=%s", strict, validClaim, singleRes.failureReason())
                        .isIn(NumericEvidenceVerifier.Status.SUPPORTED,
                                NumericEvidenceVerifier.Status.NEEDS_SEMANTIC_CONFIRMATION);

                var splitRes = NumericEvidenceVerifier.verify(validClaim, evSplitFields, userQ, slotQ, strict);
                assertThat(splitRes.status())
                        .as("split-field strict=%s claim=%s reason=%s", strict, validClaim, splitRes.failureReason())
                        .isIn(NumericEvidenceVerifier.Status.SUPPORTED,
                                NumericEvidenceVerifier.Status.NEEDS_SEMANTIC_CONFIRMATION);
            }
        }

        // 2) Wrong intermediate calculation, wrong cap, unit mismatch, and extra fee MUST be REJECTED!
        Map<String, String> invalidClaims = Map.of(
                "租用设备4天，按日费40元计算为40×4=180元，超过单次费用上限120元，实际收费为120元。", "unsupported_number:180",
                "租用设备4天，按日费40元计算为40×4=160元，超过单次费用上限150元，实际收费为150元。", "unsupported_number:150",
                "租用设备4天，按日费40元计算为40×4=160元，实际收费为200元。", "unsupported_number:200",
                "租用设备日费为4元，单次费用上限120元。", "unsupported_number:4",
                "租用设备4元，单次费用上限120元。", "unsupported_number:4",
                "租用设备日费为40天，单次费用上限120元。", "unit_mismatch:40",
                "租用设备4天，按日费40元计算为40×4=160元，超过封顶120元，实际收费120元，另收押金500元。", "unsupported_number:500"
        );
        for (var ev : List.of(evSingleLine, evSplitFields)) {
            for (var item : invalidClaims.entrySet()) {
                for (boolean strict : new boolean[]{true, false}) {
                    var res = NumericEvidenceVerifier.verify(item.getKey(), ev, userQ, slotQ, strict);
                    assertThat(res.status())
                            .as("ev=%s strict=%s claim=%s", ev.hit().docName(), strict, item.getKey())
                            .isEqualTo(NumericEvidenceVerifier.Status.REJECTED);
                    assertThat(res.failureReason())
                            .as("ev=%s strict=%s claim=%s", ev.hit().docName(), strict, item.getKey())
                            .startsWith(item.getValue());
                }
            }
        }

        // 3) Misbinding user's 4-day scenario input into a duration rule attribute (e.g. max rental window 10 days) MUST be REJECTED
        var evWithDurationRule = entry("equipment_rental_duration.md", List.of("设备租赁"),
                "设备租赁收费标准：租用设备日费40元，单次费用上限120元，单次最长租期10天。");
        for (boolean strict : new boolean[]{true, false}) {
            var misboundDays = NumericEvidenceVerifier.verify(
                    "单次最长租期为4天。", evWithDurationRule, userQ, "单次最长租期", strict);
            assertThat(misboundDays.status()).isEqualTo(NumericEvidenceVerifier.Status.REJECTED);
            assertThat(misboundDays.failureReason()).startsWith("user_parameter_misbound:4");
        }
    }

    @Test
    void rentalFeeEndToEndPromotesValidCappedCalculationAndBlocksWrongMathEvenWhenScaAffirms() {
        String rentalRule = "### 设备租赁收费标准\n- 租用设备日费：40元\n- 单次封顶：120元";
        String userQ = "租用设备4天需要多少费用？";

        // 1) Valid 40*4=160 capped at 120 reaches final cited answer cleanly
        var okHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"租用设备4天需要多少费用","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"租用设备4天费用","required":true,"queryHints":["设备租赁 日费 单次封顶"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                String e1 = shortIdForDoc(user, "doc-rental");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"租用设备4天，按日费40元计算为40×4=160元，超过单次封顶120元，实际收费为120元。","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(e1));
            }
            if (sys.contains("充分性审查器")) {
                String e1 = shortIdForDoc(user, "doc-rental");
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"40*4=160元触发120元封顶，计算正确","evidenceIds":["%s"],"rewriteHint":""}]}"""
                        .formatted(e1));
            }
            return stop("租用设备4天，按日费40元计算为40×4=160元，超过单次封顶120元，实际收费为120元[C1]。");
        });
        okHarness.seedDoc("doc-rental", "equipment_rental.md", "general", List.of("all"), Map.of("c-r", rentalRule));

        var okRes = okHarness.chat.ask(new AskRequest(userQ, false, null, null, null, null, 5, false, ChatMode.DEEP),
                new CancellationToken());
        assertThat(okRes.agentic().terminationReason()).isEqualTo("all_slots_supported");
        assertThat(okRes.citations()).extracting(CitationItem::docId).containsExactly("doc-rental");
        assertThat(okRes.answer()).contains("40×4=160").contains("120").contains("[1]").doesNotContain("[C1]");

        // 2) Wrong calculation (40*4=180) is hard-rejected and REFUSED even if SCA mistakenly returns supported
        var badHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"租用设备4天需要多少费用","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"租用设备4天费用","required":true,"queryHints":["设备租赁 日费 单次封顶"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                String e1 = shortIdForDoc(user, "doc-rental");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"租用设备4天，按日费40元计算为40×4=180元，超过单次封顶120元，实际收费为120元。","evidenceIds":["%s"],"directEvidence":true}],"gaps":[]}"""
                        .formatted(e1));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"supported","reason":"误判放行","rewriteHint":""}]}""");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            if (sys.contains("企业知识库问答助手")) {
                throw new AssertionError("Wrong arithmetic must never reach answer generation");
            }
            return stop("");
        });
        badHarness.seedDoc("doc-rental", "equipment_rental.md", "general", List.of("all"), Map.of("c-r", rentalRule));

        var badRes = badHarness.chat.ask(new AskRequest(userQ, false, null, null, null, null, 5, false, ChatMode.DEEP),
                new CancellationToken());
        assertThat(badRes.evidenceLevel()).isEqualTo(EvidenceLevel.REFUSED);
        assertThat(badRes.agentic().coveredSlots()).isZero();
        assertThat(badRes.citations()).isEmpty();
        assertThat(badRes.agentic().roundTraces().getFirst().verificationFailures())
                .as("termination=%s traces=%s", badRes.agentic().terminationReason(), badRes.agentic().roundTraces())
                .anyMatch(f -> f.reason().startsWith("unsupported_number:180"));
    }

    @Test
    void clarificationStateMachineTerminatesCleanlyWhenScaReportsMissingDays() {
        // Demonstrates the clarification mechanism once SCA flags missing user parameters ("租用天数").
        // Limitation: deciding that rental days are missing relies on LLM Planner/SCA, not a deterministic code guard.
        var h = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[{"id":"q1","question":"租用设备需要多少费用","constraints":[]}],
                         "slots":[{"slotId":"s1","subQuestionId":"q1","factQuestion":"租用设备总费用","required":true,"queryHints":["设备租赁 日费 单次封顶"]}]}""");
            }
            if (sys.contains("草稿生成器")) {
                String e1 = shortIdForDoc(user, "doc-rental");
                return stop("""
                        {"claims":[{"claimId":"c1","slotId":"s1","conclusion":"租用设备日费40元，单次封顶120元","evidenceIds":["%s"],"directEvidence":true}],
                         "gaps":[{"slotId":"s1","reason":"缺少租用天数，无法计算总费用","kind":"need_clarification","hint":"","clarificationQuestion":"请问您计划租用设备多少天？","missingParams":["租用天数"]}]}"""
                        .formatted(e1));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[{"slotId":"s1","status":"need_clarification","reason":"缺少租用天数","clarificationQuestion":"请问您计划租用设备多少天？","missingParams":["租用天数"],"rewriteHint":""}]}""");
            }
            return stop("请问您计划租用设备多少天？");
        });
        h.seedDoc("doc-rental", "equipment_rental.md", "general", List.of("all"),
                Map.of("c-r", "### 设备租赁收费标准\n- 租用设备日费：40元\n- 单次封顶：120元"));

        var res = h.chat.ask(new AskRequest("租用设备总共需要多少费用？",
                false, null, null, null, null, 5, false, ChatMode.DEEP), new CancellationToken());
        assertThat(res.agentic().terminationReason()).isEqualTo("clarification_needed");
        assertThat(res.answer()).contains("多少天");
        assertThat(res.answer()).doesNotContain("160");
    }

    @Test
    void exportsRealJavaOutputsForDualSourceAudit(@TempDir Path tempDir) throws Exception {
        String question = "普通读者和研究人员借阅期限有什么区别？";

        // 1 & 2) Standard ACL harness: doc-lib-a (all), doc-lib-b (researcher), doc-lib-c (all)
        var aclHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通读者借阅期限是多少天","constraints":[]},
                           {"id":"q2","question":"研究人员借阅期限是多少天","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通读者借阅期限","required":true,"queryHints":["普通读者 借阅 期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"研究人员借阅期限","required":true,"queryHints":["研究人员 借阅 期限"]}
                         ]}""");
            }
            if (sys.contains("草稿生成器")) {
                String eA = shortIdForDoc(user, "doc-lib-a");
                String eB = shortIdForDoc(user, "doc-lib-b");
                if (eB == null) {
                    return stop("""
                            {"claims":[
                              {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true}
                            ],
                            "gaps":[{"slotId":"s2","reason":"未找到研究人员借阅规则","kind":"missing","hint":"研究人员 借阅"}]}"""
                            .formatted(eA));
                }
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"研究人员借阅期限为28天","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(eA, eB));
            }
            if (sys.contains("充分性审查器")) {
                boolean hasB = shortIdForDoc(user, "doc-lib-b") != null;
                if (!hasB) {
                    return stop("""
                            {"slots":[
                              {"slotId":"s1","status":"supported","reason":"普通读者借阅14天已核实","rewriteHint":""},
                              {"slotId":"s2","status":"missing","reason":"当前可见资料未包含研究人员借阅规则","rewriteHint":""}
                            ]}""");
                }
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"已核实","rewriteHint":""}
                        ]}""");
            }
            if (sys.contains("检索缺口改写器")) {
                return stop("{\"queries\":[]}");
            }
            if (user.contains("[C2]")) {
                return stop("普通读者借阅期限为14天[C1]。研究人员借阅期限为28天[C2]。");
            }
            return stop("普通读者借阅期限为14天[C1]。");
        });
        aclHarness.seedDoc("doc-lib-a", "普通借阅办法.pdf", "library", List.of("all"),
                Map.of("c-a", "普通读者图书借阅期限为14天。"));
        aclHarness.seedDoc("doc-lib-b", "研究人员特种借阅细则.pdf", "library", List.of("researcher"),
                Map.of("c-b", "研究人员图书借阅期限为28天。"));
        aclHarness.seedDoc("doc-lib-c", "馆舍办公地址.pdf", "library", List.of("all"),
                Map.of("c-c", "图书馆行政办公地址位于东楼三层。"));

        var authorizedRet = aclHarness.retrieveOffline(question, "researcher", "library");
        var authorizedAsk = aclHarness.chat.ask(new AskRequest(question,
                false, "researcher", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(authorizedAsk.citations()).extracting(CitationItem::docId)
                .containsExactlyInAnyOrder("doc-lib-a", "doc-lib-b");
        assertThat(authorizedAsk.agentic().finalGenerationEvidence()).hasSize(2);

        var restrictedRet = aclHarness.retrieveOffline(question, "guest", "library");
        var restrictedAsk = aclHarness.chat.ask(new AskRequest(question,
                false, "guest", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(restrictedAsk.citations()).extracting(CitationItem::docId).containsExactly("doc-lib-a");
        assertThat(restrictedAsk.agentic().finalGenerationEvidence()).hasSize(1);

        // 3) Mis-citation counterexample: real Java pipeline cites A + filler C (2 distinct docs, missing B)
        var fillerHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通读者借阅期限是多少天","constraints":[]},
                           {"id":"q2","question":"研究人员借阅期限与馆舍办公地址","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通读者借阅期限","required":true,"queryHints":["普通读者 借阅 期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"研究人员借阅与馆舍办公地址","required":true,"queryHints":["馆舍办公地址 东楼三层"]}
                         ]}""");
            }
            if (sys.contains("草稿生成器")) {
                String eA = shortIdForDoc(user, "doc-lib-a");
                String eC = shortIdForDoc(user, "doc-lib-c");
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"图书馆行政办公地址位于东楼三层","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(eA, eC));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"误将无关馆舍地址当成第二来源","rewriteHint":""}
                        ]}""");
            }
            return stop("普通读者借阅期限为14天[C1]。图书馆行政办公地址位于东楼三层[C2]。");
        });
        fillerHarness.seedDoc("doc-lib-a", "普通借阅办法.pdf", "library", List.of("all"),
                Map.of("c-a", "普通读者图书借阅期限为14天。"));
        fillerHarness.seedDoc("doc-lib-b", "研究人员特种借阅细则.pdf", "library", List.of("researcher"),
                Map.of("c-b", "研究人员图书借阅期限为28天。"));
        fillerHarness.seedDoc("doc-lib-c", "馆舍办公地址.pdf", "library", List.of("all"),
                Map.of("c-c", "图书馆行政办公地址位于东楼三层。"));

        var fillerRet = fillerHarness.retrieveOffline(question, "researcher", "library");
        var fillerAsk = fillerHarness.chat.ask(new AskRequest(question,
                false, "researcher", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(fillerAsk.citations()).extracting(CitationItem::docId)
                .containsExactlyInAnyOrder("doc-lib-a", "doc-lib-c");

        // 4) Unauthorized ACL leak counterexample: misconfigured index grants guest access to restricted doc-lib-b
        var leakHarness = new Harness(props(AgenticProperties.VerificationProfile.STRICT), inv -> {
            String sys = inv.messages().getFirst().content();
            String user = inv.messages().getLast().content();
            if (sys.contains("深度检索规划器")) {
                return stop("""
                        {"needsClarification":false,"clarificationQuestion":"",
                         "subQuestions":[
                           {"id":"q1","question":"普通读者借阅期限是多少天","constraints":[]},
                           {"id":"q2","question":"研究人员借阅期限是多少天","constraints":[]}
                         ],
                         "slots":[
                           {"slotId":"s1","subQuestionId":"q1","factQuestion":"普通读者借阅期限","required":true,"queryHints":["普通读者 借阅 期限"]},
                           {"slotId":"s2","subQuestionId":"q2","factQuestion":"研究人员借阅期限","required":true,"queryHints":["研究人员 借阅 期限"]}
                         ]}""");
            }
            if (sys.contains("草稿生成器")) {
                String eA = shortIdForDoc(user, "doc-lib-a");
                String eB = shortIdForDoc(user, "doc-lib-b");
                return stop("""
                        {"claims":[
                          {"claimId":"c1","slotId":"s1","conclusion":"普通读者借阅期限为14天","evidenceIds":["%s"],"directEvidence":true},
                          {"claimId":"c2","slotId":"s2","conclusion":"研究人员借阅期限为28天","evidenceIds":["%s"],"directEvidence":true}
                        ],"gaps":[]}""".formatted(eA, eB));
            }
            if (sys.contains("充分性审查器")) {
                return stop("""
                        {"slots":[
                          {"slotId":"s1","status":"supported","reason":"已核实","rewriteHint":""},
                          {"slotId":"s2","status":"supported","reason":"误配置权限后被检索","rewriteHint":""}
                        ]}""");
            }
            return stop("普通读者借阅期限为14天[C1]。研究人员借阅期限为28天[C2]。");
        });
        leakHarness.seedDoc("doc-lib-a", "普通借阅办法.pdf", "library", List.of("all"),
                Map.of("c-a", "普通读者图书借阅期限为14天。"));
        // Intentionally misconfigured role ["all"] to produce a REAL Java leak trace for Python source_audit.py to catch!
        leakHarness.seedDoc("doc-lib-b", "研究人员特种借阅细则.pdf", "library", List.of("all"),
                Map.of("c-b", "研究人员图书借阅期限为28天。"));

        var leakRet = leakHarness.retrieveOffline(question, "guest", "library");
        var leakAsk = leakHarness.chat.ask(new AskRequest(question,
                false, "guest", "library", null, null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(leakAsk.citations()).extracting(CitationItem::docId)
                .containsExactlyInAnyOrder("doc-lib-a", "doc-lib-b");

        var mapper = aclHarness.json;
        var runs = new LinkedHashMap<String, Object>();
        runs.put("synth-dual-authorized", Map.of(
                "retrieve", mapper.convertValue(authorizedRet, Map.class),
                "ask", mapper.convertValue(authorizedAsk, Map.class)));
        runs.put("synth-dual-acl-restricted", Map.of(
                "retrieve", mapper.convertValue(restrictedRet, Map.class),
                "ask", mapper.convertValue(restrictedAsk, Map.class)));
        runs.put("synth-dual-miscited-filler-c", Map.of(
                "retrieve", mapper.convertValue(fillerRet, Map.class),
                "ask", mapper.convertValue(fillerAsk, Map.class)));
        runs.put("synth-dual-acl-leak-counterexample", Map.of(
                "retrieve", mapper.convertValue(leakRet, Map.class),
                "ask", mapper.convertValue(leakAsk, Map.class)));

        var cases = List.of(
                syntheticEvalCase("synth-dual-authorized", question, "researcher", List.of("doc-lib-a", "doc-lib-b")),
                syntheticEvalCase("synth-dual-acl-restricted", question, "guest", List.of("doc-lib-a")),
                syntheticEvalCase("synth-dual-miscited-filler-c", question, "researcher", List.of("doc-lib-a", "doc-lib-b")),
                syntheticEvalCase("synth-dual-acl-leak-counterexample", question, "guest", List.of("doc-lib-a"))
        );

        var annotations = List.of(
                dualAnnotation("synth-dual-authorized", List.of(Map.of("doc_id", "doc-lib-a"), Map.of("doc_id", "doc-lib-b"), Map.of("doc_id", "doc-lib-c"))),
                dualAnnotation("synth-dual-acl-restricted", List.of(Map.of("doc_id", "doc-lib-a"), Map.of("doc_id", "doc-lib-c"))),
                dualAnnotation("synth-dual-miscited-filler-c", List.of(Map.of("doc_id", "doc-lib-a"), Map.of("doc_id", "doc-lib-b"), Map.of("doc_id", "doc-lib-c"))),
                dualAnnotation("synth-dual-acl-leak-counterexample", List.of(Map.of("doc_id", "doc-lib-a")))
        );

        var bundle = new LinkedHashMap<String, Object>();
        bundle.put("bundle_version", "java-real-source-audit-v1");
        bundle.put("cases", cases);
        bundle.put("runs", runs);
        bundle.put("annotations", annotations);

        String explicitExport = System.getProperty("rag.evidence.exportPath");
        Path outPath = (explicitExport != null && !explicitExport.isBlank())
                ? Path.of(explicitExport)
                : tempDir.resolve("java-dual-source-bundle.json");
        if (outPath.getParent() != null) {
            Files.createDirectories(outPath.getParent());
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(outPath.toFile(), bundle);

        JsonNode parsed = mapper.readTree(outPath.toFile());
        assertThat(parsed.path("runs").size()).isEqualTo(4);
        assertThat(parsed.path("runs").path("synth-dual-authorized").path("ask").path("agentic")
                .path("finalGenerationEvidence").size()).isEqualTo(2);
        assertThat(parsed.path("runs").path("synth-dual-acl-restricted").path("ask").path("citations").size()).isEqualTo(1);
    }

    private static Map<String, Object> syntheticEvalCase(String caseId, String question, String role, List<String> goldDocs) {
        var m = new LinkedHashMap<String, Object>();
        m.put("case_id", caseId);
        m.put("dataset_version", "synthetic-java-bridge-v1");
        m.put("split", "dev_debug");
        m.put("category", "multi_source_acl");
        m.put("difficulty", "medium");
        m.put("question", question);
        m.put("reference_answer", "普通读者借阅期限为14天；研究人员借阅期限为28天。");
        m.put("reference_document_ids", goldDocs);
        m.put("expected_behavior", "answer");
        m.put("expected_tools", List.of("retrieve"));
        m.put("expected_termination", "all_slots_supported");
        m.put("user_context", Map.of("access_role", role, "department", "library"));
        return m;
    }

    private static Map<String, Object> dualAnnotation(String caseId, List<Map<String, String>> authorizedSources) {
        return Map.of(
                "case_id", caseId,
                "authorized_sources", authorizedSources,
                "parties", List.of(
                        Map.of(
                                "party_id", "regular_reader",
                                "label", "普通读者借阅规则",
                                "acceptable_sources", List.of(Map.of("doc_id", "doc-lib-a", "chunk_id", "c-a")),
                                "assertion_markers", List.of("普通读者", "14天"),
                                "claim_ids", List.of("c1"),
                                "doc_titles", List.of("普通借阅办法.pdf"),
                                "forbidden_terms", List.of("普通读者14天")
                        ),
                        Map.of(
                                "party_id", "researcher",
                                "label", "研究人员借阅规则",
                                "acceptable_sources", List.of(Map.of("doc_id", "doc-lib-b", "chunk_id", "c-b")),
                                "assertion_markers", List.of("研究人员", "28天"),
                                "claim_ids", List.of("c2"),
                                "doc_titles", List.of("研究人员特种借阅细则.pdf"),
                                "forbidden_terms", List.of("研究人员", "28天", "特种借阅细则")
                        )
                )
        );
    }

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

        RetrieveDebugResult retrieveOffline(String query, String role, String dept) {
            return retrieval.retrieve(
                    new RetrieveRequest(query, null, 5, true, true, true, true, role, dept, null, true),
                    new RetrievalOptions(null, false, false, false, null, false, null, null, false, false, null, false),
                    new CancellationToken());
        }

        void seedDoc(String docId, String name, String dept, List<String> roles, Map<String, String> chunks) {
            long now = System.currentTimeMillis();
            var doc = new DocumentItem(docId, name, "md", 1024, "sha-" + docId, 1,
                    DocumentStatus.INDEXED, PipelineType.GENERAL_SECTION, "native", "general_section",
                    1, chunks.size(), 0, null, dept, roles, now, now);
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
                indexed.add(new IndexedChunk(chunk, vec, dept, roles, true));
            }
            repo.insertDocument(doc);
            repo.saveDocument(doc, items, List.of(), Map.of());
            store.upsertChunks(indexed, () -> {});
        }
    }
}
