package com.ragworkbench.eval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.api.EvaluationService.Options;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.EvalGroup;
import com.ragworkbench.contract.EvalGroupMetrics;
import com.ragworkbench.contract.EvalJudgeSample;
import com.ragworkbench.contract.EvalModels;
import com.ragworkbench.contract.EvalQuestionDiff;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalSubset;
import com.ragworkbench.contract.EvalSubsetMetrics;
import com.ragworkbench.contract.EvidenceLevel;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.RetrieveRequest;
import com.ragworkbench.contract.RouteIntent;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.EvalBudget;
import com.ragworkbench.provider.GatewayRequest;
import com.ragworkbench.provider.LlmCompletionRequest.Message;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.HydeGenerator;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.storage.repo.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;
import java.util.stream.IntStream;

import static com.ragworkbench.eval.EvalMetrics.*;

@Component
final class EvalReportBuilder {
    private static final Logger LOG = LoggerFactory.getLogger(EvalReportBuilder.class);
    private static final String BUDGET_EXCEEDED = "EVAL_BUDGET_EXCEEDED";
    private static final List<String> LABELS = List.of("纯向量", "混合检索与 RRF", "加入精排", "加入术语改写", "展开父块", "条件 HyDE");
    private static final HydeGenerator.Options DEFAULT_HYDE = new HydeGenerator.Options(false, null, false, null);
    private static final String JUDGE_PROMPT = "根据证据和问题给回答评分。忠实度衡量陈述是否有证据支持，相关性衡量是否切题，"
            + "完整性衡量是否回答了问题涉及的全部要点、条件和例外。只返回 JSON {faithfulness:0到1,relevancy:0到1,completeness:0到1}。";

    private final RagProperties properties;
    private final ObjectMapper json;
    private final Repository repository;
    private final HybridRetrievalService retrieval;
    private final AnswerVerifier verifier;
    private final ChatService chat;
    private final ModelGateway gateway;

    EvalReportBuilder(RagProperties properties, ObjectMapper json, Repository repository, HybridRetrievalService retrieval,
                      AnswerVerifier verifier, ChatService chat, ModelGateway gateway) {
        this.properties = properties;
        this.json = json;
        this.repository = repository;
        this.retrieval = retrieval;
        this.verifier = verifier;
        this.chat = chat;
        this.gateway = gateway;
    }

    EvalReportDetail build(List<EvalQuestion> questions, Options options, String id) {
        var budget = new EvalBudget(properties.budget().llm(), properties.budget().rerank());
        var corpus = indexedCorpus();
        var corpusIds = corpus.stream().map(DocumentItem::id).toList();
        String corpusVersion = hash(corpus);
        String glossaryVersion = glossaryVersion();
        String datasetVersion = hash(questions);
        String gitSha = gitSha();
        long createdAt = System.currentTimeMillis();

        boolean judge = Boolean.TRUE.equals(options.enableJudgeSample());
        boolean hasMarked = questions.stream().anyMatch(question -> Boolean.TRUE.equals(question.judgeSample()));
        int fallbackSamples = Math.max(1, questions.size() / 10);
        var groups = new ArrayList<EvalGroup>();
        var metrics = new ArrayList<EvalGroupMetrics>();
        var diffs = new ArrayList<EvalQuestionDiff>();
        var judgeSamples = new ArrayList<EvalJudgeSample>();
        var subsets = new ArrayList<EvalSubsetMetrics>();
        var categories = IntStream.range(0, questions.size()).mapToObj(i -> EnumSet.noneOf(EvalSubset.class)).toList();
        double[] baseline = new double[questions.size()];
        double baselineRecall = 0;
        EvalGroup abortedGroup = null;
        String abortedQuestionId = null;

        evaluation:
        for (var group : EvalGroup.values()) {
            boolean selected = options.groups() == null || options.groups().contains(group);
            if (!selected && group != EvalGroup.B0) continue;
            int step = group.ordinal();
            var retrievalOptions = new RetrievalOptions(budget, step == 0, true, false, null, false,
                    null, corpusIds, true, true, null, false);
            var results = new ArrayList<Observation>(questions.size());
            var groupCategories = categories.stream().map(EnumSet::clone).toList();
            for (int index = 0; index < questions.size(); index++) {
                var question = questions.get(index);
                boolean sample = judge && selected
                        && (hasMarked ? Boolean.TRUE.equals(question.judgeSample()) : index < fallbackSamples);
                Observation result;
                try {
                    result = evaluate(question, group, retrievalOptions, baseline[index], groupCategories.get(index), sample);
                } catch (RagException failure) {
                    if (!BUDGET_EXCEEDED.equals(failure.detail().code()) || groups.isEmpty()) throw failure;
                    abortedGroup = group;
                    abortedQuestionId = question.id();
                    break evaluation;
                }
                if (group == EvalGroup.B0) baseline[index] = result.diff().recallAt10();
                results.add(result);
            }
            categories = groupCategories;

            double recall = mean(results, row -> row.diff().recallAt10());
            if (group == EvalGroup.B0) baselineRecall = recall;
            if (selected) {
                groups.add(group);
                var samples = results.stream().map(Observation::sample).filter(Objects::nonNull).toList();
                var summary = summarize(group, results, samples, recall, baselineRecall);
                metrics.add(summary);
                judgeSamples.addAll(samples);
                results.stream().map(Observation::diff).forEach(diffs::add);
                LOG.info("Completed evaluation group {} (n={}, recallAt10={}, p50={}ms, judgeSamples={})",
                        group, summary.n(), String.format("%.4f", summary.recallAt10()),
                        Math.round(summary.p50LatencyMs()), samples.size());
            }
        }
        if (!corpusVersion.equals(hash(indexedCorpus())) || !glossaryVersion.equals(glossaryVersion())) {
            throw new RagException("EVAL_CORPUS_CHANGED", "评测期间知识库发生修改，请重新运行。", HttpStatus.CONFLICT, true, Map.of());
        }
        var completedCategories = categories;
        for (int index = 0; index < groups.size(); index++) {
            int offset = index * questions.size();
            for (var subset : EvalSubset.values()) {
                var items = IntStream.range(0, questions.size()).filter(row -> completedCategories.get(row).contains(subset))
                        .mapToObj(row -> diffs.get(offset + row)).toList();
                if (!items.isEmpty()) {
                    subsets.add(new EvalSubsetMetrics(groups.get(index), subset, items.size(),
                            mean(items, EvalQuestionDiff::recallAt10), mean(items, EvalQuestionDiff::deltaRecallAt10VsB0)));
                }
            }
        }
        var models = new EvalModels(properties.embed().model(), Math.toIntExact(properties.embed().dimensions()),
                properties.rerank().model(), properties.llm().models().premium());
        return new EvalReportDetail(id, options.datasetId(), createdAt, corpusVersion, gitSha,
                List.copyOf(groups), List.copyOf(metrics), List.copyOf(diffs), models,
                judge ? List.copyOf(judgeSamples) : null, datasetVersion, List.copyOf(subsets),
                abortedGroup == null ? null : true, abortedGroup == null ? null : BUDGET_EXCEEDED,
                abortedGroup, abortedQuestionId);
    }

    private Observation evaluate(EvalQuestion question, EvalGroup group, RetrievalOptions options, double baseline,
                                 EnumSet<EvalSubset> categories, boolean sample) {
        int step = group.ordinal();
        var request = new RetrieveRequest(question.query(), null, 10, step >= 3, step >= 5, step >= 2, step >= 4,
                null, null, null, null);
        long start = System.nanoTime();
        var result = retrieval.retrieve(request, options, new CancellationToken());
        double latency = (System.nanoTime() - start) / 1_000_000.0;
        if (group == EvalGroup.B0) {
            if (result.route().intent() == RouteIntent.FACT_LOOKUP) categories.add(EvalSubset.FACT_LOOKUP);
            if (classified(question, EvalSubset.HYDE_ELIGIBLE) || HydeGenerator.shouldHyde(question.query(), result.route(), DEFAULT_HYDE)) {
                categories.add(EvalSubset.HYDE_ELIGIBLE);
            }
            if (EvalSubset.MULTI_CLAUSE.value().equals(question.category())) categories.add(EvalSubset.MULTI_CLAUSE);
        }
        if (!result.termHits().isEmpty()) categories.add(EvalSubset.GLOSSARY);

        var hits = result.finalTop();
        var ids = hits.stream().map(RetrieveHit::chunkId).toList();
        var gold = question.goldChunkIds();
        double recall = recallAtK(ids, gold, 10);
        boolean refused = verifier.evidenceLevel(hits, properties.evidence()) == EvidenceLevel.REFUSED;
        var docGold = question.goldDocIds();
        Double docRecall = docGold == null ? null : recallAtK(hits.stream().map(RetrieveHit::docId).toList(), docGold, 10);
        var diff = new EvalQuestionDiff(question.id(), question.query(), group, ids, gold, recall, docRecall,
                group == EvalGroup.B0 ? 0 : recall - baseline, latency, refused);
        Integer citations = null;
        EvalJudgeSample judged = null;
        if (sample) {
            try {
                var generated = chat.evaluationAnswer(question.query(), hits, options.budget());
                citations = generated.citations();
                if (generated.level() != EvidenceLevel.REFUSED) {
                    judged = judge(group, question, generated, hits, options.budget());
                }
            } catch (RuntimeException failure) {
                ModelGateway.rethrowControlFailure(failure, new CancellationToken());
                LOG.warn("Evaluation sample generation failed for question {} in {}: {}", question.id(), group,
                        failure instanceof RagException rag ? rag.detail().code() : failure.getClass().getSimpleName());
            }
        }
        Boolean refusalCorrect = Boolean.FALSE.equals(question.answerable()) ? refused : null;
        return new Observation(diff, recallAtK(ids, gold, 5), precisionAtK(ids, gold, 5), mrr(ids, gold),
                ndcgAtK(ids, gold, 10), hitRateAt10(ids, gold), citations, refusalCorrect, judged);
    }

    private EvalJudgeSample judge(EvalGroup group, EvalQuestion question, ChatService.EvaluationAnswer generated,
                                  List<RetrieveHit> hits, EvalBudget budget) {
        var payload = json.createObjectNode().put("question", question.query()).put("answer", generated.answer());
        var evidence = payload.putArray("evidence");
        for (var hit : hits) {
            var item = evidence.addObject().put("snippet", hit.snippet());
            if (hit.parentContent() != null) item.put("parentContent", hit.parentContent());
        }
        int hasAnswer = generated.answer().isEmpty() ? 0 : 1;
        String fallback = json.createObjectNode().put("faithfulness", generated.citations() > 0 ? 1 : 0)
                .put("relevancy", hasAnswer).put("completeness", hasAnswer).toString();
        var request = new GatewayRequest(Tier.BALANCED, List.of(new Message("system", JUDGE_PROMPT),
                new Message("user", payload.toString())), true, 1024, fallback, budget, false, null);
        var cancel = new CancellationToken();
        String raw;
        try {
            raw = gateway.complete(request, cancel);
        } catch (RuntimeException failure) {
            ModelGateway.rethrowControlFailure(failure, cancel);
            LOG.warn("Evaluation judge request failed for question {} in {}: {}", question.id(), group,
                    failure instanceof RagException rag ? rag.detail().code() : failure.getClass().getSimpleName());
            return null;
        }
        try {
            var response = json.readTree(stripJsonFence(raw));
            if (response == null || !response.isObject()) throw new IllegalArgumentException();
            return new EvalJudgeSample(question.id(), group, score(response.path("faithfulness")),
                    score(response.path("relevancy")), score(response.path("completeness")));
        } catch (JsonProcessingException | IllegalArgumentException ignored) {
            LOG.warn("Invalid evaluation judge response for question {} in {}", question.id(), group);
            return null;
        }
    }

    private static String stripJsonFence(String raw) {
        if (raw == null) return "";
        String trimmed = raw.strip();
        if (trimmed.startsWith("```")) {
            int newline = trimmed.indexOf('\n');
            if (newline >= 0) trimmed = trimmed.substring(newline + 1).strip();
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3).strip();
        }
        return trimmed;
    }

    private static double score(JsonNode value) {
        double number = value.asDouble(Double.NaN);
        if (!value.isNumber() || !Double.isFinite(number) || number < 0 || number > 1) throw new IllegalArgumentException();
        return number;
    }

    private static EvalGroupMetrics summarize(EvalGroup group, List<Observation> rows, List<EvalJudgeSample> samples,
                                              double recall, double baseline) {
        var citations = rows.stream().map(Observation::citations).filter(Objects::nonNull).toList();
        var refusals = rows.stream().map(Observation::refusalCorrect).filter(Objects::nonNull).toList();
        return new EvalGroupMetrics(group, LABELS.get(group.ordinal()), rows.size(), mean(rows, Observation::r5), recall,
                mean(rows, Observation::p5), mean(rows, Observation::mrr), mean(rows, Observation::ndcg), mean(rows, Observation::hit),
                median(rows.stream().map(row -> row.diff().latencyMs()).toList()), average(citations),
                mean(citations, count -> count == 0 ? 1 : 0), recall - baseline,
                nullableMean(refusals, refused -> refused ? 1 : 0), nullableMean(samples, EvalJudgeSample::faithfulness),
                nullableMean(samples, EvalJudgeSample::relevancy), nullableMean(samples, EvalJudgeSample::completeness));
    }

    private static <T> double mean(List<T> rows, ToDoubleFunction<T> get) {
        return rows.stream().mapToDouble(get).average().orElse(0);
    }

    private static <T> Double nullableMean(List<T> rows, ToDoubleFunction<T> get) {
        return rows.isEmpty() ? null : mean(rows, get);
    }

    private static boolean classified(EvalQuestion question, EvalSubset subset) {
        return subset.value().equals(question.category()) || (question.tags() != null && question.tags().contains(subset.value()));
    }

    private List<DocumentItem> indexedCorpus() {
        return repository.documents().stream().filter(doc -> doc.status() == DocumentStatus.INDEXED)
                .sorted(Comparator.comparing(DocumentItem::id)).toList();
    }

    private String glossaryVersion() {
        return hash(repository.terms().stream()
                .sorted(Comparator.comparing(term -> Objects.requireNonNullElse(term.id(), ""))).toList());
    }

    private String hash(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Unable to fingerprint evaluation data", failure);
        }
    }

    private static String gitSha() {
        Process git = null;
        try {
            git = new ProcessBuilder("git", "rev-parse", "HEAD").redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (git.waitFor(2, TimeUnit.SECONDS) && git.exitValue() == 0) {
                try (var output = git.getInputStream()) {
                    String hash = new String(output.readAllBytes(), StandardCharsets.UTF_8).strip();
                    if (!hash.isEmpty()) return hash;
                }
            }
        } catch (IOException ignored) {
            // A packaged application may be run outside a Git checkout.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (git != null && git.isAlive()) git.destroyForcibly();
        }
        return "uncommitted";
    }

    private record Observation(EvalQuestionDiff diff, double r5, double p5, double mrr, double ndcg,
                               double hit, Integer citations, Boolean refusalCorrect, EvalJudgeSample sample) {}
}
