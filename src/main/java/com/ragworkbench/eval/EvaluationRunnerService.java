package com.ragworkbench.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.api.EvaluationService;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.error.RagException;
import com.ragworkbench.storage.repo.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public final class EvaluationRunnerService implements EvaluationService {
    private static final Logger LOG = LoggerFactory.getLogger(EvaluationRunnerService.class);
    private static final int MAX_FAILURES = 100;

    private final EvalProperties settings;
    private final EvalDatasetLoader loader;
    private final EvalReportBuilder builder;
    private final Repository repository;
    private final ObjectMapper json;
    private final AtomicBoolean running = new AtomicBoolean();
    private final Map<String, RagException> failures = new LinkedHashMap<>();

    EvaluationRunnerService(EvalProperties settings, EvalDatasetLoader loader, EvalReportBuilder builder,
                            Repository repository, ObjectMapper json) {
        this.settings = settings;
        this.loader = loader;
        this.builder = builder;
        this.repository = repository;
        this.json = json;
    }

    @Override
    public Started start(Options options) {
        acquire();
        String id = UUID.randomUUID().toString();
        try {
            var effective = settings(options);
            var questions = loader.load(effective.datasetId());
            Thread.ofVirtual().name("rag-eval-" + id).start(() -> {
                try {
                    complete(questions, effective, id, null);
                } catch (RuntimeException failure) {
                    remember(id, failure instanceof RagException rag ? rag : evaluationFailed());
                } finally {
                    running.set(false);
                }
            });
            return new Started(id);
        } catch (RuntimeException | Error failure) {
            running.set(false);
            throw failure;
        }
    }

    @Override
    public Optional<RagException> failure(String evalJobId) {
        synchronized (failures) {
            return Optional.ofNullable(failures.get(evalJobId));
        }
    }

    public EvalReportDetail run(Options options) {
        return run(options, null);
    }

    public EvalReportDetail run(Options options, Path outputPath) {
        return runWithQuestions(options, outputPath).report();
    }

    Completed runWithQuestions(Options options, Path outputPath) {
        acquire();
        try {
            var effective = settings(options);
            return complete(loader.load(effective.datasetId()), effective, UUID.randomUUID().toString(), outputPath);
        } finally {
            running.set(false);
        }
    }

    private Options settings(Options options) {
        var groups = options.groups() == null ? settings.groups() : options.groups();
        return new Options(loader.datasetId(options.datasetId()), groups == null ? null : List.copyOf(groups),
                Objects.requireNonNullElse(options.enableJudgeSample(), settings.enableJudgeSample()));
    }

    private void acquire() {
        if (!running.compareAndSet(false, true)) {
            throw new RagException("EVAL_ALREADY_RUNNING", "已有评测任务运行中。", HttpStatus.CONFLICT, true, Map.of());
        }
    }

    private Completed complete(List<EvalQuestion> questions, Options options, String id, Path output) {
        var report = builder.build(questions, options, id);
        Path path = output != null ? output : settings.outputPath();
        if (path == null) path = settings.reportDir().resolve("report-" + id + ".json");
        writeReport(report, path);
        repository.saveReport(report);
        return new Completed(report, questions, path);
    }

    private void writeReport(EvalReportDetail report, Path path) {
        Path absolute = path.toAbsolutePath();
        try {
            Files.createDirectories(absolute.getParent());
            Path temporary = Files.createTempFile(absolute.getParent(), "report-" + report.id() + "-", ".tmp");
            try {
                json.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), report);
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            LOG.warn("Unable to write evaluation report {}", report.id());
            throw evaluationFailed();
        }
    }

    private void remember(String id, RagException failure) {
        synchronized (failures) {
            failures.put(id, failure);
            if (failures.size() > MAX_FAILURES) failures.remove(failures.keySet().iterator().next());
        }
        LOG.warn("Evaluation {} failed with {}", id, failure.detail().code());
    }

    private static RagException evaluationFailed() {
        return new RagException("EVAL_FAILED", "评测执行失败。", HttpStatus.INTERNAL_SERVER_ERROR, true, Map.of());
    }

    record Completed(EvalReportDetail report, List<EvalQuestion> questions, Path path) {}
}
