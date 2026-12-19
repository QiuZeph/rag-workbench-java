package com.ragworkbench.generate.agentic;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.generate.CitationParser;
import com.ragworkbench.generate.agentic.AgenticModels.*;
import com.ragworkbench.provider.*;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.QueryRouter;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.shared.AccessPolicy;
import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.repo.Repository;
import com.ragworkbench.storage.repo.SessionRecord.SourceDependency;
import org.openapitools.jackson.nullable.JsonNullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class AgenticRagService {
    private static final Logger LOG = LoggerFactory.getLogger(AgenticRagService.class);
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[？?；;。]|(?<=\\S)(?:以及|并且|同时|另外)(?=\\S)|[，,](?=[^，,]{4,})");
    private static final Pattern CODE_FENCE = Pattern.compile("(?s)^```(?:json)?\\s*(.*?)\\s*```$");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+(?:\\.\\d+)?%?");

    private final AgenticProperties properties;
    private final RagProperties ragProperties;
    private final Repository repository;
    private final HybridRetrievalService retrieval;
    private final ModelGateway gateway;
    private final AnswerVerifier verifier;

    public AgenticRagService(AgenticProperties properties, RagProperties ragProperties, Repository repository,
                             HybridRetrievalService retrieval, ModelGateway gateway, AnswerVerifier verifier) {
        this.properties = properties;
        this.ragProperties = ragProperties;
        this.repository = repository;
        this.gateway = gateway;
        this.retrieval = retrieval;
        this.verifier = verifier;
    }

    public AgenticProperties properties() {
        return properties;
    }

    public AgenticOutcome execute(String originalQuestion, String resolvedQuestion, RetrievalFilters effectiveFilters,
                                  List<String> explicitDocIds, List<SourceDependency> retainedDependencies,
                                  Boolean bypassCache, Boolean enableSemanticVerify, String historySummary,
                                  boolean online, Consumer<ChatEvent> progressSink, CancellationToken outerCancel) {
        long startNanos = System.nanoTime();
        var cancel = new CancellationToken();
        try (var link = outerCancel.onCancel(cancel::cancel); var interrupt = cancel.interruptCurrentThread()) {
            var budget = new AgenticBudget(properties, cancel);
            var state = new AgenticState(originalQuestion, resolvedQuestion, effectiveFilters, explicitDocIds, retainedDependencies);
            var ruleRoute = QueryRouter.ruleRoute(resolvedQuestion);
            var route = ruleRoute != null ? ruleRoute
                    : new RouteDecision(RouteIntent.CONCEPT, false, ModelComplexity.PREMIUM, "深度思考模式");
            state.route(route);
            if (route.intent() == RouteIntent.CHITCHAT) {
                var gates = new Verification.Gates(GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED);
                var verification = new Verification(DegradeLevel.NORMAL, gates, null);
                var summary = summary(state, budget);
                var timings = new ChatEvent.TimingsMs(0, 0, 0, elapsedMs(startNanos));
                return new AgenticOutcome(false, null, route, List.of(), EvidenceLevel.NORMAL, false, 0, 0, 0,
                        List.of(), "你好！可以向我提问知识库中的资料。", List.of(), verification, summary, timings);
            }

            // Verify retained session dependencies upfront before doing any work.
            verifyDependenciesAuthorized(state, cancel);

            // Stage 1 & 2: Plan + Slot table
            long planStart = System.nanoTime();
            if (!runPlanAndSlots(state, budget, online, cancel)) {
                emitStage(progressSink, state, "degraded", 0, "规划阶段不可用，已安全降级为基础检索模式。",
                        state.degradeReason(), true);
                state.traces().add(new StageTrace("degraded", 0, 0, 0, 0, elapsedMs(planStart), state.degradeReason()));
                return new AgenticOutcome(true, state.degradeReason(), route, List.of(), EvidenceLevel.REFUSED, false,
                        0, 0, 0, List.of(), "", List.of(), null, summary(state, budget),
                        new ChatEvent.TimingsMs(0, 0, 0, elapsedMs(startNanos)));
            }
            recordStage(progressSink, state, "plan", 0, elapsedMs(planStart),
                    state.clarificationNeeded() ? "需要补充澄清信息" : "已完成问题拆解与槽位规划",
                    state.clarificationNeeded() ? "clarification_needed" : null);

            if (state.clarificationNeeded()) {
                return buildClarificationOutcome(state, budget, startNanos);
            }

            // Stage 3: Prefetch
            long retrieveStart = System.nanoTime();
            long prefetchStart = System.nanoTime();
            runPrefetch(state, budget, bypassCache, online, cancel);
            recordStage(progressSink, state, "prefetch", 0, elapsedMs(prefetchStart),
                    "已完成首轮有界混合预检索", null);

            // Iterative Research -> Draft -> SCA -> conditional Rewrite loop
            boolean skipDraftAndScaThisRound = false;
            for (int round = 1; round <= properties.maxRounds(); round++) {
                cancel.throwIfCancelled();
                state.round(round);
                if (budget.isExhausted() || !budget.hasResearchTimeBudget()) {
                    state.terminationReason("budget_or_timeout");
                    break;
                }

                // Stage 4: Research
                long researchStart = System.nanoTime();
                int researchAdded = runResearchRound(state, budget, bypassCache, online, cancel);
                recordStage(progressSink, state, "research", round, elapsedMs(researchStart),
                        "已完成第 " + round + " 轮槽位调研与证据核验", null);

                boolean runEvaluation = !skipDraftAndScaThisRound || researchAdded > 0;
                skipDraftAndScaThisRound = false;
                if (runEvaluation) {
                    int prevCovered = state.coveredSlots();
                    String prevScaViewId = state.lastScaViewId();

                    // Stage 5: Draft
                    long draftStart = System.nanoTime();
                    runDraft(state, budget, online, cancel);
                    recordStage(progressSink, state, "draft", round, elapsedMs(draftStart),
                            "已生成内部结构化断言并校验授权证据", null);

                    // Stage 6: SCA
                    long scaStart = System.nanoTime();
                    String currentScaViewId = runSca(state, budget, online, cancel);
                    boolean hasClarificationGap = state.clarificationNeeded();
                    boolean allCovered = allRequiredSupported(state) && !hasClarificationGap;
                    boolean rewritable = hasRewritableGap(state);
                    boolean hasGrounded = hasAnswerableGroundedContent(state);
                    recordStage(progressSink, state, "sca", round, elapsedMs(scaStart),
                            allCovered ? "全部必需槽位已获充分支持"
                                    : (hasClarificationGap
                                            ? (hasGrounded ? "已获得部分可核实证据，部分槽位需用户补充前提" : "缺少用户前提信息，需要补充澄清")
                                            : "已评估槽位覆盖与证据冲突"),
                            allCovered ? "all_slots_supported"
                                    : (hasClarificationGap && !rewritable ? "clarification_needed" : null));

                    if (allCovered) {
                        recordRoundTrace(state, round, null, List.of());
                        state.terminationReason("all_slots_supported");
                        break;
                    }
                    if (hasClarificationGap && !rewritable) {
                        recordRoundTrace(state, round, "clarification_needed", List.of());
                        state.terminationReason("clarification_needed");
                        if (!hasGrounded) {
                            if (state.clarificationInfo() != null) {
                                state.setClarification(state.clarificationInfo().withPartialAnswerProvided(false));
                            }
                            return buildClarificationOutcome(state, budget, startNanos);
                        }
                        // Partial answer + clarification: exit retrieval loop and synthesize grounded slots + clarification prompt.
                        break;
                    }
                    if (state.coveredSlots() > prevCovered) {
                        state.resetNoProgressRounds();
                    } else if (round >= 2 && prevScaViewId != null && prevScaViewId.equals(currentScaViewId)) {
                        int stale = state.incrementNoProgressRounds();
                        if (stale >= properties.maxNoProgressRounds()) {
                            recordRoundTrace(state, round, "sca_view_unchanged_no_progress", List.of());
                            state.terminationReason("sca_view_unchanged_no_progress");
                            break;
                        }
                    }
                }

                if (round >= properties.maxRounds()) {
                    recordRoundTrace(state, round, "max_rounds_reached", List.of());
                    state.terminationReason("max_rounds_reached");
                    break;
                }
                if (!hasRewritableGap(state)) {
                    String reason = state.clarificationNeeded()
                            ? "clarification_needed"
                            : (state.conflictSlots() > 0 ? "conflict_detected" : "no_rewritable_gap");
                    recordRoundTrace(state, round, reason, List.of());
                    state.terminationReason(reason);
                    break;
                }
                if (budget.isExhausted() || !budget.hasResearchTimeBudget()) {
                    recordRoundTrace(state, round, "budget_or_timeout", List.of());
                    state.terminationReason("budget_or_timeout");
                    break;
                }

                // Stage 7: Conditional Rewrite with substantive progress & anti-loop governance
                long rewriteStart = System.nanoTime();
                var rewriteOutcome = runRewrite(state, budget, bypassCache, online, cancel);
                recordRoundTrace(state, round, rewriteOutcome.rewriteReason(), rewriteOutcome.rewriteQueries());
                boolean shouldContinue;
                if (rewriteOutcome.duplicateOnly()) {
                    state.terminationReason("duplicate_queries");
                    shouldContinue = false;
                } else if (rewriteOutcome.newMissingSlotLinks() > 0) {
                    state.resetNoProgressRounds();
                    shouldContinue = true;
                } else {
                    int stale = state.incrementNoProgressRounds();
                    if (stale >= properties.maxNoProgressRounds()) {
                        state.terminationReason(rewriteOutcome.newPoolEntries() == 0
                                ? "no_new_evidence" : "no_substantive_progress");
                        shouldContinue = false;
                    } else {
                        // Do not prematurely abort on a single unproductive round while retry headroom remains;
                        // skip redundant Draft/SCA if the evidence pool view did not change at all.
                        skipDraftAndScaThisRound = rewriteOutcome.newPoolEntries() == 0;
                        shouldContinue = true;
                    }
                }
                recordStage(progressSink, state, "rewrite", round, elapsedMs(rewriteStart),
                        shouldContinue
                                ? (rewriteOutcome.newMissingSlotLinks() > 0
                                        ? "已针对缺口改写查询并补充新证据"
                                        : "本轮改写未命中缺失槽位，将尝试新改写角度")
                                : "连续无实质进展或无新查词，提前停止迭代",
                        shouldContinue ? null : state.terminationReason());
                if (!shouldContinue) {
                    break;
                }
            }
            double retrieveTotalMs = elapsedMs(retrieveStart);

            // Stage 8: Final Verified Answer
            return runFinalAnswer(state, budget, enableSemanticVerify, historySummary, online,
                    progressSink, cancel, startNanos, retrieveTotalMs);
        } finally {
            cancel.cancel();
        }
    }

    enum JsonFailureType {
        OUTPUT_TRUNCATED,
        SUSPECTED_TRUNCATED,
        FORMAT_ERROR,
        SCHEMA_MISSING_FIELDS,
        MODEL_CALL_ERROR
    }

    record JsonCallOutcome(
            String text,
            long promptTokens,
            long completionTokens,
            int maxOutputTokens,
            String finishReason,
            Long reasoningTokens,
            String callError
    ) {
        int contentChars() {
            return text == null ? 0 : text.length();
        }

        boolean isFinishReasonTruncated() {
            if (finishReason == null || finishReason.isBlank()) return false;
            String norm = finishReason.strip().toLowerCase(Locale.ROOT);
            return "length".equals(norm) || "max_tokens".equals(norm);
        }

        boolean isSuspectedTruncation() {
            // Prioritize finishReason: token reaching max is ONLY a suspected truncation signal when finishReason is absent/unknown.
            if (isFinishReasonTruncated()) return false;
            if (finishReason != null && !finishReason.isBlank()) return false;
            return maxOutputTokens > 0 && completionTokens >= maxOutputTokens;
        }
    }

    static JsonFailureType classifyJsonFailure(JsonCallOutcome call, Throwable parseError, String schemaError) {
        if (call == null || call.callError() != null) {
            return JsonFailureType.MODEL_CALL_ERROR;
        }
        boolean emptyOrParseError = parseError != null || call.text() == null || call.text().isBlank();
        if (call.isFinishReasonTruncated() && (emptyOrParseError || schemaError != null)) {
            return JsonFailureType.OUTPUT_TRUNCATED;
        }
        if (call.isSuspectedTruncation() && emptyOrParseError) {
            return JsonFailureType.SUSPECTED_TRUNCATED;
        }
        if (emptyOrParseError) {
            return JsonFailureType.FORMAT_ERROR;
        }
        if (schemaError != null) {
            return JsonFailureType.SCHEMA_MISSING_FIELDS;
        }
        return null;
    }

    private record PlanParseResult(boolean valid, String errorType, String repairHint, Throwable parseError) {
        static PlanParseResult ok() { return new PlanParseResult(true, null, null, null); }
        static PlanParseResult fail(String errorType, String repairHint) { return new PlanParseResult(false, errorType, repairHint, null); }
        static PlanParseResult fail(String errorType, String repairHint, Throwable parseError) { return new PlanParseResult(false, errorType, repairHint, parseError); }
    }

    private boolean runPlanAndSlots(AgenticState state, AgenticBudget budget, boolean online, CancellationToken cancel) {
        String systemPrompt = """
                你是电商知识库深度检索规划器。请将用户问题拆解为 1 至 %d 个子问题与对应需要核实的事实槽位（slots）。
                规则：
                1. 简单单事实问题保留 1 个子问题与 1 个槽位即可；复合问题按独立事实点拆解为 2 至 %d 个槽位，不得为了凑数拆分，不得预设结论。若问题要求对多个独立主体/对象进行并列对比（例如同时对比两个商品的多项指标），必须按“主体 × 维度”拆分为单主体原子槽位（总量不超过 %d 个），禁止将多个对比主体合并在同一个槽位中。
                2. 保留原问题中的商品、日期、金额、数量、否定条件、版本和范围约束。
                3. 仅在完全无法确定检索对象（例如孤立的“这个呢”）时设置 needsClarification=true、missingSubject=true，给出面向用户的第二人称 clarificationQuestion 及 missingParams。其他问题先检索，不得猜测缺少年份或支付方式等条件，检索后再根据证据决定是否澄清。
                4. 严格返回单个 JSON 对象（不要输出额外解释文字）：{
                  "needsClarification": false,
                  "clarificationQuestion": "",
                  "missingParams": [],
                  "subQuestions": [{"id": "q1", "question": "...", "constraints": ["..."]}],
                  "slots": [{"slotId": "s1", "subQuestionId": "q1", "factQuestion": "...", "required": true, "queryHints": ["..."]}]
                }""".formatted(properties.maxSubQuestions(), properties.maxSubQuestions(), properties.maxSubQuestions());

        var messages = List.of(
                new Message("system", systemPrompt),
                new Message("user", ProviderHttp.json(Map.of("question", state.resolvedQuestion()))));
        String mockJson = buildMockPlanJson(state.resolvedQuestion());

        String lastErrorType = "plan_invalid_output";
        String lastRepairHint = "请确保输出单个合法 JSON 对象，并包含非空的 subQuestions 与 slots 数组。";
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0 && (budget.isExhausted() || !budget.hasResearchTimeBudget())) {
                break;
            }
            List<Message> callMessages = attempt == 0 ? messages : List.of(
                    new Message("system", systemPrompt + "\n上一次输出校验失败（" + lastErrorType + "）：" + lastRepairHint + " 请仅输出精简完整的单个 JSON 对象。"),
                    new Message("user", ProviderHttp.json(Map.of("question", state.resolvedQuestion(), "repair", true, "previousError", lastErrorType))));
            JsonCallOutcome call = invokeJsonModelDetailed(Tier.BALANCED, callMessages, 1200, mockJson, budget, online, false, cancel);
            if ("budget_exhausted".equals(call.callError())) {
                recordStageDiagnostic(state, "plan", attempt + 1, call, JsonFailureType.MODEL_CALL_ERROR, "plan_budget_exhausted");
                LOG.warn("Agentic plan degraded to basic mode: stage=plan reason=plan_budget_exhausted");
                state.markDegraded("plan_budget_exhausted", "plan", "BudgetExhausted");
                return false;
            }
            if (call.callError() != null) {
                lastErrorType = call.callError();
                lastRepairHint = "上一次模型调用异常，请重新输出精简合法的 JSON 规划。";
                recordStageDiagnostic(state, "plan", attempt + 1, call, JsonFailureType.MODEL_CALL_ERROR, lastErrorType);
                if (attempt == 1 || budget.isExhausted() || !budget.hasResearchTimeBudget()) {
                    LOG.warn("Agentic plan failed and degraded to basic mode: stage=plan errorType={}", lastErrorType);
                    state.markDegraded("plan_failed", "plan", lastErrorType);
                    return false;
                }
                continue;
            }
            var parsed = parseAndValidatePlan(call.text(), state);
            if (parsed.valid()) {
                recordStageDiagnostic(state, "plan", attempt + 1, call, null, null);
                return true;
            }
            JsonFailureType failureType = classifyJsonFailure(call, parsed.parseError(), parsed.errorType());
            lastErrorType = parsed.errorType();
            lastRepairHint = (failureType == JsonFailureType.OUTPUT_TRUNCATED || failureType == JsonFailureType.SUSPECTED_TRUNCATED)
                    ? "上一次输出疑似被截断，请缩短文本并输出完整闭合的单个 JSON 对象。"
                    : parsed.repairHint();
            recordStageDiagnostic(state, "plan", attempt + 1, call, failureType, lastErrorType);
            LOG.warn("Agentic plan validation failed on attempt {}: failureType={} errorType={} finishReason={} outTok={}/{} contentChars={} reasoningTok={} hint={}",
                    attempt + 1, failureType, lastErrorType, call.finishReason(), call.completionTokens(),
                    call.maxOutputTokens(), call.contentChars(), call.reasoningTokens(), lastRepairHint);
        }
        LOG.warn("Agentic plan degraded to basic mode after retries: stage=plan reason=plan_invalid_output errorType={}", lastErrorType);
        state.markDegraded("plan_invalid_output", "plan", lastErrorType);
        return false;
    }

    private PlanParseResult parseAndValidatePlan(String raw, AgenticState state) {
        try {
            JsonNode root = parseJsonLenient(raw);
            if (root == null || !root.isObject()) {
                return PlanParseResult.fail("plan_not_json_object", "根元素必须是单个 JSON 对象");
            }
            boolean clarify = boolField(root, "needsClarification", "needs_clarification");
            String clarifyPrompt = textField(root, "clarificationQuestion", "clarification_question");
            if (clarify && !boolField(root, "missingSubject", "missing_subject")) {
                // Verify scope against evidence before asking for extra conditions.
                String query = state.resolvedQuestion();
                state.subQuestions().clear();
                state.slots().clear();
                state.subQuestions().add(new SubQuestion("q1", query, List.of()));
                state.slots().add(new Slot("s1", "q1", query, true, List.of(query)));
                return PlanParseResult.ok();
            }
            if (clarify) {
                if (clarifyPrompt.isBlank() || clarifyPrompt.length() > 600) {
                    return PlanParseResult.fail("plan_invalid_clarification", "clarificationQuestion 必须非空且不超过 600 字");
                }
                List<String> missingParams = extractStringList(root, "missingParams", "missing_params");
                if (missingParams.isEmpty()) {
                    missingParams = List.of("核心查询对象");
                }
                String userQuestion = resolveUserClarificationQuestion(clarifyPrompt, missingParams, state.resolvedQuestion());
                var item = new ClarificationItem("plan", state.resolvedQuestion(), userQuestion, missingParams);
                state.setClarification(new ClarificationInfo(true, false, userQuestion, missingParams, List.of(item)));
                state.terminationReason("clarification_needed");
                return PlanParseResult.ok();
            }
            state.clearClarification();

            JsonNode subsNode = arrayField(root, "subQuestions", "sub_questions");
            JsonNode slotsNode = arrayField(root, "slots", "factSlots", "fact_slots");
            int maxItems = properties.maxSubQuestions();

            var subs = new ArrayList<SubQuestion>();
            var subIds = new LinkedHashSet<String>();
            if (subsNode != null && subsNode.isArray()) {
                int idx = 1;
                for (JsonNode node : subsNode) {
                    if (subs.size() >= maxItems) break;
                    if (!node.isObject()) continue;
                    String question = clip(textField(node, "question", "factQuestion", "text"), 500);
                    if (question.isEmpty()) continue;
                    String id = clip(textField(node, "id", "subQuestionId", "sub_question_id"), 32);
                    if (id.isEmpty() || !subIds.add(id)) {
                        do {
                            id = "q" + (idx++);
                        } while (!subIds.add(id));
                    } else {
                        idx++;
                    }
                    var constraints = new ArrayList<String>();
                    JsonNode cNode = arrayField(node, "constraints");
                    if (cNode != null && cNode.isArray()) {
                        for (JsonNode c : cNode) {
                            String text = clip(c.asText("").strip(), 120);
                            if (!text.isEmpty()) constraints.add(text);
                        }
                    }
                    subs.add(new SubQuestion(id, question, constraints));
                }
            }

            var slots = new ArrayList<Slot>();
            var slotIds = new LinkedHashSet<String>();
            if (slotsNode != null && slotsNode.isArray()) {
                int idx = 1;
                for (JsonNode node : slotsNode) {
                    if (slots.size() >= maxItems) break;
                    if (!node.isObject()) continue;
                    String fact = clip(textField(node, "factQuestion", "fact_question", "question"), 500);
                    if (fact.isEmpty()) continue;
                    String slotId = clip(textField(node, "slotId", "slot_id", "id"), 32);
                    if (slotId.isEmpty() || !slotIds.add(slotId)) {
                        do {
                            slotId = "s" + (idx++);
                        } while (!slotIds.add(slotId));
                    } else {
                        idx++;
                    }
                    String subId = clip(textField(node, "subQuestionId", "sub_question_id", "questionId"), 32);
                    if (subs.isEmpty()) {
                        String synthesizedId = subId.isEmpty() ? "q" + (subs.size() + 1) : subId;
                        if (subIds.add(synthesizedId)) {
                            subs.add(new SubQuestion(synthesizedId, fact, List.of()));
                        }
                        subId = synthesizedId;
                    } else if (subId.isEmpty() || !subIds.contains(subId)) {
                        // Align slot to positional subQuestion or fallback to first valid subQuestion.
                        int targetIdx = Math.min(slots.size(), subs.size() - 1);
                        subId = subs.get(targetIdx).id();
                    }
                    boolean required = !node.has("required") || node.path("required").asBoolean(true);
                    var hints = new ArrayList<String>();
                    JsonNode hNode = arrayField(node, "queryHints", "query_hints", "queries");
                    if (hNode != null && hNode.isArray()) {
                        for (JsonNode h : hNode) {
                            String q = clip(h.asText("").strip(), 300);
                            if (!q.isEmpty() && !hints.contains(q)) hints.add(q);
                        }
                    }
                    if (hints.isEmpty()) hints.add(fact);
                    slots.add(new Slot(slotId, subId, fact, required, hints));
                }
            }

            // Synthesize 1:1 slots when valid subQuestions exist but slots array was omitted/empty.
            if (slots.isEmpty() && !subs.isEmpty()) {
                for (int i = 0; i < subs.size(); i++) {
                    var sub = subs.get(i);
                    slots.add(new Slot("s" + (i + 1), sub.id(), sub.question(), true, List.of(sub.question())));
                }
            }

            if (subs.isEmpty() || slots.isEmpty()) {
                return PlanParseResult.fail("plan_empty_slots", "subQuestions 和 slots 至少需包含 1 个有效问题与事实槽位");
            }

            state.subQuestions().clear();
            state.subQuestions().addAll(subs);
            state.slots().clear();
            state.slots().addAll(slots);
            return PlanParseResult.ok();
        } catch (IOException e) {
            return PlanParseResult.fail("plan_invalid_json", "JSON 解析失败（可能被截断或包含非法语法），请缩短文本并输出完整 JSON", e);
        }
    }

    private static boolean boolField(JsonNode node, String... names) {
        for (String name : names) {
            if (node.has(name)) return node.path(name).asBoolean(false);
        }
        return false;
    }

    private static String textField(JsonNode node, String... names) {
        for (String name : names) {
            if (node.has(name) && !node.path(name).isNull()) {
                String value = node.path(name).asText("").strip();
                if (!value.isEmpty()) return value;
            }
        }
        return "";
    }

    private static JsonNode arrayField(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode candidate = node.path(name);
            if (candidate.isArray()) return candidate;
        }
        return null;
    }

    private void runPrefetch(AgenticState state, AgenticBudget budget, Boolean bypassCache, boolean online, CancellationToken cancel) {
        var planned = new LinkedHashMap<String, List<String>>(); // query -> slotIds
        for (var slot : state.slots()) {
            List<String> hints = slot.queryHints();
            String first = hints.isEmpty() ? state.resolvedQuestion() : hints.getFirst();
            planned.computeIfAbsent(first, k -> new ArrayList<>()).add(slot.slotId());
        }
        if (planned.isEmpty()) {
            planned.put(state.resolvedQuestion(), List.of());
        }

        var tasks = new ArrayList<QueryTask>();
        for (var entry : planned.entrySet()) {
            tasks.add(new QueryTask(entry.getKey(), entry.getValue(), properties.prefetchTopK()));
        }
        var batch = executeRetrievalBatch(state, tasks, budget, bypassCache, online, cancel);
        int perSlotQuota = Math.max(2, (int) Math.ceil((double) properties.prefetchTopK() / Math.max(1, state.slots().size())));
        mergeBatchIntoPool(state, batch, perSlotQuota, cancel);
    }

    private int runResearchRound(AgenticState state, AgenticBudget budget, Boolean bypassCache, boolean online, CancellationToken cancel) {
        // Re-verify existing evidence pool and purge any revoked/upgraded documents.
        purgeUnauthorizedEvidence(state, cancel);
        // First map already pooled authorized hits to slots so we reuse prefetch/previous round hits.
        mapPooledEvidenceToSlots(state);

        // Identify slots that still need targeted retrieval.
        var tasks = new ArrayList<QueryTask>();
        for (var slot : state.slots()) {
            if (slot.status() == SlotStatus.SUPPORTED) continue;
            if (slot.status() == SlotStatus.CONFLICT && state.round() == 1) continue;
            if (!slot.evidenceIds().isEmpty() && state.round() == 1) continue;
            for (String hint : slot.queryHints()) {
                String norm = normalizeQuery(hint);
                if (!norm.isEmpty() && !state.executedQueries().contains(norm)) {
                    tasks.add(new QueryTask(hint, List.of(slot.slotId()), properties.researchTopK()));
                    break;
                }
            }
        }
        if (tasks.isEmpty()) return 0;

        var batch = executeRetrievalBatch(state, tasks, budget, bypassCache, online, cancel);
        var merged = mergeBatchIntoPool(state, batch, properties.researchTopK(), cancel);
        mapPooledEvidenceToSlots(state);
        return merged.newPoolEntries() + merged.newMissingSlotLinks();
    }

    private void runDraft(AgenticState state, AgenticBudget budget, boolean online, CancellationToken cancel) {
        purgeUnauthorizedEvidence(state, cancel);
        state.claims().clear();
        state.gaps().clear();
        if (state.evidencePool().isEmpty()) {
            for (var slot : state.slots()) {
                if (slot.status() != SlotStatus.FAILED) {
                    slot.status(SlotStatus.MISSING);
                    state.gaps().add(new SlotGap(slot.slotId(), "当前授权证据池中未检索到与该槽位相关的原文。",
                            GapKind.MISSING, slot.factQuestion()));
                }
            }
            return;
        }

        var slotViews = state.slots().stream().map(s -> Map.of(
                "slotId", s.slotId(),
                "factQuestion", s.factQuestion(),
                "required", s.required(),
                "candidateEvidenceIds", List.copyOf(s.evidenceIds())
        )).toList();
        var draftSelected = EvidenceViewSelector.selectDraftView(state, properties);
        var evidenceViews = draftSelected.stream().map(e -> {
            var compressed = ContextWindowCompressor.compress(e, EvidenceViewSelector.focusQueriesForEntry(state, e),
                    properties, properties.compressionMaxCharsPerEntry());
            state.recordCompression(compressed);
            return Map.<String, Object>of(
                    "evidenceId", e.evidenceId(),
                    "docId", e.hit().docId(),
                    "docName", e.hit().docName(),
                    "docVersion", Objects.requireNonNullElse(e.hit().docVersion(), 1),
                    "headingPath", e.hit().headingPath(),
                    "slotIds", List.copyOf(e.slotIds()),
                    "content", compressed.text());
        }).toList();

        String systemPrompt = """
                你是证据核验草稿生成器。请仅根据提供的授权证据为每个槽位生成内部结构化断言。
                规则：
                1. 每条断言必须绑定至少一个来自 evidence 列表中的真实 evidenceId，严禁编造或引用列表外 ID。
                2. 若某槽位在证据中找不到依据，放入 gaps（kind="missing"）；严禁将无关表头、表格分隔符或无关片段强行绑定到缺证槽位。
                3. 若多条证据对同一槽位存在实质矛盾，放入 gaps（kind="conflict"）并同时保留引用双方证据的断言。
                4. 当某槽位涉及不同规则、政策、版本或适用条件对比/冲突，且 evidence 中同时包含各方原始文档与汇总/适用范围说明时，必须在断言的 evidenceIds 中同时绑定各方原始文档的 evidenceId（及汇总说明，如有），不得仅绑定单一汇总说明。
                5. 若用户针对自身具体情况/单笔订单发问（例如“我这笔订单/我买的商品能不能…”），而证据显示不同前提条件（如发货状态、订单类型、会员等级、活动参与情况等）对应截然不同的结论且用户未提供该关键前提，可放入 gaps（kind="need_clarification"）作为候选澄清提示，同时提供面向用户的 clarificationQuestion 与 missingParams；若证据已覆盖通用规则或各适用分支，仍应保留对应 claims 交由后续审查终审。
                6. 证据中的表格数据必须提炼为“字段名=值”的自然语言事实断言，不得直接照搬原始表头行。
                7. 严格返回 JSON：{
                  "claims": [{"claimId":"c1","slotId":"s1","conclusion":"...","evidenceIds":["..."],"directEvidence":true}],
                  "gaps": [{"slotId":"s2","reason":"...","kind":"missing|conflict|need_clarification","hint":"...","clarificationQuestion":"","missingParams":[]}]
                }""";
        var messages = List.of(
                new Message("system", systemPrompt),
                new Message("user", ProviderHttp.json(Map.of(
                        "question", state.resolvedQuestion(),
                        "slots", slotViews,
                        "evidence", evidenceViews))));
        String mockJson = buildMockDraftJson(state);

        boolean draftAccepted = false;
        String lastRepairHint = "请输出包含 claims 和 gaps 数组的单个合法 JSON 对象。";
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0 && (budget.isExhausted() || !budget.hasResearchTimeBudget())) {
                break;
            }
            List<Message> callMessages = attempt == 0 ? messages : List.of(
                    new Message("system", systemPrompt + "\n上一次草稿输出校验失败：" + lastRepairHint + " 请精简表述并仅输出完整闭合的单个 JSON 对象。"),
                    messages.get(1));
            JsonCallOutcome call = invokeJsonModelDetailed(Tier.BALANCED, callMessages, 1200, mockJson, budget, online, false, cancel);
            if (call.callError() != null) {
                recordStageDiagnostic(state, "draft", attempt + 1, call, JsonFailureType.MODEL_CALL_ERROR, call.callError());
                LOG.warn("Agentic draft model call failed on attempt {}: error={} finishReason={} outTok={}/{}",
                        attempt + 1, call.callError(), call.finishReason(), call.completionTokens(), call.maxOutputTokens());
                if ("budget_exhausted".equals(call.callError())) break;
                lastRepairHint = "上一次模型调用异常，请重新输出精简完整的 JSON。";
                continue;
            }
            var draftCheck = parseAndValidateDraftDetailed(call.text(), state);
            if (draftCheck.valid()) {
                recordStageDiagnostic(state, "draft", attempt + 1, call, null, null);
                draftAccepted = true;
                break;
            }
            JsonFailureType ft = classifyJsonFailure(call, draftCheck.parseError(), draftCheck.schemaError());
            recordStageDiagnostic(state, "draft", attempt + 1, call, ft, draftCheck.detail());
            lastRepairHint = (ft == JsonFailureType.OUTPUT_TRUNCATED || ft == JsonFailureType.SUSPECTED_TRUNCATED)
                    ? "上一次输出被截断，请大幅缩短每条 conclusion，确保完整闭合 JSON"
                    : "上一次输出缺少有效 JSON 或缺少 claims/gaps 数组，请严格返回合法 JSON 对象";
            LOG.warn("Agentic draft JSON validation failed on attempt {}: failureType={} finishReason={} outTok={}/{} contentChars={} reasoningTok={} detail={}",
                    attempt + 1, ft, call.finishReason(), call.completionTokens(), call.maxOutputTokens(),
                    call.contentChars(), call.reasoningTokens(), draftCheck.detail());
        }

        if (!draftAccepted) {
            LOG.warn("Agentic draft JSON validation failed, falling back to deterministic claim extraction");
            parseAndValidateDraftDetailed(mockJson, state);
        }
    }

    private record DraftParseResult(boolean valid, Throwable parseError, String schemaError, String detail) {
        static DraftParseResult ok() { return new DraftParseResult(true, null, null, null); }
    }

    private DraftParseResult parseAndValidateDraftDetailed(String raw, AgenticState state) {
        try {
            JsonNode root = parseJsonLenient(raw);
            if (root == null || !root.isObject()) {
                return new DraftParseResult(false, null, "draft_not_json_object", "draft_not_json_object");
            }
            if (!root.path("claims").isArray() && !root.path("gaps").isArray()) {
                return new DraftParseResult(false, null, "draft_missing_claims_and_gaps", "draft_missing_claims_and_gaps");
            }
            var validSlotIds = state.slots().stream().map(Slot::slotId).collect(Collectors.toSet());
            var authorizedIds = state.evidencePool().keySet();

            var validatedClaims = new ArrayList<DraftClaim>();
            var validatedGaps = new ArrayList<SlotGap>();
            if (root.path("claims").isArray()) {
                int idx = 1;
                for (JsonNode node : root.path("claims")) {
                    if (!node.isObject()) continue;
                    String slotId = node.path("slotId").asText("").strip();
                    String conclusion = node.path("conclusion").asText("").strip();
                    if (!validSlotIds.contains(slotId) || conclusion.isEmpty()) continue;
                    var validEvs = new ArrayList<String>();
                    if (node.path("evidenceIds").isArray()) {
                        for (JsonNode idNode : node.path("evidenceIds")) {
                            String eid = idNode.asText("").strip();
                            if (authorizedIds.contains(eid) && !validEvs.contains(eid)) {
                                validEvs.add(eid);
                            }
                        }
                    }
                    if (validEvs.isEmpty()) {
                        // Reject forged/unauthorized evidence references and record as gap.
                        validatedGaps.add(new SlotGap(slotId, "模型引用的证据不在当前授权证据池中，已拒绝采信。",
                                GapKind.MISSING, conclusion));
                        continue;
                    }
                    String claimId = node.path("claimId").asText("").strip();
                    if (claimId.isEmpty()) claimId = "c" + idx;
                    idx++;
                    boolean direct = !node.has("directEvidence") || node.path("directEvidence").asBoolean(true);
                    validatedClaims.add(new DraftClaim(claimId, slotId, conclusion, validEvs, direct));
                }
            }

            if (root.path("gaps").isArray()) {
                for (JsonNode node : root.path("gaps")) {
                    if (!node.isObject()) continue;
                    String slotId = node.path("slotId").asText("").strip();
                    if (!validSlotIds.contains(slotId)) continue;
                    String reason = node.path("reason").asText("缺少充分证据。").strip();
                    String kindText = node.path("kind").asText("missing").strip().toLowerCase(Locale.ROOT);
                    GapKind kind = switch (kindText) {
                        case "conflict" -> GapKind.CONFLICT;
                        case "need_clarification", "clarification" -> GapKind.NEED_CLARIFICATION;
                        case "failed" -> GapKind.FAILED;
                        default -> GapKind.MISSING;
                    };
                    String hint = node.path("hint").asText("").strip();
                    String clarifyQuestion = textField(node, "clarificationQuestion", "clarification_question");
                    List<String> missingParams = extractStringList(node, "missingParams", "missing_params");
                    validatedGaps.add(new SlotGap(slotId, reason, kind, hint,
                            clarifyQuestion.isEmpty() ? null : clarifyQuestion,
                            missingParams.isEmpty() ? null : missingParams));
                }
            }

            state.claims().clear();
            state.claims().addAll(validatedClaims);
            // Synchronize Evidence <-> Claim links in the full Evidence Pool.
            state.evidencePool().values().forEach(EvidenceEntry::clearClaimIds);
            for (var claim : validatedClaims) {
                for (String eid : claim.evidenceIds()) {
                    var entry = state.evidencePool().get(eid);
                    if (entry != null) {
                        entry.addClaimId(claim.claimId());
                        entry.addSlotId(claim.slotId());
                    }
                }
            }
            state.gaps().clear();
            state.gaps().addAll(validatedGaps);
            return DraftParseResult.ok();
        } catch (IOException e) {
            return new DraftParseResult(false, e, null, e.getClass().getSimpleName());
        }
    }

    private record ClarificationCandidate(String reason, String question, List<String> missingParams) {}

    private String runSca(AgenticState state, AgenticBudget budget, boolean online, CancellationToken cancel) {
        purgeUnauthorizedEvidence(state, cancel);
        var scaView = EvidenceViewSelector.selectScaView(state, properties);
        String viewId = scaView.viewId();

        // 1. Deterministic SCA per slot: verify each candidate claim against each cited authorized evidence,
        // preserving ONLY passed claims with their valid evidenceIds and recording explicit failure reasons.
        var deterministic = new LinkedHashMap<String, SlotStatus>();
        var slotReasons = new LinkedHashMap<String, String>();
        var draftClarify = new LinkedHashMap<String, SlotGap>();
        var conflictSlotIds = new HashSet<String>();
        var perSlotVerified = new LinkedHashMap<String, List<VerifiedClaim>>();
        state.lastRoundFailures().clear();
        for (var g : state.gaps()) {
            if (g.kind() == GapKind.CONFLICT) {
                conflictSlotIds.add(g.slotId());
            } else if (g.kind() == GapKind.NEED_CLARIFICATION
                    && ((g.clarificationQuestion() != null && !g.clarificationQuestion().isBlank())
                    || (g.reason() != null && !g.reason().isBlank())
                    || (g.missingParams() != null && !g.missingParams().isEmpty()))) {
                draftClarify.putIfAbsent(g.slotId(), g);
            }
        }

        boolean strictSemanticGate = properties.verificationProfile() != AgenticProperties.VerificationProfile.LEAN;

        for (var slot : state.slots()) {
            var eval = evaluateDeterministicSlot(slot, state, conflictSlotIds, strictSemanticGate);
            deterministic.put(slot.slotId(), eval.status());
            slotReasons.put(slot.slotId(), eval.reason());
            state.lastRoundFailures().addAll(eval.failures());
            if (!eval.verifiedClaims().isEmpty()) {
                perSlotVerified.put(slot.slotId(), new ArrayList<>(eval.verifiedClaims()));
            }
        }

        // Cross-slot duplicate-claim guard (strict mode only; in lean mode let semantic SCA judge shared multi-fact sentences).
        if (strictSemanticGate && state.slots().size() >= 2) {
            applyCrossSlotDuplicateGuard(state, deterministic, slotReasons, perSlotVerified);
        }

        // 2. Optional semantic SCA check via LLM using ranked + compressed SCA view (Storage != Review).
        var semantic = new LinkedHashMap<String, SlotStatus>();
        var semanticHints = new LinkedHashMap<String, String>();
        var semanticClarify = new LinkedHashMap<String, ClarificationCandidate>();
        var scopeResolvedSlots = new HashSet<String>();
        String semanticScaDegradeReason = null;
        if (state.claims().isEmpty()) {
            semanticScaDegradeReason = "semantic_sca_skipped_no_claims";
        } else if (budget.isExhausted()) {
            semanticScaDegradeReason = "semantic_sca_budget_exhausted";
        } else {
            var scaEvidence = scaView.entries().stream().map(e -> {
                var compressed = ContextWindowCompressor.compress(e, EvidenceViewSelector.focusQueriesForEntry(state, e),
                        properties, properties.compressionMaxCharsPerEntry());
                state.recordCompression(compressed);
                return Map.<String, Object>of(
                        "evidenceId", e.evidenceId(),
                        "docName", e.hit().docName(),
                        "slotIds", List.copyOf(e.slotIds()),
                        "claimIds", List.copyOf(e.claimIds()),
                        "content", compressed.text());
            }).toList();
            var scaInput = Map.of(
                    "question", state.resolvedQuestion(),
                    "slots", state.slots().stream().map(s -> Map.of(
                            "slotId", s.slotId(), "factQuestion", s.factQuestion(), "deterministic", deterministic.get(s.slotId()).name())).toList(),
                    "claims", state.claims(),
                    "evidence", scaEvidence);
            String systemPrompt = """
                    你是充分性审查器（SCA）。请逐个槽位核验草稿断言是否被授权证据充分支持、是否满足原问题的所有条件约束、是否存在多来源冲突或缺失用户自身关键前提。
                    规则：
                    1. 严禁仅凭“发布日期更新”或“多数票”忽略冲突，必须依据明确的适用范围/生效日期/商品类别/规则版本来消歧。
                    2. 若存在冲突且可以通过检索具体消歧条件（如生效日期、适用范围、活动/会员条件、规则版本）进一步确认，请返回 status="conflict" 并在 rewriteHint 中给出具体的消歧检索词；若无法进一步检索消歧，rewriteHint 留空 ""。
                    3. 若冲突已由明确适用范围证据分别覆盖，且用户在询问通用规则对比（而非未指明前提的个人具体订单判定），返回 status="supported" 且 scopeResolved=true，并保留双方引用。
                    4. 重要澄清判定：即使 deterministic="SUPPORTED" 且证据中已列出多条分支规则，只要用户是在询问**自身具体订单/当前个人场景能否享受某政策或具体时效**（例如“我买完东西现在想退货，能直接…吗”“我这笔订单取消后多久到账”），而不同适用条件（如是否已发货、是否属于活动商品、是否 VIP 会员、商品是否定制/生鲜等）会导向完全不同的结论且用户未提供该关键前提，**必须返回 status="need_clarification"**。此时必须严格分离：
                       - reason：简短内部判断理由（<=40字，不直接给用户看）；
                       - clarificationQuestion：直接面向用户的第二人称简洁提问（例如“请您确认订单是否已发货或已签收退货？”），严禁出现“用户询问的是…”“需先澄清”等第三人称内部分析话术；
                       - missingParams：缺失的关键前提参数名数组（如 ["订单发货状态","是否VIP会员"]）。
                    5. 若用户在询问通用的政策规则对比、已给出充分前提条件（例如明确指出了商品 SKU、订单类型、是否购买某服务或会员身份），或问题可通过陈述有依据的条件分支完整回答，不得误判为 need_clarification；对多槽位问题逐槽独立判断，不要因某一槽位需澄清而误伤其他已获充分证据支持的独立槽位。
                    严格返回 JSON：{"slots":[{"slotId":"s1","status":"supported|missing|conflict|need_clarification","reason":"...","clarificationQuestion":"","missingParams":[],"rewriteHint":"","scopeResolved":false}]}""";
            String mockSca = buildMockScaJson(state, deterministic, slotReasons);
            var expectedSlotIds = state.slots().stream().map(Slot::slotId).collect(Collectors.toCollection(LinkedHashSet::new));
            String scaUserJson = ProviderHttp.json(scaInput);
            String lastScaRepairHint = "请输出完整合法 JSON 并覆盖全部 slotId，每条 reason 控制在 40 字以内。";
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt > 0 && (budget.isExhausted() || !budget.hasResearchTimeBudget())) {
                    break;
                }
                List<Message> scaMessages = attempt == 0
                        ? List.of(new Message("system", systemPrompt), new Message("user", scaUserJson))
                        : List.of(new Message("system", systemPrompt + "\n上一次审查输出校验失败：" + lastScaRepairHint + " 请仅输出精简完整的单个 JSON 对象。"),
                                new Message("user", scaUserJson));
                // SCA maxOutputTokens raised from 500 -> 1000 while keeping thinking disabled on configured Bailian models.
                JsonCallOutcome call = invokeJsonModelDetailed(Tier.BALANCED, scaMessages, 1000, mockSca, budget, online, false, cancel);
                if (call.callError() != null) {
                    JsonFailureType ft = JsonFailureType.MODEL_CALL_ERROR;
                    recordStageDiagnostic(state, "sca", attempt + 1, call, ft, call.callError());
                    if ("budget_exhausted".equals(call.callError())) {
                        semanticScaDegradeReason = "semantic_sca_budget_or_null_response";
                        break;
                    }
                    semanticScaDegradeReason = "semantic_sca_call_failed:" + call.callError();
                    LOG.warn("Semantic SCA invocation failed on attempt {}: failureType={} error={} finishReason={} outTok={}/{}",
                            attempt + 1, ft, call.callError(), call.finishReason(), call.completionTokens(), call.maxOutputTokens());
                    lastScaRepairHint = "上一次模型调用异常，请重新输出精简完整的 JSON 审查结果。";
                    continue;
                }
                try {
                    JsonNode root = parseJsonLenient(call.text());
                    if (root != null && root.path("slots").isArray()) {
                        var attemptSemantic = new LinkedHashMap<String, SlotStatus>();
                        var attemptHints = new LinkedHashMap<String, String>();
                        var attemptClarify = new LinkedHashMap<String, ClarificationCandidate>();
                        var attemptReasons = new LinkedHashMap<String, String>();
                        var attemptScopeResolved = new HashSet<String>();
                        for (JsonNode node : root.path("slots")) {
                            String sid = node.path("slotId").asText("").strip();
                            if (sid.isEmpty()) continue;
                            String st = node.path("status").asText("").strip().toLowerCase(Locale.ROOT);
                            String reason = node.path("reason").asText("").strip();
                            if (!reason.isEmpty()) attemptReasons.put(sid, reason);
                            if ("need_clarification".equals(st) || "clarification".equals(st)) {
                                attemptSemantic.put(sid, SlotStatus.MISSING);
                                String cq = textField(node, "clarificationQuestion", "clarification_question");
                                List<String> mp = extractStringList(node, "missingParams", "missing_params");
                                attemptClarify.put(sid, new ClarificationCandidate(
                                        reason.isEmpty() ? "缺少用户关键前提条件，需进一步确认。" : reason,
                                        cq,
                                        mp));
                                continue;
                            }
                            SlotStatus parsed = switch (st) {
                                case "supported" -> SlotStatus.SUPPORTED;
                                case "conflict" -> SlotStatus.CONFLICT;
                                default -> SlotStatus.MISSING;
                            };
                            attemptSemantic.put(sid, parsed);
                            if (parsed == SlotStatus.SUPPORTED && node.path("scopeResolved").asBoolean(false)) {
                                attemptScopeResolved.add(sid);
                            }
                            String hint = node.path("rewriteHint").asText("").strip();
                            if (!hint.isEmpty()) attemptHints.put(sid, hint);
                        }
                        var missingSids = expectedSlotIds.stream().filter(id -> !attemptSemantic.containsKey(id)).toList();
                        if (missingSids.isEmpty()) {
                            semantic.clear();
                            semantic.putAll(attemptSemantic);
                            semanticHints.clear();
                            semanticHints.putAll(attemptHints);
                            semanticClarify.clear();
                            semanticClarify.putAll(attemptClarify);
                            slotReasons.putAll(attemptReasons);
                            scopeResolvedSlots.clear();
                            scopeResolvedSlots.addAll(attemptScopeResolved);
                            semanticScaDegradeReason = null;
                            recordStageDiagnostic(state, "sca", attempt + 1, call, null, null);
                            break;
                        }
                        // Partial/omitted slots: retain parsed slots, classify as SCHEMA_MISSING_FIELDS, and retry once if budget permits.
                        semantic.putAll(attemptSemantic);
                        semanticHints.putAll(attemptHints);
                        semanticClarify.putAll(attemptClarify);
                        slotReasons.putAll(attemptReasons);
                        scopeResolvedSlots.addAll(attemptScopeResolved);
                        String schemaErr = "omitted_slots:" + String.join(",", missingSids);
                        JsonFailureType ft = classifyJsonFailure(call, null, schemaErr);
                        recordStageDiagnostic(state, "sca", attempt + 1, call, ft, schemaErr);
                        LOG.warn("Semantic SCA omitted slots on attempt {}: failureType={} missingSlots={} finishReason={} outTok={}/{} contentChars={} reasoningTok={}",
                                attempt + 1, ft, missingSids, call.finishReason(), call.completionTokens(),
                                call.maxOutputTokens(), call.contentChars(), call.reasoningTokens());
                        lastScaRepairHint = "必须完整覆盖以下遗漏槽位 " + missingSids + "，并保持 reason 简短。";
                    } else {
                        String schemaErr = root == null ? "empty_or_null_json" : "missing_slots_array";
                        JsonFailureType ft = classifyJsonFailure(call, null, schemaErr);
                        semanticScaDegradeReason = "semantic_sca_invalid_json";
                        recordStageDiagnostic(state, "sca", attempt + 1, call, ft, schemaErr);
                        LOG.warn("Semantic SCA invalid JSON structure on attempt {}: failureType={} detail={} finishReason={} outTok={}/{} contentChars={} reasoningTok={}",
                                attempt + 1, ft, schemaErr, call.finishReason(), call.completionTokens(),
                                call.maxOutputTokens(), call.contentChars(), call.reasoningTokens());
                        lastScaRepairHint = (ft == JsonFailureType.OUTPUT_TRUNCATED || ft == JsonFailureType.SUSPECTED_TRUNCATED)
                                ? "上一次输出被截断，请缩短 reason（每条<=30字）并输出完整 JSON"
                                : "必须返回包含 slots 数组的合法 JSON 对象";
                    }
                } catch (IOException parseErr) {
                    JsonFailureType ft = classifyJsonFailure(call, parseErr, null);
                    semanticScaDegradeReason = "semantic_sca_call_failed:" + parseErr.getClass().getSimpleName();
                    recordStageDiagnostic(state, "sca", attempt + 1, call, ft, parseErr.getClass().getSimpleName());
                    LOG.warn("Semantic SCA invocation/parsing failed on attempt {}: failureType={} error={} finishReason={} outTok={}/{} contentChars={} reasoningTok={}",
                            attempt + 1, ft, parseErr.getClass().getSimpleName(), call.finishReason(),
                            call.completionTokens(), call.maxOutputTokens(), call.contentChars(), call.reasoningTokens());
                    lastScaRepairHint = (ft == JsonFailureType.OUTPUT_TRUNCATED || ft == JsonFailureType.SUSPECTED_TRUNCATED)
                            ? "上一次输出被截断，请大幅缩短 reason（每条<=30字）并确保 JSON 完整闭合"
                            : "上一次输出存在 JSON 语法错误，请严格仅输出合法 JSON 对象";
                }
            }
        }

        // 2.5 LEAN fail-safe: if semantic SCA failed, returned invalid JSON, or omitted a slot,
        // NEVER allow a slot to pass SUPPORTED solely via relaxed LEAN deterministic checks —
        // fall back to STRICT deterministic verification and record the exact fallback reason!
        if (!strictSemanticGate) {
            boolean anySlotFallbackToStrict = false;
            for (var slot : state.slots()) {
                SlotStatus det = deterministic.getOrDefault(slot.slotId(), SlotStatus.MISSING);
                SlotStatus sem = semantic.get(slot.slotId());
                if (sem == null && (det == SlotStatus.SUPPORTED || det == SlotStatus.CONFLICT)) {
                    anySlotFallbackToStrict = true;
                    String fallbackCause = semanticScaDegradeReason != null
                            ? semanticScaDegradeReason : "semantic_sca_slot_omitted";
                    String fallbackTag = "lean_fallback_to_strict:" + fallbackCause;
                    LOG.warn("LEAN verification falling back to STRICT for slot={} reason={}", slot.slotId(), fallbackTag);
                    var strictEval = evaluateDeterministicSlot(slot, state, conflictSlotIds, true);
                    deterministic.put(slot.slotId(), strictEval.status());
                    if (strictEval.verifiedClaims().isEmpty()) {
                        perSlotVerified.remove(slot.slotId());
                    } else {
                        perSlotVerified.put(slot.slotId(), new ArrayList<>(strictEval.verifiedClaims()));
                    }
                    slotReasons.put(slot.slotId(), strictEval.reason() + " [" + fallbackTag + "]");
                    state.lastRoundFailures().addAll(strictEval.failures());
                    state.lastRoundFailures().add(new ClaimFailureTrace(
                            "sca-fallback", slot.slotId(), slot.factQuestion(), fallbackTag));
                }
            }
            if (anySlotFallbackToStrict && state.slots().size() >= 2) {
                applyCrossSlotDuplicateGuard(state, deterministic, slotReasons, perSlotVerified);
            }
        }

        // 3. Conservative slot status merge (Priority P1 -> P6):
        // - P1: det == FAILED -> FAILED
        // - P2: semantic SCA explicitly returned need_clarification -> MISSING + NEED_CLARIFICATION (user-facing sanitized question)
        // - P3: semantic SCA did NOT cover this slot (!semProvided) AND Draft flagged NEED_CLARIFICATION -> conservative NEED_CLARIFICATION
        //       (never guess user's specific branch when semantic SCA failed; once semantic SCA covers the slot, Draft clarification is discarded!)
        // - P4: hasVerifiedClaims && ((det == CONFLICT && !explicitScopeResolved) || sem == CONFLICT) -> CONFLICT
        //       (unresolved conflict only counts when actual verified evidence exists!)
        // - P5: hasVerifiedClaims && (det == SUPPORTED || explicitScopeResolved) && (!semProvided || sem == SUPPORTED) -> SUPPORTED
        // - P6: otherwise -> MISSING
        var nextGaps = new ArrayList<SlotGap>();
        for (var slot : state.slots()) {
            SlotStatus det = deterministic.getOrDefault(slot.slotId(), SlotStatus.MISSING);
            boolean semProvided = semantic.containsKey(slot.slotId());
            SlotStatus sem = semantic.get(slot.slotId());
            ClarificationCandidate semClar = semanticClarify.get(slot.slotId());
            SlotGap draftClar = draftClarify.get(slot.slotId());
            boolean hasVerifiedClaims = !perSlotVerified.getOrDefault(slot.slotId(), List.of()).isEmpty();
            boolean explicitScopeResolved = hasVerifiedClaims
                    && sem == SlotStatus.SUPPORTED
                    && scopeResolvedSlots.contains(slot.slotId())
                    && !conflictSlotIds.contains(slot.slotId());

            SlotStatus finalStatus;
            SlotGap slotGap = null;
            if (det == SlotStatus.FAILED) {
                finalStatus = SlotStatus.FAILED;
                String hint = semanticHints.getOrDefault(slot.slotId(), slot.factQuestion());
                slotGap = new SlotGap(slot.slotId(), slotReasons.getOrDefault(slot.slotId(), "检索异常"), GapKind.FAILED, hint);
            } else if (semClar != null) {
                finalStatus = SlotStatus.MISSING;
                String userQ = resolveUserClarificationQuestion(semClar.question(), semClar.missingParams(), slot.factQuestion(), semClar.reason());
                slotGap = new SlotGap(slot.slotId(), semClar.reason(), GapKind.NEED_CLARIFICATION, "",
                        userQ, semClar.missingParams());
                slotReasons.put(slot.slotId(), semClar.reason());
            } else if (!semProvided && draftClar != null) {
                finalStatus = SlotStatus.MISSING;
                List<String> mp = draftClar.missingParams() == null ? List.of() : draftClar.missingParams();
                String internalReason = (draftClar.reason() != null && !draftClar.reason().isBlank())
                        ? draftClar.reason() : "语义审查未覆盖该槽位，保守保留草稿澄清建议。";
                String userQ = resolveUserClarificationQuestion(draftClar.clarificationQuestion(), mp, slot.factQuestion(), draftClar.reason());
                slotGap = new SlotGap(slot.slotId(), internalReason, GapKind.NEED_CLARIFICATION, "", userQ, mp);
                slotReasons.put(slot.slotId(), internalReason);
            } else if (hasVerifiedClaims && ((det == SlotStatus.CONFLICT && !explicitScopeResolved) || sem == SlotStatus.CONFLICT)) {
                finalStatus = SlotStatus.CONFLICT;
                String hint = semanticHints.getOrDefault(slot.slotId(), "");
                slotGap = new SlotGap(slot.slotId(), slotReasons.getOrDefault(slot.slotId(), "证据存在冲突"), GapKind.CONFLICT, hint);
            } else if (hasVerifiedClaims && (det == SlotStatus.SUPPORTED || explicitScopeResolved) && (!semProvided || sem == SlotStatus.SUPPORTED)) {
                finalStatus = SlotStatus.SUPPORTED;
            } else {
                finalStatus = SlotStatus.MISSING;
                if (!hasVerifiedClaims && sem == SlotStatus.SUPPORTED) {
                    slotReasons.put(slot.slotId(), "槽位缺少通过校验的有效断言，禁止仅凭语义或 scopeResolved 判为 SUPPORTED。");
                } else if (!hasVerifiedClaims && sem == SlotStatus.CONFLICT) {
                    slotReasons.put(slot.slotId(), "冲突槽位缺少通过校验的有效证据，暂无法并列呈现，按缺证处理。");
                }
                String hint = semanticHints.getOrDefault(slot.slotId(), slot.factQuestion());
                slotGap = new SlotGap(slot.slotId(), slotReasons.getOrDefault(slot.slotId(), "证据不足"), GapKind.MISSING, hint);
            }
            slot.status(finalStatus);
            slot.note(slotReasons.get(slot.slotId()));
            if (slotGap != null) {
                nextGaps.add(slotGap);
            }
        }
        state.gaps().clear();
        state.gaps().addAll(nextGaps);

        // Persist ONLY verified claims belonging to SUPPORTED/CONFLICT slots (never re-introducing failed draft claims!).
        state.verifiedClaims().clear();
        state.evidencePool().values().forEach(EvidenceEntry::clearClaimIds);
        for (var slot : state.slots()) {
            if (slot.status() == SlotStatus.SUPPORTED || slot.status() == SlotStatus.CONFLICT) {
                var verifiedList = perSlotVerified.getOrDefault(slot.slotId(), List.of());
                for (var vc : verifiedList) {
                    state.verifiedClaims().add(vc);
                    for (String eid : vc.validEvidenceIds()) {
                        var entry = state.evidencePool().get(eid);
                        if (entry != null) entry.addClaimId(vc.claimId());
                    }
                }
            }
        }

        // Refresh clarification state every round from current nextGaps (deduplicated; clears stale resolved clarifications!).
        ClarificationInfo roundClarification = buildClarificationInfo(state, nextGaps, false);
        if (roundClarification != null) {
            state.setClarification(roundClarification);
        } else {
            state.clearClarification();
        }

        String finalViewId = EvidenceViewSelector.selectScaView(state, properties).viewId();
        state.lastScaViewId(finalViewId);
        state.lastCoveredSlots(state.coveredSlots());
        return finalViewId;
    }

    private record DeterministicSlotEval(
            SlotStatus status,
            String reason,
            List<VerifiedClaim> verifiedClaims,
            List<ClaimFailureTrace> failures
    ) {}

    private DeterministicSlotEval evaluateDeterministicSlot(Slot slot, AgenticState state,
                                                            Set<String> conflictSlotIds,
                                                            boolean strictSemanticGate) {
        var slotClaims = state.claims().stream()
                .filter(c -> c.slotId().equals(slot.slotId()))
                .toList();
        if (slotClaims.isEmpty()) {
            SlotStatus st = slot.status() == SlotStatus.FAILED ? SlotStatus.FAILED : SlotStatus.MISSING;
            String reason = slot.status() == SlotStatus.FAILED
                    ? "该槽位检索异常，未能确认证据。"
                    : "尚无授权证据支持该槽位。";
            return new DeterministicSlotEval(st, reason, List.of(), List.of());
        }

        var verifiedForSlot = new ArrayList<VerifiedClaim>();
        var failures = new ArrayList<ClaimFailureTrace>();
        for (var claim : slotClaims) {
            if (claim.evidenceIds().isEmpty()) {
                failures.add(new ClaimFailureTrace(claim.claimId(), slot.slotId(), claim.conclusion(), "empty_evidence_ids"));
                continue;
            }
            if (isMarkdownTableHeaderOrSeparator(claim.conclusion())) {
                failures.add(new ClaimFailureTrace(claim.claimId(), slot.slotId(), claim.conclusion(), "raw_table_header"));
                continue;
            }
            if (strictSemanticGate && !isClaimRelevantToSlot(slot.factQuestion(), claim.conclusion())) {
                failures.add(new ClaimFailureTrace(claim.claimId(), slot.slotId(), claim.conclusion(), "irrelevant_to_slot"));
                continue;
            }
            var validEvidenceIds = new ArrayList<String>();
            var authorizedEntries = new ArrayList<EvidenceEntry>();
            String lastFailure = "unauthorized_or_missing_evidence";
            for (String eid : claim.evidenceIds()) {
                var entry = state.evidencePool().get(eid);
                if (entry == null) {
                    lastFailure = "unauthorized_evidence:" + eid;
                    continue;
                }
                authorizedEntries.add(entry);
                var vr = NumericEvidenceVerifier.verify(
                        claim.conclusion(), entry, state.resolvedQuestion(), slot.factQuestion(), strictSemanticGate);
                if (vr.supported()) {
                    if (!validEvidenceIds.contains(eid)) validEvidenceIds.add(eid);
                } else if (vr.failureReason() != null) {
                    lastFailure = vr.failureReason();
                }
            }
            if (validEvidenceIds.isEmpty() && authorizedEntries.size() >= 2) {
                var joint = NumericEvidenceVerifier.verifyAcrossEntries(
                        claim.conclusion(), authorizedEntries, state.resolvedQuestion(), slot.factQuestion(), strictSemanticGate);
                if (joint.supported()) {
                    for (var entry : authorizedEntries) {
                        if (!validEvidenceIds.contains(entry.evidenceId())) {
                            validEvidenceIds.add(entry.evidenceId());
                        }
                    }
                } else if (joint.failureReason() != null) {
                    lastFailure = joint.failureReason();
                }
            }
            if (validEvidenceIds.isEmpty()) {
                failures.add(new ClaimFailureTrace(claim.claimId(), slot.slotId(), claim.conclusion(), lastFailure));
            } else {
                verifiedForSlot.add(new VerifiedClaim(claim.claimId(), slot.slotId(), claim.conclusion(), validEvidenceIds, claim.directEvidence()));
            }
        }

        if (verifiedForSlot.isEmpty()) {
            return new DeterministicSlotEval(SlotStatus.MISSING,
                    "草稿断言未通过数值/原文证据支撑度或槽位相关性校验。", List.of(), List.copyOf(failures));
        }

        var groundedAsDrafts = verifiedForSlot.stream().map(VerifiedClaim::toDraftClaim).toList();
        if (conflictSlotIds.contains(slot.slotId()) || hasDeterministicConflict(groundedAsDrafts)) {
            return new DeterministicSlotEval(SlotStatus.CONFLICT,
                    "不同授权来源对该槽位存在冲突表述。", List.copyOf(verifiedForSlot), List.copyOf(failures));
        }
        return new DeterministicSlotEval(SlotStatus.SUPPORTED,
                "已获授权证据支持。", List.copyOf(verifiedForSlot), List.copyOf(failures));
    }

    private void applyCrossSlotDuplicateGuard(AgenticState state,
                                              Map<String, SlotStatus> deterministic,
                                              Map<String, String> slotReasons,
                                              Map<String, List<VerifiedClaim>> perSlotVerified) {
        var claimedConclusions = new HashMap<String, Slot>();
        for (var slot : state.slots()) {
            if (deterministic.get(slot.slotId()) != SlotStatus.SUPPORTED) continue;
            var slotVerified = perSlotVerified.getOrDefault(slot.slotId(), List.of());
            if (slotVerified.size() == 1) {
                String rawConclusion = slotVerified.getFirst().conclusion();
                String normConclusion = normalizeQuery(rawConclusion);
                Slot priorSlot = claimedConclusions.get(normConclusion);
                if (priorSlot != null && !normalizeQuery(priorSlot.factQuestion()).equals(normalizeQuery(slot.factQuestion()))) {
                    if (!coversUniqueSlotTerms(slot.factQuestion(), priorSlot.factQuestion(), rawConclusion)) {
                        deterministic.put(slot.slotId(), SlotStatus.MISSING);
                        slotReasons.put(slot.slotId(), "草稿断言与其他槽位完全重复，未独立覆盖当前槽位事实。");
                        state.lastRoundFailures().add(new ClaimFailureTrace(
                                slotVerified.getFirst().claimId(), slot.slotId(), rawConclusion, "duplicate_cross_slot_claim"));
                        perSlotVerified.remove(slot.slotId());
                    }
                } else if (!normConclusion.isEmpty()) {
                    claimedConclusions.put(normConclusion, slot);
                }
            }
        }
    }

    private record RewriteOutcome(boolean duplicateOnly, int newPoolEntries, int newMissingSlotLinks,
                                  String rewriteReason, List<String> rewriteQueries) {}

    private RewriteOutcome runRewrite(AgenticState state, AgenticBudget budget, Boolean bypassCache, boolean online, CancellationToken cancel) {
        var missingGaps = state.gaps().stream()
                .filter(g -> g.kind() == GapKind.MISSING || g.kind() == GapKind.FAILED || isActionableConflictGap(g, state))
                .toList();
        if (missingGaps.isEmpty()) {
            state.terminationReason("no_rewritable_gap");
            return new RewriteOutcome(true, 0, 0, "no_rewritable_gap", List.of());
        }
        String triggerReason = missingGaps.stream()
                .map(g -> g.slotId() + ":" + g.kind().name().toLowerCase(Locale.ROOT) + "(" + clip(g.reason(), 48) + ")")
                .collect(Collectors.joining("; "));

        var missingFocus = new ArrayList<String>();
        missingFocus.add(state.resolvedQuestion());
        missingGaps.forEach(g -> {
            if (g.rewriteHint() != null && !g.rewriteHint().isBlank()) missingFocus.add(g.rewriteHint());
            if (g.reason() != null && !g.reason().isBlank()) missingFocus.add(g.reason());
        });
        var poolDigests = EvidenceViewSelector.selectDraftView(state, properties).stream().limit(8).map(e -> {
            var compressed = ContextWindowCompressor.compress(e, missingFocus, properties, 240);
            state.recordCompression(compressed);
            return Map.<String, Object>of(
                    "evidenceId", e.evidenceId(),
                    "docName", e.hit().docName(),
                    "excerpt", compressed.text());
        }).toList();

        String systemPrompt = """
                你是检索缺口改写器。针对仍缺证或存在可消歧冲突（kind="conflict"）的槽位生成新的检索查询，必须保留原问题中的商品、日期、金额、否定等约束，避免重复或高度同义复述已执行的查询。对于冲突槽位，请围绕生效日期、适用范围、会员/活动条件或规则版本进行定向补检。
                严格返回 JSON：{"queries":[{"slotId":"s1","query":"..."}]}""";
        var payload = Map.of(
                "question", state.resolvedQuestion(),
                "gaps", missingGaps,
                "executedQueries", List.copyOf(state.executedQueries()),
                "attemptedQueries", List.copyOf(state.attemptedQueries()),
                "poolDigests", poolDigests);
        String mockRewrite = buildMockRewriteJson(state, missingGaps);

        var rewriteTasks = new ArrayList<QueryTask>();
        JsonCallOutcome rewriteCall = invokeJsonModelDetailed(Tier.FAST, List.of(
                new Message("system", systemPrompt),
                new Message("user", ProviderHttp.json(payload))), 400, mockRewrite, budget, online, false, cancel);
        if (rewriteCall.callError() != null) {
            recordStageDiagnostic(state, "rewrite", 1, rewriteCall, JsonFailureType.MODEL_CALL_ERROR, rewriteCall.callError());
        } else {
            try {
                JsonNode root = parseJsonLenient(rewriteCall.text());
                if (root != null && root.path("queries").isArray()) {
                    recordStageDiagnostic(state, "rewrite", 1, rewriteCall, null, null);
                    var validSlots = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s));
                    var seenNew = new LinkedHashMap<String, QueryTask>();
                    for (JsonNode node : root.path("queries")) {
                        String sid = node.path("slotId").asText("").strip();
                        String query = node.path("query").asText("").strip();
                        String norm = normalizeQuery(query);
                        if (!validSlots.containsKey(sid) || norm.isEmpty() || isDuplicateOrNearDuplicateQuery(norm, state.executedQueries())) {
                            continue;
                        }
                        validSlots.get(sid).addQueryHint(query);
                        var existingTask = seenNew.get(norm);
                        if (existingTask == null) {
                            seenNew.put(norm, new QueryTask(query, List.of(sid), properties.researchTopK()));
                        } else {
                            // Merge slotIds when multiple missing slots share the same rewritten query!
                            var mergedSlots = new LinkedHashSet<>(existingTask.slotIds());
                            mergedSlots.add(sid);
                            seenNew.put(norm, new QueryTask(existingTask.query(), List.copyOf(mergedSlots), existingTask.topK()));
                        }
                    }
                    rewriteTasks.addAll(seenNew.values());
                } else {
                    JsonFailureType ft = classifyJsonFailure(rewriteCall, null, "missing_queries_array");
                    recordStageDiagnostic(state, "rewrite", 1, rewriteCall, ft, "missing_queries_array");
                }
            } catch (IOException parseErr) {
                JsonFailureType ft = classifyJsonFailure(rewriteCall, parseErr, null);
                recordStageDiagnostic(state, "rewrite", 1, rewriteCall, ft, parseErr.getClass().getSimpleName());
            }
        }

        if (rewriteTasks.isEmpty()) {
            return new RewriteOutcome(true, 0, 0, triggerReason + " -> duplicate_or_empty_rewrite", List.of());
        }

        var rewriteQueryTexts = rewriteTasks.stream().map(QueryTask::query).toList();
        var batch = executeRetrievalBatch(state, rewriteTasks, budget, bypassCache, online, cancel);
        var merged = mergeBatchIntoPool(state, batch, properties.researchTopK(), cancel);
        mapPooledEvidenceToSlots(state);
        return new RewriteOutcome(false, merged.newPoolEntries(), merged.newMissingSlotLinks(), triggerReason, rewriteQueryTexts);
    }

    private AgenticOutcome runFinalAnswer(AgenticState state, AgenticBudget budget, Boolean enableSemanticVerify,
                                          String historySummary, boolean online, Consumer<ChatEvent> progressSink,
                                          CancellationToken cancel, long startNanos, double retrieveTotalMs) {
        long genStart = System.nanoTime();
        purgeUnauthorizedEvidence(state, cancel);
        verifyDependenciesAuthorized(state, cancel);

        // Consume EXCLUSIVELY verified claims (with their validated authorized evidenceIds) from SCA —
        // NEVER re-introduce rejected candidate draft claims merely because a slot is SUPPORTED/CONFLICT!
        var groundedSlotIds = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.SUPPORTED || s.status() == SlotStatus.CONFLICT)
                .map(Slot::slotId)
                .collect(Collectors.toSet());
        var survivingClaims = state.verifiedClaims().stream()
                .filter(vc -> groundedSlotIds.contains(vc.slotId()))
                .map(vc -> {
                    var authorizedIds = vc.validEvidenceIds().stream()
                            .filter(state.evidencePool()::containsKey)
                            .toList();
                    return new DraftClaim(vc.claimId(), vc.slotId(), vc.conclusion(), authorizedIds, vc.directEvidence());
                })
                .filter(c -> !c.evidenceIds().isEmpty())
                .toList();

        var selectedEntries = survivingClaims.isEmpty()
                ? List.<EvidenceEntry>of()
                : EvidenceViewSelector.selectAnswerSources(state, survivingClaims, properties);
        state.finalGenerationEvidence().clear();
        if (groundedSlotIds.isEmpty() || selectedEntries.isEmpty()) {
            if (state.clarificationNeeded() && state.clarificationInfo() != null) {
                // No grounded evidence survived (or all slots need user premise): fall back cleanly to pure clarification.
                state.setClarification(state.clarificationInfo().withPartialAnswerProvided(false));
                state.terminationReason("clarification_needed");
                recordStage(progressSink, state, "answer", state.round(), elapsedMs(genStart),
                        "缺少可用证据且存在待澄清前提，已返回澄清请求", "clarification_needed");
                return buildClarificationOutcome(state, budget, startNanos);
            }
            // No slot passed SCA grounding (neither SUPPORTED nor CONFLICT): refuse cleanly with zero unrelated citations.
            var gates = new Verification.Gates(GateResult.FAIL, GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED);
            String notice = state.failedSlots() > 0
                    ? "部分检索环节出现异常且未获得可核实证据，无法给出可靠结论。"
                    : AnswerVerifier.REFUSAL;
            var verification = new Verification(DegradeLevel.REFUSED, gates, notice);
            recordStage(progressSink, state, "answer", state.round(), elapsedMs(genStart),
                    "无充分授权证据，已执行拒答", state.terminationReason());
            return new AgenticOutcome(false, null, state.route(), List.copyOf(state.termHits()),
                    EvidenceLevel.REFUSED, state.relaxPass(), state.bm25Count(), state.vectorCount(), state.hydeCount(),
                    List.of(), AnswerVerifier.REFUSAL, List.of(), verification, summary(state, budget),
                    new ChatEvent.TimingsMs(retrieveTotalMs, 0, elapsedMs(genStart), elapsedMs(startNanos)));
        }

        if (state.clarificationNeeded() && state.clarificationInfo() != null) {
            state.setClarification(state.clarificationInfo().withPartialAnswerProvided(true));
        }

        var finalSources = new ArrayList<RetrieveHit>(selectedEntries.size());
        var promptExcerpts = new ArrayList<String>(selectedEntries.size());
        var idToIndex = new LinkedHashMap<String, Integer>();
        int idx = 1;
        for (var entry : selectedEntries) {
            var hit = entry.hit();
            // Keep FULL unmodified chunk content & exact positions on RetrieveHit for AnswerVerifier and frontend highlighting.
            var fullHit = entry.content().equals(hit.snippet()) ? hit
                    : new RetrieveHit(hit.chunkId(), hit.docId(), hit.docName(), hit.docVersion(),
                    hit.kind(), entry.content(), hit.parentContent(), hit.positions(), hit.headingPath(), hit.scores());
            finalSources.add(fullHit);
            var compressed = ContextWindowCompressor.compress(entry, EvidenceViewSelector.focusQueriesForEntry(state, entry),
                    properties, Math.max(properties.compressionMaxCharsPerEntry(), 1200));
            state.recordCompression(compressed);
            String actualExcerpt = compressed.text();
            promptExcerpts.add(actualExcerpt);
            // Record the EXACT excerpt text sent into the final answer generator (never uncompressed pre-compression content).
            state.finalGenerationEvidence().add(new FinalEvidenceTrace(
                    entry.evidenceId(), hit.docId(), hit.docName(), hit.chunkId(), actualExcerpt));
            idToIndex.put(entry.evidenceId(), idx++);
        }

        // Compose final answer consuming ONLY verified claims + their indexed visible sources (compressed prompt view, full hit provenance).
        String prompt = buildVerifiedAnswerPrompt(state, survivingClaims, finalSources, promptExcerpts, idToIndex, historySummary);
        String mockAnswer = buildMockVerifiedAnswer(state, survivingClaims, idToIndex);
        String rawAnswer = mockAnswer;
        var messages = List.of(
                new Message("system", "你是严谨的企业知识库问答助手。只能基于已核实断言和对应编号原文作答，每个事实结论句末必须用 [n] 标注对应引用编号。缺失项须明确说明未找到证据，不得遗漏任何子问题；当可见原文包含表格且问题涉及字段提取或数值差额/总计计算时，必须用自然语言准确写出对应字段数值（含单位）与计算结果，严禁直接堆砌原始表头或表格分隔符行；涉及规则对比、版本差异或来源冲突时，若可见原文中同时包含各方原始文档与汇总/适用范围说明，必须同时引用各方原始文档编号（如 [1][2]）并辅以适用范围说明，不得仅引用单一汇总说明；若仍存在未解冲突则须并列呈现各方可见依据及引用，严禁编造或凭主观猜测选边。"),
                new Message("user", prompt));

        if (budget.tryReserveModel(messages, 900, true)) {
            long est = AgenticBudget.estimatePromptTokens(messages) + 900L;
            try {
                var result = gateway.completeDetailed(new GatewayRequest(Tier.PREMIUM, messages, false, 900,
                        mockAnswer, null, online, budget.boundedTimeoutMs(properties.answerTimeoutMs())), cancel);
                budget.reconcileActual(est, result.promptTokens(), result.completionTokens());
                var ansCall = new JsonCallOutcome(result.text(), result.promptTokens(), result.completionTokens(),
                        900, result.finishReason(), result.reasoningTokens(), null);
                JsonFailureType ansFlag = ansCall.isFinishReasonTruncated()
                        ? JsonFailureType.OUTPUT_TRUNCATED
                        : (ansCall.isSuspectedTruncation() ? JsonFailureType.SUSPECTED_TRUNCATED : null);
                recordStageDiagnostic(state, "answer", 1, ansCall, ansFlag,
                        ansFlag == null ? null : "final_answer_truncated");
                if (ansFlag != null) {
                    LOG.warn("Agentic final answer truncation signal: failureType={} finishReason={} outTok={}/{} contentChars={} reasoningTok={}",
                            ansFlag, result.finishReason(), result.completionTokens(), 900,
                            ansCall.contentChars(), result.reasoningTokens());
                }
                if (result.text() != null && !result.text().isBlank()) {
                    rawAnswer = result.text();
                }
            } catch (RuntimeException error) {
                rethrowNonDegradable(error, cancel);
                recordStageDiagnostic(state, "answer", 1,
                        new JsonCallOutcome(null, 0, 0, 900, null, null, error.getClass().getSimpleName()),
                        JsonFailureType.MODEL_CALL_ERROR, error.getClass().getSimpleName());
                LOG.warn("Agentic answer generation failed, falling back to verified claim synthesis");
            }
        }
        double generateMs = elapsedMs(genStart);

        long verifyStart = System.nanoTime();
        // Final pre-emission ACL/version verification.
        verifySourcesAndDependencies(finalSources, state, cancel);

        var parsed = CitationParser.parseCitations(rawAnswer, finalSources.size());
        var sentences = deduplicateSentences(parsed.sentences());
        if (sentences.isEmpty()) {
            // Fallback to strictly grounded deterministic synthesis if model dropped all citations.
            parsed = CitationParser.parseCitations(mockAnswer, finalSources.size());
            sentences = deduplicateSentences(parsed.sentences());
        }

        boolean runG4 = enableSemanticVerify != null ? enableSemanticVerify : ragProperties.semanticVerify();
        var semantic = runG4
                ? ChatService.semanticVerify(sentences, finalSources, gateway, cancel)
                : new ChatService.SemanticResult(sentences, GateResult.SKIPPED);

        var level = verifier.evidenceLevel(finalSources, ragProperties.evidence());
        if (level == EvidenceLevel.REFUSED) {
            // Deep mode already verified explicit claim grounding on authorized sources; keep WEAK rather than falsely refusing verified claims.
            level = EvidenceLevel.WEAK;
        }
        var verified = AnswerVerifier.verifyAnswer(semantic.sentences(), finalSources, level, semantic.gate(),
                imageUrls(finalSources, cancel), parsed.invalidCitation() > 0 || parsed.unsupported());

        String finalText = verified.answer();
        String suffixNotice = buildGapNotice(state, finalText, survivingClaims);
        if (!suffixNotice.isEmpty()) {
            if (finalText.isEmpty()) {
                finalText = suffixNotice;
            } else {
                finalText = finalText + "\n" + suffixNotice;
            }
        }
        if (finalText.isEmpty()) {
            finalText = "这项结论未能核实。";
        }

        Verification verification = adjustVerification(verified.verification(), state, suffixNotice);
        if (verification.degradeLevel() == DegradeLevel.REFUSED) {
            state.finalGenerationEvidence().clear();
            if (state.clarificationNeeded() && state.clarificationInfo() != null) {
                state.setClarification(state.clarificationInfo().withPartialAnswerProvided(false));
            }
        }
        verifySourcesAndDependencies(finalSources, state, cancel);
        double verifyMs = elapsedMs(verifyStart);
        recordStage(progressSink, state, "answer", state.round(), verifyMs + generateMs,
                "已生成并核验最终引用回答", state.terminationReason());

        return new AgenticOutcome(false, null, state.route(), List.copyOf(state.termHits()),
                level, state.relaxPass(), state.bm25Count(), state.vectorCount(), state.hydeCount(),
                finalSources, finalText, verified.items(), verification, summary(state, budget),
                new ChatEvent.TimingsMs(retrieveTotalMs, generateMs, verifyMs, elapsedMs(startNanos)));
    }

    private AgenticOutcome buildClarificationOutcome(AgenticState state, AgenticBudget budget, long startNanos) {
        if (state.clarificationInfo() != null && state.clarificationInfo().partialAnswerProvided()) {
            state.setClarification(state.clarificationInfo().withPartialAnswerProvided(false));
        }
        var gates = new Verification.Gates(GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED, GateResult.SKIPPED);
        var verification = new Verification(DegradeLevel.PARTIAL_UNVERIFIED, gates, "需要用户补充前提条件后再继续检索。");
        String userPrompt = state.clarificationInfo() != null && state.clarificationInfo().clarificationQuestion() != null
                && !state.clarificationInfo().clarificationQuestion().isBlank()
                ? state.clarificationInfo().clarificationQuestion()
                : (state.clarificationPrompt() != null && !state.clarificationPrompt().isBlank()
                        ? state.clarificationPrompt()
                        : "为了给您提供准确结论，请您补充相关前提条件？");
        // When no slot has grounded answerable evidence, still report independent MISSING/FAILED slots
        // alongside the clarification question without duplicating NEED_CLARIFICATION slots.
        var clarificationSlotIds = state.gaps().stream()
                .filter(g -> g.kind() == GapKind.NEED_CLARIFICATION)
                .map(SlotGap::slotId)
                .collect(Collectors.toSet());
        var missing = state.slots().stream()
                .filter(s -> s.required() && (s.status() == SlotStatus.MISSING || s.status() == SlotStatus.UNKNOWN))
                .filter(s -> !clarificationSlotIds.contains(s.slotId()))
                .toList();
        var failed = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.FAILED)
                .toList();
        var parts = new ArrayList<String>();
        parts.add(userPrompt);
        if (!missing.isEmpty()) {
            parts.add("以下方面在当前授权文档中未能找到充分依据：" + missing.stream().map(Slot::factQuestion).collect(Collectors.joining("；")) + "。");
        }
        if (!failed.isEmpty()) {
            parts.add("部分子查询执行异常未能核实：" + failed.stream().map(Slot::factQuestion).collect(Collectors.joining("；")) + "。");
        }
        String combinedAnswer = String.join("\n", parts);
        return new AgenticOutcome(false, null, state.route(), List.of(), EvidenceLevel.NORMAL, false, 0, 0, 0,
                List.of(), combinedAnswer, List.of(), verification, summary(state, budget),
                new ChatEvent.TimingsMs(0, 0, 0, elapsedMs(startNanos)));
    }

    private record QueryTask(String query, List<String> slotIds, int topK) {}
    private record QueryOutcome(QueryTask task, RetrieveDebugResult result, boolean cached, RuntimeException failure) {}

    private List<QueryOutcome> executeRetrievalBatch(AgenticState state, List<QueryTask> tasks,
                                                     AgenticBudget budget, Boolean bypassCache,
                                                     boolean online, CancellationToken cancel) {
        if (tasks.isEmpty()) return List.of();
        var results = new ArrayList<QueryOutcome>(tasks.size());
        // Merge duplicate normalized queries within the SAME batch so NO slotId association is ever dropped!
        var mergedPending = new LinkedHashMap<String, QueryTask>();

        for (var task : tasks) {
            String norm = normalizeQuery(task.query());
            if (norm.isEmpty()) continue;
            if (state.queryResultCache().containsKey(norm)) {
                var cachedHits = state.queryResultCache().get(norm);
                results.add(new QueryOutcome(task, syntheticDebug(task.query(), cachedHits), true, null));
                continue;
            }
            var existing = mergedPending.get(norm);
            if (existing == null) {
                mergedPending.put(norm, new QueryTask(task.query(), List.copyOf(new LinkedHashSet<>(task.slotIds())), task.topK()));
            } else {
                var unionSlots = new LinkedHashSet<>(existing.slotIds());
                unionSlots.addAll(task.slotIds());
                mergedPending.put(norm, new QueryTask(existing.query(), List.copyOf(unionSlots), Math.max(existing.topK(), task.topK())));
            }
        }

        var toExecute = new ArrayList<QueryTask>(mergedPending.size());
        for (var entry : mergedPending.entrySet()) {
            if (!budget.tryReserveRetrieval()) {
                state.terminationReason("retrieval_budget_exhausted");
                break;
            }
            state.executedQueries().add(entry.getKey());
            toExecute.add(entry.getValue());
        }

        if (toExecute.isEmpty()) return results;

        var semaphore = new Semaphore(properties.maxConcurrency());
        var futures = new ArrayList<CompletableFuture<QueryOutcome>>(toExecute.size());
        var parentCtx = com.ragworkbench.observability.LangfuseTracer.capture();
        for (var task : toExecute) {
            var future = new CompletableFuture<QueryOutcome>();
            Thread.ofVirtual().start(() -> {
                boolean acquired = false;
                try (var interrupt = cancel.interruptCurrentThread();
                     var ignored = com.ragworkbench.observability.LangfuseTracer.attach(parentCtx)) {
                    cancel.throwIfCancelled();
                    semaphore.acquire();
                    acquired = true;
                    cancel.throwIfCancelled();
                    var outcome = executeSingleRetrievalWithRetry(state, task, budget, bypassCache, online, cancel);
                    future.complete(outcome);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    future.completeExceptionally(new CancellationException("Agentic retrieval interrupted"));
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                } finally {
                    if (acquired) semaphore.release();
                }
            });
            futures.add(future);
        }

        for (int i = 0; i < futures.size(); i++) {
            try {
                long remaining = Math.max(1L, budget.remainingMs());
                var outcome = futures.get(i).get(remaining, TimeUnit.MILLISECONDS);
                results.add(outcome);
            } catch (TimeoutException e) {
                cancel.expire();
                state.terminationReason("timeout");
                futures.forEach(f -> f.cancel(true));
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel.cancel();
                throw new CancellationException("Agentic retrieval interrupted");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    rethrowNonDegradable(re, cancel);
                    results.add(new QueryOutcome(toExecute.get(i), null, false, re));
                } else {
                    results.add(new QueryOutcome(toExecute.get(i), null, false, new IllegalStateException(e.getCause())));
                }
            }
        }
        return results;
    }

    private QueryOutcome executeSingleRetrievalWithRetry(AgenticState state, QueryTask task, AgenticBudget budget,
                                                         Boolean bypassCache, boolean online, CancellationToken cancel) {
        int attempts = 0;
        RuntimeException lastError = null;
        while (attempts <= properties.maxTransientRetries()) {
            cancel.throwIfCancelled();
            if (budget.isExhausted()) break;
            try {
                var req = new RetrieveRequest(task.query(), state.explicitDocIds(), task.topK(),
                        true, true, true, true,
                        state.filters().accessRole(), state.filters().department(), state.filters().headingPath(),
                        bypassCache);
                var opts = new RetrievalOptions(null, false, false, false, null, false,
                        null, null, false, true, null, online);
                var result = retrieval.retrieve(req, opts, cancel);
                return new QueryOutcome(task, result, false, null);
            } catch (RuntimeException error) {
                rethrowNonDegradable(error, cancel);
                lastError = error;
                if (!isTransient(error) || attempts >= properties.maxTransientRetries()) {
                    return new QueryOutcome(task, null, false, error);
                }
                attempts++;
                try {
                    Thread.sleep(Math.min(150L * attempts, Math.max(1L, budget.remainingMs())));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Agentic retry interrupted");
                }
            }
        }
        return new QueryOutcome(task, null, false, lastError);
    }

    private record MergeResult(int newPoolEntries, int newMissingSlotLinks) {}

    private MergeResult mergeBatchIntoPool(AgenticState state, List<QueryOutcome> batch, int perQueryQuota, CancellationToken cancel) {
        var currentDocs = currentDocuments(cancel);
        var slotMap = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s));
        int newPoolEntries = 0;
        int newMissingSlotLinks = 0;

        for (var outcome : batch) {
            if (outcome.failure() != null || outcome.result() == null) {
                for (String sid : outcome.task().slotIds()) {
                    var slot = slotMap.get(sid);
                    if (slot != null && slot.status() != SlotStatus.SUPPORTED) {
                        slot.status(SlotStatus.FAILED);
                        slot.note("子检索请求失败，未将该槽位误判为无证据。");
                    }
                }
                state.attemptedQueries().add(new AttemptedQuery(outcome.task().query(), state.round(), 0, 0));
                continue;
            }
            var debug = outcome.result();
            if (!outcome.cached()) {
                state.addBm25Count(debug.bm25Top().size());
                state.addVectorCount(debug.vectorTop().size());
                if (debug.hydeTop() != null) state.addHydeCount(debug.hydeTop().size());
                state.markRelaxPass(debug.relaxPass());
                for (var term : debug.termHits()) {
                    if (state.termHits().stream().noneMatch(t -> t.term().equals(term.term()))) {
                        state.termHits().add(term);
                    }
                }
            }

            int queryNewPool = 0;
            int queryNewMissingLinks = 0;
            var verifiedHits = new ArrayList<RetrieveHit>();
            for (var hit : debug.finalTop().stream().limit(perQueryQuota).toList()) {
                var verified = verifyAndNormalizeHit(hit, currentDocs, state.filters(), state.explicitDocIds(), state.round(), cancel);
                if (verified == null) continue;
                verifiedHits.add(verified.hit());
                String eid = verified.evidenceId();
                var existing = state.evidencePool().get(eid);
                if (existing == null) {
                    if (EvidenceViewSelector.admitIntoPool(state, verified, properties)) {
                        existing = verified;
                        newPoolEntries++;
                        queryNewPool++;
                    } else {
                        continue; // Pool saturated by strictly higher-priority / protected entries
                    }
                }
                existing.addSourceQuery(outcome.task().query());
                for (String sid : outcome.task().slotIds()) {
                    existing.addSlotId(sid);
                    var slot = slotMap.get(sid);
                    if (slot != null) {
                        boolean isNewLink = !slot.evidenceIds().contains(eid);
                        slot.addEvidenceId(eid);
                        if (isNewLink && (slot.status() == SlotStatus.MISSING || slot.status() == SlotStatus.UNKNOWN
                                || slot.status() == SlotStatus.FAILED || slot.status() == SlotStatus.CONFLICT)) {
                            // Count substantive progress ONLY when the newly linked evidence actually matches the missing slot
                            // or the targeted disambiguation query (or has high retrieval relevance), preventing noise recall from resetting no-progress detection.
                            double slotCov = RerankClient.termCoverage(slot.factQuestion(), existing.content());
                            double queryCov = slot.status() == SlotStatus.CONFLICT
                                    ? RerankClient.termCoverage(outcome.task().query(), existing.content())
                                    : 0.0;
                            double finalScore = existing.hit().scores() == null ? 0.0 : existing.hit().scores().finalScore();
                            if (slotCov >= 0.15 || queryCov >= 0.25 || finalScore >= 0.35) {
                                newMissingSlotLinks++;
                                queryNewMissingLinks++;
                            }
                        }
                        if (slot.status() == SlotStatus.FAILED) slot.status(SlotStatus.UNKNOWN);
                    }
                }
            }
            state.queryResultCache().put(normalizeQuery(outcome.task().query()), List.copyOf(verifiedHits));
            state.attemptedQueries().add(new AttemptedQuery(outcome.task().query(), state.round(), queryNewPool, queryNewMissingLinks));
        }
        return new MergeResult(newPoolEntries, newMissingSlotLinks);
    }

    private EvidenceEntry verifyAndNormalizeHit(RetrieveHit hit, Map<String, DocumentItem> currentDocs,
                                                RetrievalFilters filters, List<String> explicitDocIds,
                                                int round, CancellationToken cancel) {
        if (hit == null || hit.docId() == null || hit.chunkId() == null) return null;
        var doc = currentDocs.get(hit.docId());
        Integer resolvedVersion = hit.docVersion();
        if (doc == null) return null;
        if (resolvedVersion == null) {
            // Version missing in hit: verify authoritatively from repository.
            resolvedVersion = doc.version();
        }
        if (!isAuthorized(doc, resolvedVersion, filters, explicitDocIds)) {
            return null;
        }
        String fullContent = hit.snippet() == null ? "" : hit.snippet();
        boolean maybeTruncated = fullContent.endsWith("...") || fullContent.endsWith("…")
                || fullContent.length() >= properties.snippetFullLoadThreshold();
        var repoChunk = repository.chunk(hit.chunkId()).filter(c -> hit.docId().equals(c.docId())).orElse(null);
        if (repoChunk != null && (maybeTruncated || repoChunk.content().length() > fullContent.length())) {
            cancel.throwIfCancelled();
            // Re-verify authorization on authoritative chunk load.
            var freshDoc = repository.document(hit.docId()).orElse(null);
            if (!isAuthorized(freshDoc, resolvedVersion, filters, explicitDocIds)) {
                return null;
            }
            fullContent = repoChunk.content();
        }
        var normalizedHit = Objects.equals(hit.docVersion(), resolvedVersion) && fullContent.equals(hit.snippet())
                ? hit
                : new RetrieveHit(hit.chunkId(), hit.docId(), hit.docName(), resolvedVersion, hit.kind(),
                fullContent, hit.parentContent(), hit.positions(), hit.headingPath(), hit.scores());
        String evidenceId = canonicalEvidenceId(hit.docId(), resolvedVersion, hit.chunkId());
        return new EvidenceEntry(evidenceId, normalizedHit, fullContent, round);
    }

    private void mapPooledEvidenceToSlots(AgenticState state) {
        for (var slot : state.slots()) {
            for (var entry : state.evidencePool().values()) {
                if (entry.slotIds().contains(slot.slotId())) {
                    slot.addEvidenceId(entry.evidenceId());
                    continue;
                }
                double overlap = RerankClient.termCoverage(slot.factQuestion(), entry.content());
                if (overlap >= 0.25) {
                    slot.addEvidenceId(entry.evidenceId());
                    entry.addSlotId(slot.slotId());
                }
            }
        }
    }

    private void purgeUnauthorizedEvidence(AgenticState state, CancellationToken cancel) {
        if (state.evidencePool().isEmpty()) return;
        var currentDocs = currentDocuments(cancel);
        var revoked = new HashSet<String>();
        for (var entry : state.evidencePool().values()) {
            var hit = entry.hit();
            var doc = currentDocs.get(hit.docId());
            if (!isAuthorized(doc, hit.docVersion(), state.filters(), state.explicitDocIds())) {
                revoked.add(entry.evidenceId());
            }
        }
        if (revoked.isEmpty()) return;
        revoked.forEach(state.evidencePool()::remove);
        state.claims().removeIf(claim -> claim.evidenceIds().stream().anyMatch(revoked::contains));
        state.verifiedClaims().removeIf(vc -> vc.validEvidenceIds().stream().anyMatch(revoked::contains));
        state.finalGenerationEvidence().removeIf(fe -> revoked.contains(fe.evidenceId()));
        for (var slot : state.slots()) {
            slot.removeEvidenceIds(revoked);
            if (slot.evidenceIds().isEmpty() && slot.status() == SlotStatus.SUPPORTED) {
                slot.status(SlotStatus.UNKNOWN);
            }
        }
    }

    private void verifyDependenciesAuthorized(AgenticState state, CancellationToken cancel) {
        if (state.retainedDependencies().isEmpty()) return;
        var currentDocs = currentDocuments(cancel);
        boolean valid = state.retainedDependencies().stream()
                .allMatch(dep -> isAuthorized(currentDocs.get(dep.docId()), dep.version(), state.filters(), state.explicitDocIds()));
        if (!valid) {
            throw new RagException("RETRIEVAL_CORPUS_CHANGED", "检索期间文档权限或语料已更新，请重试。",
                    HttpStatus.CONFLICT, true, Map.of());
        }
    }

    private void verifySourcesAndDependencies(List<RetrieveHit> sources, AgenticState state, CancellationToken cancel) {
        cancel.throwIfCancelled();
        var currentDocs = currentDocuments(cancel);
        boolean ok = sources.stream().allMatch(hit -> isAuthorized(currentDocs.get(hit.docId()), hit.docVersion(),
                state.filters(), state.explicitDocIds()))
                && state.retainedDependencies().stream().allMatch(dep -> isAuthorized(currentDocs.get(dep.docId()),
                dep.version(), state.filters(), state.explicitDocIds()));
        if (!ok) {
            throw new RagException("RETRIEVAL_CORPUS_CHANGED", "检索期间文档权限或语料已更新，请重试。",
                    HttpStatus.CONFLICT, true, Map.of());
        }
    }

    private Map<String, DocumentItem> currentDocuments(CancellationToken cancel) {
        cancel.throwIfCancelled();
        var docs = repository.documents().stream().collect(Collectors.toMap(DocumentItem::id, d -> d));
        cancel.throwIfCancelled();
        return docs;
    }

    private static boolean isAuthorized(DocumentItem doc, Integer version, RetrievalFilters filters, List<String> explicitDocIds) {
        return doc != null
                && (doc.status() == DocumentStatus.INDEXED
                || (doc.status() == DocumentStatus.ARCHIVED && explicitDocIds != null && explicitDocIds.contains(doc.id())))
                && version != null && version == doc.version()
                && AccessPolicy.permits(AccessPolicy.indexedAccess(doc), filters);
    }

    private JsonCallOutcome invokeJsonModelDetailed(Tier tier, List<Message> messages, int maxOutputTokens, String mockResponse,
                                                    AgenticBudget budget, boolean online, boolean forFinalAnswer, CancellationToken cancel) {
        if (!budget.tryReserveModel(messages, maxOutputTokens, forFinalAnswer)) {
            return new JsonCallOutcome(null, 0, 0, maxOutputTokens, null, null, "budget_exhausted");
        }
        long estimated = AgenticBudget.estimatePromptTokens(messages) + maxOutputTokens;
        var req = new GatewayRequest(tier, messages, true, maxOutputTokens, mockResponse, null, online,
                forFinalAnswer
                        ? budget.boundedTimeoutMs(properties.answerTimeoutMs())
                        : budget.boundedResearchTimeoutMs(properties.jsonCallTimeoutMs()));
        try {
            var result = gateway.completeDetailed(req, cancel);
            budget.reconcileActual(estimated, result.promptTokens(), result.completionTokens());
            return new JsonCallOutcome(result.text(), result.promptTokens(), result.completionTokens(),
                    maxOutputTokens, result.finishReason(), result.reasoningTokens(), null);
        } catch (RuntimeException error) {
            rethrowNonDegradable(error, cancel);
            return new JsonCallOutcome(null, 0, 0, maxOutputTokens, null, null, error.getClass().getSimpleName());
        }
    }

    private static void recordStageDiagnostic(AgenticState state, String stage, int attempt, JsonCallOutcome call,
                                              JsonFailureType failureType, String detail) {
        if (call == null) return;
        state.stageCallDiagnostics().add(new StageCallDiagnostic(
                stage,
                state.round(),
                attempt,
                call.finishReason(),
                call.completionTokens(),
                call.maxOutputTokens(),
                call.contentChars(),
                call.reasoningTokens(),
                failureType == null ? null : failureType.name(),
                detail));
    }

    private static boolean isClaimRelevantToSlot(String slotQuestion, String claim) {
        if (claim == null || claim.isBlank()) return false;
        if (slotQuestion == null || slotQuestion.isBlank()) return true;
        if (isMarkdownTableHeaderOrSeparator(claim)) return false;
        String normQ = normalizeUnitsForGrounding(slotQuestion);
        String normC = normalizeUnitsForGrounding(claim);
        var tokens = TextUtils.tokenize(normQ);
        if (tokens.isEmpty()) return true;
        return RerankClient.termCoverage(normQ, normC) >= 0.10
                || AnswerVerifier.supportScore(normQ, normC) >= 0.10;
    }

    private static boolean coversUniqueSlotTerms(String currentSlotQ, String priorSlotQ, String conclusion) {
        String normCur = normalizeUnitsForGrounding(currentSlotQ);
        String normPrior = normalizeUnitsForGrounding(priorSlotQ);
        String normConcl = normalizeUnitsForGrounding(conclusion);
        var priorTokens = new HashSet<>(TextUtils.tokenize(normPrior));
        var uniqueCur = TextUtils.tokenize(normCur).stream()
                .filter(t -> !priorTokens.contains(t) && t.length() >= 2)
                .distinct()
                .toList();
        if (uniqueCur.isEmpty()) return false;
        var conclTokens = new HashSet<>(TextUtils.tokenize(normConcl));
        long matched = uniqueCur.stream()
                .filter(t -> conclTokens.contains(t) || normConcl.contains(t))
                .count();
        return (double) matched / uniqueCur.size() >= 0.35;
    }

    static String normalizeUnitsForGrounding(String text) {
        return NumericEvidenceVerifier.normalizeUnitsForGrounding(text);
    }

    private static Set<String> extractNumbers(String text) {
        var nums = new HashSet<String>();
        var m = NUMBER_PATTERN.matcher(text == null ? "" : text);
        while (m.find()) nums.add(m.group());
        return nums;
    }

    private static boolean isMarkdownTableHeaderOrSeparator(String line) {
        if (line == null) return false;
        String s = line.strip();
        if (!s.startsWith("|") || !s.endsWith("|")) return false;
        String inner = s.substring(1, s.length() - 1).strip();
        if (inner.replaceAll("[\\s|\\-:]", "").isEmpty()) return true; // separator row | --- | --- |
        // Header row heuristic: pipe-delimited row with >= 3 columns, zero pure-numeric cells, and short labels
        String[] cells = inner.split("\\|");
        if (cells.length >= 3) {
            boolean hasPureNumeric = false;
            boolean allShort = true;
            for (String rawCell : cells) {
                String c = rawCell.strip();
                if (c.isEmpty()) continue;
                if (c.matches("\\d+(?:\\.\\d+)?(?:\\s*(?:元|%|天|小时|个月|年|kg|g|ml|cm|mm))?")) {
                    hasPureNumeric = true;
                    break;
                }
                if (c.length() > 12) allShort = false;
            }
            if (!hasPureNumeric && allShort) return true;
        }
        return false;
    }

    private static String formatTableRowIfApplicable(String row, String fullContent) {
        if (row == null) return "";
        String s = row.strip();
        if (!s.startsWith("|") || !s.endsWith("|")) return s;
        String[] lines = fullContent.split("\\r?\\n");
        String headerLine = null;
        for (int i = 0; i < lines.length - 1; i++) {
            String cur = lines[i].strip();
            String nxt = lines[i + 1].strip();
            if (cur.startsWith("|") && cur.endsWith("|") && nxt.startsWith("|")
                    && nxt.replaceAll("[\\s|\\-:]", "").isEmpty()) {
                headerLine = cur;
                break;
            }
        }
        if (headerLine == null) return s;
        String[] headers = headerLine.substring(1, headerLine.length() - 1).split("\\|");
        String[] values = s.substring(1, s.length() - 1).split("\\|");
        if (headers.length != values.length) return s;
        var pairs = new ArrayList<String>(headers.length);
        for (int i = 0; i < headers.length; i++) {
            String h = headers[i].strip();
            String v = values[i].strip();
            if (!h.isEmpty() && !v.isEmpty()) {
                pairs.add(h + "：" + v);
            }
        }
        return pairs.isEmpty() ? s : String.join("，", pairs);
    }

    private static List<CitationParser.CitedSentence> deduplicateSentences(List<CitationParser.CitedSentence> sentences) {
        if (sentences == null || sentences.size() <= 1) return sentences == null ? List.of() : sentences;
        var seen = new HashSet<String>();
        var deduped = new ArrayList<CitationParser.CitedSentence>(sentences.size());
        for (var s : sentences) {
            String key = normalizeQuery(s.text());
            if (!key.isEmpty() && !seen.add(key)) {
                continue;
            }
            deduped.add(s);
        }
        return List.copyOf(deduped);
    }

    private static boolean hasDeterministicConflict(List<DraftClaim> claims) {
        if (claims.size() < 2) return false;
        var distinctEvidences = claims.stream().flatMap(c -> c.evidenceIds().stream()).collect(Collectors.toSet());
        if (distinctEvidences.size() < 2) return false;
        boolean hasPositive = false;
        boolean hasNegative = false;
        var numbers = new HashSet<String>();
        for (var claim : claims) {
            String text = claim.conclusion();
            if (text.contains("不退") || text.contains("不支持") || text.contains("不可") || text.contains("禁止") || text.contains("拒绝")) {
                hasNegative = true;
            } else if (text.contains("可退") || text.contains("支持") || text.contains("允许") || text.contains("免费") || text.contains("承担")) {
                hasPositive = true;
            }
            var m = NUMBER_PATTERN.matcher(text);
            while (m.find()) numbers.add(m.group());
        }
        return hasPositive && hasNegative;
    }

    private static boolean allRequiredSupported(AgenticState state) {
        return state.slots().stream().filter(Slot::required).allMatch(s -> s.status() == SlotStatus.SUPPORTED);
    }

    /**
     * Returns true ONLY when at least one SUPPORTED or CONFLICT slot has an actual surviving VerifiedClaim
     * bound to an authorized entry still present in the evidence pool (never treating an empty CONFLICT as answerable).
     */
    private static boolean hasAnswerableGroundedContent(AgenticState state) {
        var groundedSlotIds = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.SUPPORTED || s.status() == SlotStatus.CONFLICT)
                .map(Slot::slotId)
                .collect(Collectors.toSet());
        if (groundedSlotIds.isEmpty()) return false;
        return state.verifiedClaims().stream()
                .filter(vc -> groundedSlotIds.contains(vc.slotId()))
                .anyMatch(vc -> vc.validEvidenceIds().stream().anyMatch(state.evidencePool()::containsKey));
    }

    private static List<String> extractStringList(JsonNode node, String... names) {
        JsonNode arr = arrayField(node, names);
        if (arr == null || !arr.isArray()) return List.of();
        var seen = new LinkedHashSet<String>();
        for (JsonNode item : arr) {
            if (item != null && !item.isNull()) {
                String text = clip(item.asText("").strip(), 120);
                if (!text.isEmpty()) seen.add(text);
            }
        }
        return List.copyOf(seen);
    }

    static String resolveUserClarificationQuestion(String rawQuestion, List<String> missingParams, String factQuestion) {
        return resolveUserClarificationQuestion(rawQuestion, missingParams, factQuestion, null);
    }

    static String resolveUserClarificationQuestion(String rawQuestion, List<String> missingParams,
                                                   String factQuestion, String legacyReasonFallback) {
        String candidate = rawQuestion == null ? "" : rawQuestion.strip();
        if (!candidate.isEmpty()) {
            String cleaned = stripInternalAnalysisPrefix(candidate);
            if (!cleaned.isEmpty() && !looksLikeInternalAnalysis(cleaned)) {
                return cleaned;
            }
        }
        if (missingParams != null && !missingParams.isEmpty()) {
            var dedupParams = new LinkedHashSet<String>();
            for (String p : missingParams) {
                if (p != null && !p.isBlank()) dedupParams.add(p.strip());
            }
            if (!dedupParams.isEmpty()) {
                return "请您补充确认以下信息，以便为您准确解答：" + String.join("、", dedupParams) + "？";
            }
        }
        // Backward compatibility ONLY when both clarificationQuestion & missingParams are absent AND
        // the legacy field is strictly a direct second-person user question (never third-person internal analysis!).
        if (legacyReasonFallback != null && isStrictDirectUserQuestion(legacyReasonFallback.strip())) {
            return legacyReasonFallback.strip();
        }
        String focus = (factQuestion == null || factQuestion.isBlank()) ? "您的问题" : clip(factQuestion.strip(), 80);
        return "为了准确回答「" + focus + "」，请您补充相关的具体前提条件（如订单状态、适用类型或身份条件等）？";
    }

    private static boolean isStrictDirectUserQuestion(String text) {
        if (text.isEmpty() || looksLikeInternalAnalysis(text)) return false;
        boolean startsPolite = text.startsWith("请问") || text.startsWith("请您") || text.startsWith("请确认")
                || text.startsWith("请补充") || text.startsWith("请说明") || text.startsWith("请告知")
                || text.startsWith("请提供") || text.startsWith("您") || text.startsWith("你");
        boolean endsQuestion = text.endsWith("？") || text.endsWith("?");
        return startsPolite && endsQuestion;
    }

    private static String stripInternalAnalysisPrefix(String text) {
        if (!startsWithInternalAnalysis(text)) return text;
        for (String marker : List.of("请您确认", "请您补充", "请您说明", "请您告知", "请您提供", "请确认", "请补充", "请说明", "请告知", "请提供", "请问")) {
            int idx = text.indexOf(marker);
            if (idx > 0) {
                return text.substring(idx).strip();
            }
        }
        return "";
    }

    private static boolean startsWithInternalAnalysis(String text) {
        for (String prefix : List.of("用户询问", "用户未提供", "用户没有提供", "用户的问题", "证据仅说明", "当前证据", "现有证据", "已有证据", "槽位", "草稿断言", "该槽位")) {
            if (text.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean looksLikeInternalAnalysis(String text) {
        if (startsWithInternalAnalysis(text)) return true;
        boolean hasInternalPhrase = text.contains("用户询问的是") || text.contains("用户未提供")
                || text.contains("需先澄清") || text.contains("无法直接判定") || text.contains("证据仅说明");
        boolean hasUserAddress = text.contains("请") || text.contains("您") || text.contains("你")
                || text.contains("？") || text.contains("?");
        return hasInternalPhrase && !hasUserAddress;
    }

    private static ClarificationInfo buildClarificationInfo(AgenticState state, List<SlotGap> gaps, boolean partialAnswerProvided) {
        var clarGaps = gaps.stream()
                .filter(g -> g.kind() == GapKind.NEED_CLARIFICATION)
                .toList();
        if (clarGaps.isEmpty()) return null;

        var slotMap = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s, (a, b) -> a));
        var items = new ArrayList<ClarificationItem>();
        var mergedQuestions = new LinkedHashMap<String, String>();
        var mergedParams = new LinkedHashMap<String, String>();
        for (var gap : clarGaps) {
            Slot slot = slotMap.get(gap.slotId());
            String factQ = slot != null ? slot.factQuestion() : state.resolvedQuestion();
            List<String> params = gap.missingParams() == null ? List.of() : gap.missingParams();
            String userQ = resolveUserClarificationQuestion(gap.clarificationQuestion(), params, factQ, gap.reason());
            String normQ = normalizeQuery(userQ);
            if (!normQ.isEmpty()) {
                mergedQuestions.putIfAbsent(normQ, userQ);
            }
            var itemParams = new ArrayList<String>();
            for (String p : params) {
                String normP = normalizeQuery(p);
                if (!normP.isEmpty()) {
                    mergedParams.putIfAbsent(normP, p.strip());
                    if (!itemParams.contains(p.strip())) itemParams.add(p.strip());
                }
            }
            items.add(new ClarificationItem(gap.slotId(), factQ, userQ, itemParams));
        }

        List<String> uniqueQuestions = List.copyOf(mergedQuestions.values());
        String combinedQuestion;
        if (uniqueQuestions.isEmpty()) {
            combinedQuestion = resolveUserClarificationQuestion("", List.copyOf(mergedParams.values()), state.resolvedQuestion());
        } else if (uniqueQuestions.size() == 1) {
            combinedQuestion = uniqueQuestions.getFirst();
        } else {
            var sb = new StringBuilder("为了给您提供准确结论，请您补充确认以下信息：");
            for (int i = 0; i < uniqueQuestions.size(); i++) {
                if (i > 0) sb.append(" ");
                sb.append(i + 1).append("）").append(uniqueQuestions.get(i));
            }
            combinedQuestion = sb.toString();
        }
        return new ClarificationInfo(true, partialAnswerProvided, combinedQuestion,
                List.copyOf(mergedParams.values()), items);
    }

    private static boolean hasRewritableGap(AgenticState state) {
        return state.gaps().stream().anyMatch(g ->
                g.kind() == GapKind.MISSING || g.kind() == GapKind.FAILED || isActionableConflictGap(g, state));
    }

    private static boolean isActionableConflictGap(SlotGap gap, AgenticState state) {
        if (gap == null || gap.kind() != GapKind.CONFLICT) return false;
        String hint = gap.rewriteHint();
        if (hint == null || hint.isBlank()) return false;
        String normHint = normalizeQuery(hint);
        if (normHint.isEmpty()) return false;
        var slot = state.slots().stream().filter(s -> s.slotId().equals(gap.slotId())).findFirst().orElse(null);
        if (slot != null && normHint.equals(normalizeQuery(slot.factQuestion()))) {
            return false;
        }
        return !isDuplicateOrNearDuplicateQuery(normHint, state.executedQueries());
    }

    private static Verification adjustVerification(Verification base, AgenticState state, String gapNotice) {
        if (gapNotice.isEmpty()) return base;
        var level = base.degradeLevel() == DegradeLevel.NORMAL ? DegradeLevel.PARTIAL_UNVERIFIED : base.degradeLevel();
        String combined = base.notice() == null || base.notice().isBlank()
                ? gapNotice : gapNotice + " " + base.notice();
        return new Verification(level, base.gates(), combined);
    }

    private static String buildGapNotice(AgenticState state, String finalText, List<DraftClaim> survivingClaims) {
        String text = finalText == null ? "" : finalText;
        String normText = normalizeUnitsForGrounding(text);
        var parts = new ArrayList<String>();
        var clarificationSlotIds = state.gaps().stream()
                .filter(g -> g.kind() == GapKind.NEED_CLARIFICATION)
                .map(SlotGap::slotId)
                .collect(Collectors.toSet());
        var groundedSlotIds = survivingClaims.stream()
                .map(DraftClaim::slotId)
                .collect(Collectors.toSet());
        var missing = state.slots().stream()
                .filter(s -> s.required() && (s.status() == SlotStatus.MISSING || s.status() == SlotStatus.UNKNOWN))
                .filter(s -> !clarificationSlotIds.contains(s.slotId()))
                .filter(s -> !isSlotAlreadyAddressedInAnswer(s, text, normText))
                .toList();
        var conflicts = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.CONFLICT && groundedSlotIds.contains(s.slotId()))
                .filter(s -> !text.contains("冲突") && !text.contains("不一致"))
                .toList();
        var failed = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.FAILED)
                .toList();
        if (!missing.isEmpty()) {
            parts.add("以下方面在当前授权文档中未能找到充分依据：" + missing.stream().map(Slot::factQuestion).collect(Collectors.joining("；")) + "。");
        }
        if (!conflicts.isEmpty()) {
            parts.add("以下方面在不同来源中存在冲突表述，已并列呈现可见依据：" + conflicts.stream().map(Slot::factQuestion).collect(Collectors.joining("；")) + "。");
        }
        if (!failed.isEmpty()) {
            parts.add("部分子查询执行异常未能核实：" + failed.stream().map(Slot::factQuestion).collect(Collectors.joining("；")) + "。");
        }
        if (state.clarificationNeeded() && state.clarificationInfo() != null) {
            String clarifyQ = state.clarificationInfo().clarificationQuestion();
            if (clarifyQ != null && !clarifyQ.isBlank() && !text.contains(clarifyQ)) {
                parts.add("需要进一步确认：" + clarifyQ);
            }
        }
        return String.join("\n", parts);
    }

    /**
     * Prevents self-contradictory or duplicate missing-slot notices when the verified answer body
     * already answered that slot via another verified claim OR already explicitly acknowledged it as unmentioned.
     */
    private static boolean isSlotAlreadyAddressedInAnswer(Slot slot, String rawAnswer, String normAnswer) {
        if (rawAnswer == null || rawAnswer.isBlank()) return false;
        String normSlot = normalizeUnitsForGrounding(slot.factQuestion());
        double cov = RerankClient.termCoverage(normSlot, normAnswer);
        boolean explicitlyAcknowledgedMissing = rawAnswer.contains("未找到") || rawAnswer.contains("未提及")
                || rawAnswer.contains("无相关依据") || rawAnswer.contains("无法给出");
        if (explicitlyAcknowledgedMissing && cov >= 0.25) {
            return true;
        }
        // If another verified claim in the final answer already thoroughly covered this slot's key terms with citations,
        // do NOT append a contradictory "未能找到充分依据" suffix.
        return cov >= 0.55 && Pattern.compile("\\[\\d+\\]").matcher(rawAnswer).find();
    }

    private String buildVerifiedAnswerPrompt(AgenticState state, List<DraftClaim> claims,
                                             List<RetrieveHit> sources, List<String> promptExcerpts,
                                             Map<String, Integer> idToIndex, String historySummary) {
        var sb = new StringBuilder();
        sb.append("【用户问题】\n").append(state.resolvedQuestion()).append("\n\n");
        if (historySummary != null && !historySummary.isBlank()) {
            sb.append("【上轮对话摘要】\n").append(historySummary).append("\n\n");
        }
        sb.append("【已核实槽位与断言】\n");
        var clarificationSlotIds = state.gaps().stream()
                .filter(g -> g.kind() == GapKind.NEED_CLARIFICATION)
                .map(SlotGap::slotId)
                .collect(Collectors.toSet());
        for (var slot : state.slots()) {
            String statusLabel = clarificationSlotIds.contains(slot.slotId())
                    ? "NEED_CLARIFICATION（缺少用户前提，正文暂不对该槽位作结论或声称无依据，由系统统一向用户确认）"
                    : slot.status().name();
            sb.append("- 槽位 ").append(slot.slotId()).append("（").append(statusLabel).append("）：")
                    .append(slot.factQuestion()).append("\n");
            for (var claim : claims) {
                if (!claim.slotId().equals(slot.slotId())) continue;
                String refs = claim.evidenceIds().stream()
                        .map(idToIndex::get)
                        .filter(Objects::nonNull)
                        .map(i -> "[" + i + "]")
                        .collect(Collectors.joining());
                sb.append("  * ").append(claim.conclusion()).append(refs).append("\n");
            }
        }
        sb.append("\n【条件分支作答约束】\n")
                .append("若已核实证据包含多个适用条件分支且用户未指明自身适用条件，只允许客观陈述有依据的条件分支并标注引用，严禁猜测用户具体适用哪一分支。\n");
        sb.append("\n【已核实可见原文】\n");
        var distinctDocs = new LinkedHashSet<String>();
        for (int i = 0; i < sources.size(); i++) {
            var hit = sources.get(i);
            distinctDocs.add(hit.docId());
            String body = i < promptExcerpts.size() ? promptExcerpts.get(i) : hit.snippet();
            sb.append("[").append(i + 1).append("] 《").append(hit.docName()).append("》v")
                    .append(Objects.requireNonNullElse(hit.docVersion(), 1)).append("\n")
                    .append(body).append("\n\n");
        }
        boolean hasConflictOrMultiDoc = distinctDocs.size() >= 2
                || state.slots().stream().anyMatch(s -> s.status() == SlotStatus.CONFLICT);
        if (hasConflictOrMultiDoc) {
            sb.append("【多来源引用要求】\n")
                    .append("以上可见原文包含多篇来源文档。若问题涉及不同规则、政策、版本或条件对比/冲突，且可见原文中既有双方原始文档又有汇总/适用范围说明，请在对应结论句末同时引用双方原始文档编号（及汇总说明，如有），避免仅引用单一汇总说明。\n");
        }
        return sb.toString();
    }

    private String buildMockVerifiedAnswer(AgenticState state, List<DraftClaim> claims, Map<String, Integer> idToIndex) {
        var sb = new StringBuilder();
        var seenSentences = new HashSet<String>();
        for (var slot : state.slots()) {
            var slotClaims = claims.stream().filter(c -> c.slotId().equals(slot.slotId())).toList();
            if (slot.status() == SlotStatus.CONFLICT && !slotClaims.isEmpty()) {
                sb.append("关于「").append(slot.factQuestion()).append("」存在不同来源表述：");
                for (var c : slotClaims) {
                    String cleaned = cleanSentence(c.conclusion());
                    if (cleaned.isEmpty() || !seenSentences.add(normalizeQuery(cleaned))) continue;
                    String refs = formatRefs(c.evidenceIds(), idToIndex);
                    sb.append(cleaned).append(refs).append("；");
                }
                sb.append("\n");
            } else if (!slotClaims.isEmpty()) {
                for (var c : slotClaims) {
                    String cleaned = cleanSentence(c.conclusion());
                    if (cleaned.isEmpty() || !seenSentences.add(normalizeQuery(cleaned))) continue;
                    String refs = formatRefs(c.evidenceIds(), idToIndex);
                    sb.append(cleaned).append(refs).append("。");
                }
            }
        }
        return sb.toString().strip();
    }

    private static String formatRefs(List<String> evidenceIds, Map<String, Integer> idToIndex) {
        return evidenceIds.stream()
                .map(idToIndex::get)
                .filter(Objects::nonNull)
                .distinct()
                .limit(4)
                .map(i -> "[" + i + "]")
                .collect(Collectors.joining());
    }

    private static String cleanSentence(String text) {
        return text == null ? "" : text.strip().replaceAll("[。！？!?；;]+$", "");
    }

    private String buildMockPlanJson(String question) {
        var parts = Arrays.stream(CLAUSE_SPLIT.split(question == null ? "" : question.strip()))
                .map(String::strip)
                .filter(s -> s.length() >= 3)
                .distinct()
                .limit(properties.maxSubQuestions())
                .toList();
        if (parts.isEmpty()) {
            parts = List.of(question == null || question.isBlank() ? "核心问题" : question.strip());
        }
        var subs = new ArrayList<Map<String, Object>>();
        var slots = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < parts.size(); i++) {
            String qid = "q" + (i + 1);
            String sid = "s" + (i + 1);
            String part = parts.get(i);
            subs.add(Map.of("id", qid, "question", part, "constraints", List.of()));
            slots.add(Map.of("slotId", sid, "subQuestionId", qid, "factQuestion", part, "required", true, "queryHints", List.of(part)));
        }
        return ProviderHttp.json(Map.of(
                "needsClarification", false,
                "clarificationQuestion", "",
                "subQuestions", subs,
                "slots", slots));
    }

    private String buildMockDraftJson(AgenticState state) {
        var claims = new ArrayList<Map<String, Object>>();
        var gaps = new ArrayList<Map<String, Object>>();
        var usedSentences = new HashSet<String>();
        int idx = 1;
        for (var slot : state.slots()) {
            var candidates = slot.evidenceIds().stream()
                    .map(state.evidencePool()::get)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparingDouble((EvidenceEntry e) -> RerankClient.termCoverage(slot.factQuestion(), e.content())).reversed())
                    .toList();
            if (candidates.isEmpty()) {
                gaps.add(Map.of("slotId", slot.slotId(), "reason", "未检索到相关证据", "kind", "missing", "hint", slot.factQuestion()));
                continue;
            }
            // Pick the highest-coverage candidate that yields a fresh (non-duplicate) sentence for this slot.
            EvidenceEntry best = candidates.getFirst();
            double bestCov = RerankClient.termCoverage(
                    normalizeUnitsForGrounding(slot.factQuestion()),
                    normalizeUnitsForGrounding(best.content()));
            if (bestCov < 0.12 || (bestCov < 0.18 && best.hit().scores().finalScore() < 0.45)) {
                gaps.add(Map.of("slotId", slot.slotId(), "reason", "候选证据相关性不足", "kind", "missing", "hint", slot.factQuestion()));
                continue;
            }
            String sentence = extractBestSentence(slot.factQuestion(), best.content(), usedSentences);
            if (sentence == null || sentence.isBlank() || isMarkdownTableHeaderOrSeparator(sentence)) {
                gaps.add(Map.of("slotId", slot.slotId(), "reason", "候选证据缺少有效事实句", "kind", "missing", "hint", slot.factQuestion()));
                continue;
            }
            if (usedSentences.contains(normalizeQuery(sentence)) && candidates.size() > 1) {
                for (int i = 1; i < candidates.size(); i++) {
                    var alt = candidates.get(i);
                    double altCov = RerankClient.termCoverage(
                            normalizeUnitsForGrounding(slot.factQuestion()),
                            normalizeUnitsForGrounding(alt.content()));
                    if (altCov < 0.15) continue;
                    String altSentence = extractBestSentence(slot.factQuestion(), alt.content(), usedSentences);
                    if (altSentence != null && !altSentence.isBlank()
                            && !isMarkdownTableHeaderOrSeparator(altSentence)
                            && !usedSentences.contains(normalizeQuery(altSentence))) {
                        best = alt;
                        sentence = altSentence;
                        break;
                    }
                }
            }
            usedSentences.add(normalizeQuery(sentence));

            // Bind primary evidence plus up to 1 complementary distinct-document evidence strongly matching this slot.
            var boundIds = new ArrayList<String>();
            boundIds.add(best.evidenceId());
            String primaryDocId = best.hit().docId();
            for (var cand : candidates) {
                if (boundIds.size() >= 2) break;
                if (cand.hit().docId().equals(primaryDocId)) continue;
                if (RerankClient.termCoverage(slot.factQuestion(), cand.content()) >= 0.25) {
                    boundIds.add(cand.evidenceId());
                }
            }

            claims.add(Map.of(
                    "claimId", "c" + (idx++),
                    "slotId", slot.slotId(),
                    "conclusion", sentence,
                    "evidenceIds", List.copyOf(boundIds),
                    "directEvidence", true));
        }
        return ProviderHttp.json(Map.of("claims", claims, "gaps", gaps));
    }

    private String buildMockScaJson(AgenticState state, Map<String, SlotStatus> deterministic, Map<String, String> reasons) {
        var items = new ArrayList<Map<String, Object>>();
        for (var slot : state.slots()) {
            var st = deterministic.getOrDefault(slot.slotId(), SlotStatus.MISSING);
            String label = switch (st) {
                case SUPPORTED -> "supported";
                case CONFLICT -> "conflict";
                default -> "missing";
            };
            items.add(Map.of(
                    "slotId", slot.slotId(),
                    "status", label,
                    "reason", reasons.getOrDefault(slot.slotId(), ""),
                    "rewriteHint", st == SlotStatus.CONFLICT ? "" : slot.factQuestion()));
        }
        return ProviderHttp.json(Map.of("slots", items));
    }

    private String buildMockRewriteJson(AgenticState state, List<SlotGap> gaps) {
        var queries = new ArrayList<Map<String, Object>>();
        for (var gap : gaps) {
            var tokens = TextUtils.tokenize(gap.rewriteHint() != null && !gap.rewriteHint().isBlank() ? gap.rewriteHint() : state.resolvedQuestion());
            String rewritten = String.join(" ", tokens.stream().limit(6).toList()) + " 规则 说明";
            String norm = normalizeQuery(rewritten);
            if (!norm.isEmpty() && !state.executedQueries().contains(norm)) {
                queries.add(Map.of("slotId", gap.slotId(), "query", rewritten.strip()));
            }
        }
        return ProviderHttp.json(Map.of("queries", queries));
    }

    private static String extractBestSentence(String query, String content, Set<String> usedSentences) {
        String normQ = normalizeUnitsForGrounding(query);
        var parts = Arrays.stream(content.split("[。！？!?\\n]"))
                .map(String::strip)
                .filter(s -> !s.isEmpty() && !isMarkdownTableHeaderOrSeparator(s))
                .map(s -> formatTableRowIfApplicable(s, content))
                .toList();
        if (parts.isEmpty()) return "";
        if (usedSentences != null && !usedSentences.isEmpty()) {
            var fresh = parts.stream()
                    .filter(s -> !usedSentences.contains(normalizeQuery(s)))
                    .max(Comparator.comparingDouble(s -> RerankClient.termCoverage(normQ, normalizeUnitsForGrounding(s))))
                    .orElse(null);
            if (fresh != null && RerankClient.termCoverage(normQ, normalizeUnitsForGrounding(fresh)) >= 0.15) {
                return fresh;
            }
        }
        return parts.stream()
                .max(Comparator.comparingDouble(s -> RerankClient.termCoverage(normQ, normalizeUnitsForGrounding(s))))
                .orElse(clip(content, 160));
    }

    private Map<String, JsonNullable<String>> imageUrls(List<RetrieveHit> sources, CancellationToken cancel) {
        var images = new HashMap<String, JsonNullable<String>>();
        for (var hit : sources) {
            cancel.throwIfCancelled();
            repository.chunk(hit.chunkId()).filter(c -> hit.docId().equals(c.docId()))
                    .ifPresent(c -> images.put(hit.chunkId(), c.imageUrl()));
        }
        return images;
    }

    private static RetrieveDebugResult syntheticDebug(String query, List<RetrieveHit> hits) {
        return new RetrieveDebugResult(query, query, List.of(), List.of(),
                new RouteDecision(RouteIntent.CONCEPT, false, ModelComplexity.BALANCED, "复用本轮查询结果"),
                JsonNullable.undefined(), false, false, List.of(), List.of(), List.of(), true, null,
                hits, hits, new RetrieveTimingsMs(0, 0, 0, 0, 0, 0, 0, 0));
    }

    private static void recordStage(Consumer<ChatEvent> sink, AgenticState state, String stage, int round,
                                    double durationMs, String message, String terminationReason) {
        state.traces().add(new StageTrace(stage, round, state.slots().size(), state.coveredSlots(),
                state.evidencePool().size(), durationMs, terminationReason));
        try (var ignored = com.ragworkbench.observability.LangfuseTracer.active().startSpan(
                "agentic." + stage, Map.of("round", round, "slots", state.slots().size(),
                        "covered", state.coveredSlots(), "poolSize", state.evidencePool().size(),
                        "durationMs", Math.round(durationMs * 100.0) / 100.0,
                        "terminationReason", terminationReason == null ? "" : terminationReason))) {
            // Recorded for Langfuse timeline correlation.
        }
        emitStage(sink, state, stage, round, message, terminationReason, null);
    }

    private static void emitStage(Consumer<ChatEvent> sink, AgenticState state, String stage, int round,
                                  String message, String terminationReason, Boolean degraded) {
        if (sink == null) return;
        sink.accept(new ChatEvent.Stage(stage, round, state.slots().size(), state.coveredSlots(),
                state.evidencePool().size(), message, terminationReason, degraded));
    }

    private static void recordRoundTrace(AgenticState state, int round, String rewriteReason, List<String> rewriteQueries) {
        var slotTraces = state.slots().stream()
                .map(s -> new RoundSlotTrace(s.slotId(), s.factQuestion(), s.status().name(), s.note(), List.copyOf(s.evidenceIds())))
                .toList();
        var candidateTraces = state.claims().stream()
                .map(c -> new CandidateClaimTrace(c.claimId(), c.slotId(), c.conclusion(), c.evidenceIds()))
                .toList();
        var verifiedTraces = state.verifiedClaims().stream()
                .map(vc -> new VerifiedClaimTrace(vc.claimId(), vc.slotId(), vc.conclusion(), vc.validEvidenceIds()))
                .toList();
        var failureTraces = List.copyOf(state.lastRoundFailures());
        state.roundTraces().add(new RoundTrace(
                round,
                slotTraces,
                candidateTraces,
                verifiedTraces,
                failureTraces,
                rewriteReason,
                rewriteQueries == null || rewriteQueries.isEmpty() ? null : rewriteQueries));
    }

    private AgenticSummary summary(AgenticState state, AgenticBudget budget) {
        boolean includeTrace = properties.evalTraceEnabled();
        return new AgenticSummary(
                ChatMode.DEEP.value(),
                state.round(),
                state.slots().size(),
                state.coveredSlots(),
                state.missingSlots(),
                state.conflictSlots(),
                state.failedSlots(),
                state.evidencePool().size(),
                budget.retrievalsUsed(),
                budget.modelCalls(),
                budget.estimatedTokens(),
                budget.actualTokens(),
                state.terminationReason(),
                state.degradedToBasic(),
                state.degradeReason(),
                List.copyOf(state.traces()),
                state.compressionStats(),
                state.attemptedQueries().isEmpty() ? null : List.copyOf(state.attemptedQueries()),
                state.degradeStage(),
                state.degradeErrorType(),
                budget.actualPromptTokens() > 0 ? budget.actualPromptTokens() : null,
                budget.actualCompletionTokens() > 0 ? budget.actualCompletionTokens() : null,
                includeTrace && !state.roundTraces().isEmpty() ? List.copyOf(state.roundTraces()) : null,
                includeTrace && !state.finalGenerationEvidence().isEmpty() ? List.copyOf(state.finalGenerationEvidence()) : null,
                includeTrace && !state.stageCallDiagnostics().isEmpty() ? List.copyOf(state.stageCallDiagnostics()) : null,
                state.clarificationInfo());
    }

    private static boolean isDuplicateOrNearDuplicateQuery(String normCandidate, Set<String> executedQueries) {
        if (executedQueries.contains(normCandidate)) return true;
        var candTokens = new HashSet<>(TextUtils.tokenize(normCandidate));
        if (candTokens.isEmpty()) return true;
        for (String prior : executedQueries) {
            var priorTokens = new HashSet<>(TextUtils.tokenize(prior));
            if (priorTokens.isEmpty()) continue;
            int inter = 0;
            for (String t : candTokens) {
                if (priorTokens.contains(t)) inter++;
            }
            int union = candTokens.size() + priorTokens.size() - inter;
            if (union > 0 && (double) inter / union >= 0.85) {
                return true;
            }
        }
        return false;
    }

    private static void rethrowNonDegradable(RuntimeException error, CancellationToken cancel) {
        ModelGateway.rethrowControlFailure(error, cancel);
        if (error instanceof RagException rag) {
            String code = rag.detail().code();
            if ("RETRIEVAL_CORPUS_CHANGED".equals(code) || "FORBIDDEN".equals(code)
                    || "UNAUTHORIZED".equals(code) || "LLM_KEY_MISSING".equals(code)
                    || rag.status() == HttpStatus.UNAUTHORIZED || rag.status() == HttpStatus.FORBIDDEN) {
                throw rag;
            }
        }
    }

    private static boolean isTransient(RuntimeException error) {
        if (error instanceof RagException rag) {
            if (rag.status() == HttpStatus.UNAUTHORIZED || rag.status() == HttpStatus.FORBIDDEN) return false;
            return rag.detail().retryable();
        }
        return false;
    }

    private static JsonNode parseJsonLenient(String raw) throws IOException {
        if (raw == null) return null;
        String trimmed = raw.strip();
        var matcher = CODE_FENCE.matcher(trimmed);
        if (matcher.matches()) trimmed = matcher.group(1).strip();
        try {
            return ProviderHttp.read(trimmed);
        } catch (IOException primary) {
            String extracted = extractFirstJsonObject(trimmed);
            if (extracted != null && !extracted.equals(trimmed)) {
                return ProviderHttp.read(extracted);
            }
            throw primary;
        }
    }

    private static String extractFirstJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
            } else if (ch == '"') {
                inString = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    public static String canonicalEvidenceId(String docId, int docVersion, String chunkId) {
        return docId + ":v" + docVersion + ":" + chunkId;
    }

    private static String normalizeQuery(String query) {
        if (query == null) return "";
        return Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static double elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }
}
