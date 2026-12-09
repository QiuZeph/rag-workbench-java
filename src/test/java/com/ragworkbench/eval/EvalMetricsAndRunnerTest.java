package com.ragworkbench.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.api.EvaluationService.Options;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.EvalGroup;
import com.ragworkbench.contract.EvalGroupMetrics;
import com.ragworkbench.contract.EvalQuestionDiff;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalSubset;
import com.ragworkbench.contract.EvidenceLevel;
import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.ModelComplexity;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.contract.RetrieveDebugResult;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.RetrieveRequest;
import com.ragworkbench.contract.RetrieveScores;
import com.ragworkbench.contract.RetrieveTimingsMs;
import com.ragworkbench.contract.RouteDecision;
import com.ragworkbench.contract.RouteIntent;
import com.ragworkbench.contract.TermHit;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.provider.GatewayRequest;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.retrieve.RetrievalOptions;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.storage.repo.Repository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openapitools.jackson.nullable.JsonNullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"rag.mode=mock", "rag.seed-demo=true"})
class EvalMetricsAndRunnerTest {
    @TempDir static Path reports;
    @Autowired TestRestTemplate rest;
    @Autowired ObjectMapper json;
    @Autowired Repository repository;
    @Autowired RagProperties properties;
    @Autowired AnswerVerifier verifier;
    @Autowired ChatService chat;
    @Autowired ModelGateway gateway;
    @MockitoSpyBean HybridRetrievalService retrieval;

    @DynamicPropertySource
    static void evaluationPaths(DynamicPropertyRegistry properties) {
        properties.add("rag.eval.report-dir", () -> reports.toString());
        properties.add("rag.eval.dataset-dir", () -> reports.toString());
    }

    @BeforeAll
    static void invalidDataset() throws Exception {
        Files.writeString(reports.resolve("invalid.jsonl"), "{\"id\":\"q\",\"query\":1,\"goldChunkIds\":[]}");
        Files.writeString(reports.resolve("fails.jsonl"), "{\"id\":\"f\",\"query\":\"failure fixture\",\"goldChunkIds\":[]}");
    }

    @Test
    void computesTsMetricsWithDuplicateIdsAndMissingRanks() {
        var ranked = List.of("wrong", "a", "a", "b");
        var gold = List.of("a", "a", "b", "c");
        assertThat(EvalMetrics.recallAtK(ranked, gold, 3)).isEqualTo(1.0 / 3);
        assertThat(EvalMetrics.precisionAtK(ranked, gold, 5)).isEqualTo(2.0 / 5);
        assertThat(EvalMetrics.mrr(ranked, gold)).isEqualTo(.5);
        assertThat(EvalMetrics.ndcgAtK(ranked, gold, 10))
                .isCloseTo((1 / log2(3) + 1 / log2(5)) / (1 + 1 / log2(3) + 1 / log2(4)), within(1e-12));
        assertThat(EvalMetrics.hitRateAt10(ranked, gold)).isEqualTo(1);
        assertThat(EvalMetrics.hitRateAt10(ranked, List.of())).isZero();
        assertThat(EvalMetrics.recallAtK(ranked, List.of(), 10)).isZero();
        assertThat(EvalMetrics.mrr(ranked, List.of())).isZero();
        assertThat(EvalMetrics.ndcgAtK(ranked, List.of(), 10)).isZero();
        assertThat(EvalMetrics.precisionAtK(ranked, gold, 0)).isZero();
        assertThat(EvalMetrics.average(List.of(1, 2, 6))).isEqualTo(3);
        assertThat(EvalMetrics.median(List.of(8, 2, 1, 4))).isEqualTo(3);
        assertThat(EvalMetrics.median(List.of(8, 2, 1))).isEqualTo(2);
        assertThat(EvalMetrics.median(List.of())).isZero();
    }

    @Test
    void httpValidationAndAsyncReportPersistence() throws Exception {
        assertDatasetError("../mock", HttpStatus.BAD_REQUEST, "INVALID_DATASET_ID");
        assertDatasetError("", HttpStatus.BAD_REQUEST, "INVALID_DATASET_ID");
        assertDatasetError("missing", HttpStatus.NOT_FOUND, "DATASET_NOT_FOUND");
        assertDatasetError("invalid", HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DATASET");

        var started = rest.postForEntity("/api/eval/run", Map.of("datasetId", "mock", "groups", List.of("B3")), String.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String id = json.readTree(started.getBody()).path("evalJobId").asText();
        await().untilAsserted(() -> assertThat(repository.report(id)).isPresent());
        assertThat(Files.isRegularFile(reports.resolve("report-" + id + ".json"))).isTrue();
        var response = rest.getForEntity("/api/eval/reports/" + id, String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var report = json.readTree(response.getBody());
        assertThat(report.path("groups").get(0).asText()).isEqualTo("B3");
        assertThat(report.path("questions")).hasSize(4);
    }

    @Test
    void httpReportSurfacesAsyncFailure() throws Exception {
        doThrow(new RagException("EVAL_BUDGET_EXCEEDED", "预算耗尽", HttpStatus.TOO_MANY_REQUESTS, false, Map.of()))
                .when(retrieval).retrieve(argThat(query -> query.query().equals("failure fixture")), any(RetrievalOptions.class), any());
        var started = rest.postForEntity("/api/eval/run", Map.of("datasetId", "fails"), String.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String id = json.readTree(started.getBody()).path("evalJobId").asText();
        await().untilAsserted(() -> {
            var response = rest.getForEntity("/api/eval/reports/" + id, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(json.readTree(response.getBody()).at("/error/code").asText()).isEqualTo("EVAL_BUDGET_EXCEEDED");
        });
        assertThat(repository.report(id)).isEmpty();
        assertThat(reports.resolve("report-" + id + ".json")).doesNotExist();
    }

    @Test
    void allAblationsAndOmittedBaselineUseFrozenCorpusAndIsolatedCache(@TempDir Path temp) throws Exception {
        var repo = new MockRepository(json);
        repo.insertDocument(doc("z", DocumentStatus.INDEXED));
        repo.insertDocument(doc("a", DocumentStatus.INDEXED));
        repo.insertDocument(doc("excluded", DocumentStatus.ARCHIVED));
        var retrieve = mock(HybridRetrievalService.class);
        var requests = new ArrayList<RetrieveRequest>();
        var options = new ArrayList<RetrievalOptions>();
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest request = call.getArgument(0);
            RetrievalOptions configuration = call.getArgument(1);
            requests.add(request);
            options.add(configuration);
            if (request.query().equals("missing")) return result(request.query(), List.of(), false);
            return result(request.query(), configuration.vectorOnly() ? List.of(hit("incorrect")) : List.of(hit("hit")),
                    request.enableGlossary());
        });
        var question = new EvalQuestion("q", "evaluation", List.of("hit"), List.of("a"), true, null,
                "MULTI_CLAUSE", "answer", List.of("HYDE_ELIGIBLE"));
        var noAnswer = new EvalQuestion("n", "missing", List.of(), null, false, null, null, null, null);
        Path dataset = dataset(temp, List.of(question, noAnswer));
        var runner = runner(temp, dataset, repo, retrieve, chat, gateway, properties);
        var report = runner.run(new Options("ablation", null, false));
        assertThat(report.groups()).containsExactly(EvalGroup.values());
        assertThat(report.metrics()).extracting(EvalGroupMetrics::label)
                .containsExactly("纯向量", "混合检索与 RRF", "加入精排", "加入术语改写", "展开父块", "条件 HyDE");
        assertThat(report.metrics()).extracting(EvalGroupMetrics::refusalAccuracy).containsOnly(1.0);
        assertThat(report.questions()).filteredOn(row -> row.questionId().equals("n"))
                .extracting(EvalQuestionDiff::refused).containsOnly(true);
        assertThat(report.subsets()).filteredOn(row -> row.group() == EvalGroup.B0)
                .extracting(row -> row.subset()).containsExactlyInAnyOrder(EvalSubset.FACT_LOOKUP,
                        EvalSubset.HYDE_ELIGIBLE, EvalSubset.GLOSSARY, EvalSubset.MULTI_CLAUSE);

        for (int i = 0; i < requests.size(); i++) {
            int step = i / 2;
            var request = requests.get(i);
            var configuration = options.get(i);
            assertThat(request.topK()).isEqualTo(10);
            assertThat(request.enableRerank()).isEqualTo(step >= 2);
            assertThat(request.enableGlossary()).isEqualTo(step >= 3);
            assertThat(request.enableParentExpand()).isEqualTo(step >= 4);
            assertThat(request.enableHyde()).isEqualTo(step >= 5);
            assertThat(configuration.vectorOnly()).isEqualTo(step == 0);
            assertThat(configuration.fixedWeights() && configuration.isolateCache() && configuration.allowLlm()).isTrue();
            assertThat(configuration.rateLimited()).isFalse();
            assertThat(configuration.corpusIds()).containsExactly("a", "z");
            assertThat(configuration.budget()).isSameAs(options.getFirst().budget());
        }
        var selected = runner.run(new Options("ablation", List.of(EvalGroup.B5, EvalGroup.B3), false));
        assertThat(requests).hasSize(18);
        assertThat(options.get(12).vectorOnly()).isTrue();
        assertThat(options.get(12).budget()).isNotSameAs(options.getFirst().budget());
        assertThat(selected.groups()).containsExactly(EvalGroup.B3, EvalGroup.B5);
        assertThat(selected.metrics()).extracting(EvalGroupMetrics::deltaRecallAt10VsB0).containsOnly(.5);
        assertThat(selected.questions()).filteredOn(row -> row.questionId().equals("q"))
                .extracting(EvalQuestionDiff::deltaRecallAt10VsB0).containsOnly(1.0);
        assertThat(selected.corpusVersion()).isEqualTo(report.corpusVersion()).matches("[a-f0-9]{64}");
        assertThat(selected.datasetVersion()).isEqualTo(report.datasetVersion()).matches("[a-f0-9]{64}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"corpus", "glossary"})
    void rejectsDriftAndReleasesGuard(String change, @TempDir Path temp) {
        var repo = new MockRepository(json);
        var retrieve = mock(HybridRetrievalService.class);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            if (change.equals("corpus")) repo.insertDocument(doc("new", DocumentStatus.INDEXED));
            else repo.saveTerm(new GlossaryTerm("new", "term", List.of(), "definition", List.of(), "general", null, null));
            return result("fixture", List.of(), false);
        });
        var runner = runner(temp, null, repo, retrieve, chat, gateway, properties);
        var options = new Options("mock", List.of(EvalGroup.B0), false);
        assertError(() -> runner.run(options), "EVAL_CORPUS_CHANGED", HttpStatus.CONFLICT);
        assertThat(repo.reports()).isEmpty();
        assertThat(runner.run(options).questions()).hasSize(4);
    }

    @Test
    void rejectsConcurrentRunsWhileVirtualThreadIsActive(@TempDir Path temp) throws Exception {
        var repo = new MockRepository(json);
        var retrieve = mock(HybridRetrievalService.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test release timed out");
            return result("fixture", List.of(), false);
        });
        var runner = runner(temp, null, repo, retrieve, chat, gateway, properties);
        var options = new Options("mock", List.of(EvalGroup.B0), false);
        String id = runner.start(options).evalJobId();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertError(() -> runner.run(options), "EVAL_ALREADY_RUNNING", HttpStatus.CONFLICT);
            assertError(() -> runner.start(options), "EVAL_ALREADY_RUNNING", HttpStatus.CONFLICT);
        } finally {
            release.countDown();
        }
        await().untilAsserted(() -> assertThat(repo.report(id)).isPresent());
        assertThat(runner.failure(id)).isEmpty();
    }

    @Test
    void hardBudgetAbortsBeforeRemainingAblationsOrPublication(@TempDir Path temp) {
        var repo = new MockRepository(json);
        var retrieve = mock(HybridRetrievalService.class);
        var limited = spy(properties);
        doReturn(new RagProperties.Budget(0, 0)).when(limited).budget();
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrievalOptions options = call.getArgument(1);
            options.budget().useLlm();
            throw new AssertionError("The exhausted budget should interrupt evaluation");
        });
        var runner = runner(temp, null, repo, retrieve, chat, gateway, limited);
        assertError(() -> runner.run(new Options("mock", null, false)), "EVAL_BUDGET_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS);
        assertThat(repo.reports()).isEmpty();
        assertThat(temp).isEmptyDirectory();
    }

    @Test
    void budgetAbortPublishesOnlyCompleteGroups(@TempDir Path temp) throws Exception {
        var repo = new MockRepository(json);
        var retrieve = mock(HybridRetrievalService.class);
        var limited = spy(properties);
        doReturn(new RagProperties.Budget(1, 100)).when(limited).budget();
        var first = new EvalQuestion("first", "first question", List.of("hit"), null, true, false, null, null, null);
        var second = new EvalQuestion("second", "second question", List.of("hit"), null, true, false, null, null, null);
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenAnswer(call -> {
            RetrieveRequest request = call.getArgument(0);
            RetrievalOptions options = call.getArgument(1);
            if (Boolean.TRUE.equals(request.enableRerank())) options.budget().useRerank();
            return result(request.query(), List.of(hit("hit")), Boolean.TRUE.equals(request.enableRerank()));
        });
        var runner = runner(temp, dataset(temp, List.of(first, second)), repo, retrieve, chat, gateway, limited);
        var completed = runner.runWithQuestions(new Options("fixture", null, false), null);
        var report = completed.report();
        assertThat(report.groups()).containsExactly(EvalGroup.B0, EvalGroup.B1);
        assertThat(report.metrics()).extracting(EvalGroupMetrics::n).containsExactly(2, 2);
        assertThat(report.questions()).extracting(EvalQuestionDiff::group)
                .containsExactly(EvalGroup.B0, EvalGroup.B0, EvalGroup.B1, EvalGroup.B1);
        assertThat(report.subsets()).noneMatch(row -> row.subset() == EvalSubset.GLOSSARY);
        var written = json.readTree(completed.path().toFile());
        var summary = new EvalCliRunner(runner, json).summary(completed);
        for (var node : List.of(written, summary)) {
            assertThat(node.path("partial").asBoolean()).isTrue();
            assertThat(node.path("abortCode").asText()).isEqualTo("EVAL_BUDGET_EXCEEDED");
            assertThat(node.path("abortedGroup").asText()).isEqualTo("B2");
            assertThat(node.path("abortedQuestionId").asText()).isEqualTo("second");
        }
        assertThat(json.treeToValue(written, EvalReportDetail.class)).isEqualTo(report);
        assertThat(repo.report(report.id())).contains(report);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "{\"id\":\" \",\"query\":\"valid\",\"goldChunkIds\":[]}",
            "{\"id\":\"q\",\"query\":\" \",\"goldChunkIds\":[]}",
            "{\"id\":\"q\",\"query\":\"valid\",\"goldChunkIds\":null}",
            "{\"id\":\"q\",\"query\":\"valid\",\"goldChunkIds\":[\" \"]}",
            "{\"id\":\"q\",\"query\":\"valid\",\"goldChunkIds\":[],\"goldDocIds\":[\"\"]}",
            "{\"id\":\"q\",\"query\":\"valid\",\"goldChunkIds\":[]}\n{\"id\":\"q\",\"query\":\"other\",\"goldChunkIds\":[]}"})
    void rejectsMalformedDatasets(String contents, @TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("fixture.jsonl"), contents);
        assertError(() -> loader(temp).load("fixture"), "INVALID_DATASET", HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void boundsDatasetBytes(@TempDir Path temp) throws Exception {
        try (var file = Files.newByteChannel(temp.resolve("fixture.jsonl"), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            file.position(10 * 1024 * 1024).write(java.nio.ByteBuffer.wrap(new byte[]{'\n'}));
        }
        assertError(() -> loader(temp).load("fixture"), "INVALID_DATASET", HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void boundsDatasetLineLength(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("fixture.jsonl"), " ".repeat(65_537) + "\n" + validQuestion(1));
        assertError(() -> loader(temp).load("fixture"), "INVALID_DATASET", HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void boundsDatasetQuestionCount(@TempDir Path temp) throws Exception {
        try (var file = Files.newBufferedWriter(temp.resolve("fixture.jsonl"))) {
            for (int i = 0; i < 10_001; i++) {
                file.write(validQuestion(i));
                file.newLine();
            }
        }
        assertError(() -> loader(temp).load("fixture"), "INVALID_DATASET", HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void rejectsDatasetSymlinkEscapingConfiguredDirectory(@TempDir Path temp, TestReporter reporter) throws Exception {
        Path base = Files.createDirectory(temp.resolve("datasets"));
        Path target = Files.writeString(temp.resolve("outside.jsonl"), validQuestion(1));
        try {
            Files.createSymbolicLink(base.resolve("fixture.jsonl"), target);
        } catch (IOException | UnsupportedOperationException | SecurityException failure) {
            reporter.publishEntry("Symbolic link unavailable, testing the resolved path check", failure.toString());
            Path baseReal = base.toRealPath();
            Path targetReal = target.toRealPath();
            assertError(() -> EvalDatasetLoader.requireContainedFile(baseReal, targetReal),
                    "INVALID_DATASET_ID", HttpStatus.BAD_REQUEST);
            return;
        }
        assertError(() -> loader(base).load("fixture"), "INVALID_DATASET_ID", HttpStatus.BAD_REQUEST);
    }

    private EvalDatasetLoader loader(Path dir) {
        return new EvalDatasetLoader(new EvalProperties(dir, null, dir, false, null, null, false, null), properties, json);
    }

    private static String validQuestion(int id) {
        return "{\"id\":\"q%d\",\"query\":\"fixture\",\"goldChunkIds\":[]}".formatted(id);
    }

    @Test
    void judgeScoresParentContentAndAveragesOnlyValidResponses(@TempDir Path temp) throws Exception {
        var repo = new MockRepository(json);
        var retrieve = mock(HybridRetrievalService.class);
        var generator = mock(ChatService.class);
        var judge = mock(ModelGateway.class);
        var prompts = new ArrayList<GatewayRequest>();
        when(retrieve.retrieve(any(), any(RetrievalOptions.class), any())).thenReturn(result("fixture", List.of(hit("hit")), true));
        when(generator.evaluationAnswer(any(), any(), any()))
                .thenReturn(new ChatService.EvaluationAnswer(EvidenceLevel.NORMAL, "Answer", 1, null));
        when(judge.complete(any(GatewayRequest.class), any())).thenAnswer(call -> {
            GatewayRequest request = call.getArgument(0);
            prompts.add(request);
            return switch (prompts.size()) {
                case 1 -> "```json\n{\"faithfulness\":0.75,\"relevancy\":1,\"completeness\":0.5}\n```";
                case 2 -> "{\"faithfulness\":0.9,\"relevancy\":1,\"completeness\":1.1}";
                case 3 -> throw new RagException("LLM_REQUEST_FAILED", "上游临时失败", HttpStatus.BAD_GATEWAY, true, Map.of());
                default -> "{\"faithfulness\":0.25,\"relevancy\":0.5,\"completeness\":1}";
            };
        });
        var questions = List.of(question("q1", true), question("q2", true), question("q3", true),
                question("q4", true), question("q5", false));
        var runner = runner(temp, dataset(temp, questions), repo, retrieve, generator, judge, properties);
        var report = runner.run(new Options("judge", List.of(EvalGroup.B4), true));
        assertThat(prompts).hasSize(4).allSatisfy(prompt -> {
            assertThat(prompt.tier()).isEqualTo(Tier.BALANCED);
            assertThat(prompt.json()).isTrue();
            assertThat(prompt.maxTokens()).isEqualTo(1024);
            assertThat(prompt.messages().getLast().content()).contains("\"parentContent\":\"Expanded neighboring clause\"");
        });
        assertThat(report.judgeSamples()).extracting(sample -> sample.questionId()).containsExactly("q1", "q4");
        var metrics = report.metrics().getFirst();
        assertThat(metrics.avgCitations()).isEqualTo(1);
        assertThat(metrics.judgeFaithfulness()).isEqualTo(.5);
        assertThat(metrics.judgeRelevancy()).isEqualTo(.75);
        assertThat(metrics.judgeCompleteness()).isEqualTo(.75);
    }

    @Test
    void d1RunsAllFortyEightQuestionsAndPersistsAReport(@TempDir Path temp) throws Exception {
        Path dataset = Path.of("..", "rag-workbench", "eval", "dataset-u1.jsonl").toAbsolutePath().normalize();
        assertThat(dataset).isRegularFile();
        Path output = temp.resolve("d1-report.json");
        var runner = runner(temp, dataset, repository, retrieval, chat, gateway, properties);
        var complete = runner.runWithQuestions(new Options("dataset-u1", null, false), output);
        var report = complete.report();
        assertThat(report.groups()).containsExactly(EvalGroup.values());
        assertThat(report.questions()).hasSize(48 * 6).allSatisfy(row -> assertThat(row.refused()).isNotNull());
        assertThat(report.metrics()).extracting(EvalGroupMetrics::n).containsExactly(48, 48, 48, 48, 48, 48);
        assertThat(report.subsets()).filteredOn(row -> row.subset() == EvalSubset.MULTI_CLAUSE).hasSize(6);
        assertThat(repository.report(report.id())).contains(report);
        assertThat(json.readValue(output.toFile(), com.ragworkbench.contract.EvalReportDetail.class)).isEqualTo(report);
        var summary = new EvalCliRunner(runner, json).summary(complete);
        assertThat(summary.path("questionCount").asInt()).isEqualTo(48);
        assertThat(summary.path("answerableCount").asInt()).isEqualTo(40);
        assertThat(summary.path("unanswerableCount").asInt()).isEqualTo(8);
        assertThat(summary.path("metrics")).hasSize(6).allSatisfy(group -> {
            assertThat(group.path("trueRefusalRate").asDouble()).isBetween(0.0, 1.0);
            assertThat(group.path("falseRefusalRate").asDouble()).isBetween(0.0, 1.0);
        });
        try (var entries = Files.list(temp)) {
            assertThat(entries.toList()).containsExactly(output);
        }
    }

    private EvaluationRunnerService runner(Path temp, Path dataset, Repository repo, HybridRetrievalService retrieve,
                                           ChatService generator, ModelGateway model, RagProperties rag) {
        var settings = new EvalProperties(temp, dataset, temp, false, null, null, false, null);
        return new EvaluationRunnerService(settings, new EvalDatasetLoader(settings, rag, json),
                new EvalReportBuilder(rag, json, repo, retrieve, verifier, generator, model), repo, json);
    }

    private Path dataset(Path temp, List<EvalQuestion> questions) throws IOException {
        var lines = new ArrayList<String>();
        for (var question : questions) lines.add(json.writeValueAsString(question));
        return Files.write(temp.resolve("fixture.jsonl"), lines);
    }

    private static EvalQuestion question(String id, boolean marked) {
        return new EvalQuestion(id, "fixture", List.of("hit"), null, true, marked, null, null, null);
    }

    private static DocumentItem doc(String id, DocumentStatus status) {
        return new DocumentItem(id, id, "md", 0, id, 1, status, PipelineType.GENERAL_SECTION,
                null, null, null, 1, 0, null, null, null, 1, 1);
    }

    private static RetrieveHit hit(String id) {
        return new RetrieveHit(id, "a", "Document", 1, ChunkKind.TEXT, "Snippet", "Expanded neighboring clause",
                List.of(), List.of(), new RetrieveScores(null, 1.0, 1.0, null, 1));
    }

    private static RetrieveDebugResult result(String query, List<RetrieveHit> hits, boolean glossary) {
        var route = new RouteDecision(RouteIntent.FACT_LOOKUP, false, ModelComplexity.FAST, "fixture");
        var terms = glossary ? List.of(new TermHit("term", "term", "definition", 1)) : List.<TermHit>of();
        return new RetrieveDebugResult(query, query, List.of(), terms, route, JsonNullable.of(null), null, false,
                List.of(), hits, null, false, new RetrievalFilters(null, null, null), hits, hits,
                new RetrieveTimingsMs(0, 0, 0, 0, 0, 0, 0, 0));
    }

    private static void assertError(Runnable run, String code, HttpStatus status) {
        assertThatThrownBy(run::run).isInstanceOfSatisfying(RagException.class, failure -> {
            assertThat(failure.detail().code()).isEqualTo(code);
            assertThat(failure.status()).isEqualTo(status);
        });
    }

    private void assertDatasetError(String id, HttpStatus status, String code) throws Exception {
        var response = rest.postForEntity("/api/eval/run", Map.of("datasetId", id), String.class);
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(json.readTree(response.getBody()).at("/error/code").asText()).isEqualTo(code);
    }

    private double log2(double value) {
        return Math.log(value) / Math.log(2);
    }
}
