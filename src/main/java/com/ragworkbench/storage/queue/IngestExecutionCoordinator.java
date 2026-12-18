package com.ragworkbench.storage.queue;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.JobStage;
import com.ragworkbench.contract.JobState;
import com.ragworkbench.contract.JobType;
import com.ragworkbench.contract.ParseJobStatus;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.DocumentStateMachine;
import com.ragworkbench.storage.cache.CacheService;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

@Component
public class IngestExecutionCoordinator {
    private static final String RETRYING = "任务执行失败，等待重试。";
    private static final String EXHAUSTED = "任务执行失败，已达到重试上限。";
    private static final String DEAD_LETTER = "任务进入死信队列。";
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)https?://\\S+|bearer\\s+\\S+|(?:password|token|secret|api[-_ ]?key|authorization)\\s*[:=]\\s*[^\\s,;]+");

    private final Repository repository;
    private final CacheService cache;
    private final DistributedLock lock;
    private final int maxRetries;
    private final Clock clock;
    private final LongConsumer sleeper;

    @Autowired
    public IngestExecutionCoordinator(Repository repository, CacheService cache, DistributedLock lock, RagProperties properties) {
        this(repository, cache, lock, properties.rocketmq().maxRetries(), Clock.systemUTC(), IngestExecutionCoordinator::sleep);
    }

    IngestExecutionCoordinator(Repository repository, CacheService cache, DistributedLock lock, int maxRetries,
                               Clock clock, LongConsumer sleeper) {
        this.repository = repository;
        this.cache = cache;
        this.lock = lock;
        this.maxRetries = maxRetries;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    void enqueue(IngestJob job, Runnable dispatch) {
        var status = job.status();
        if (status.state() != JobState.QUEUED) throw new IllegalArgumentException("New jobs must be queued");
        lock.runWithLock(status.docId(), () -> {
            var previous = latest(status.docId());
            boolean same = sameJob(previous, status);
            if (same && terminal(previous)) return;
            if (!same) cache.setJob(status);
            try {
                dispatch.run();
            } catch (RuntimeException e) {
                if (!same) {
                    try {
                        if (previous == null) cache.deleteJob(status.docId());
                        else cache.setJob(previous);
                    } catch (RuntimeException rollbackFailure) {
                        e.addSuppressed(rollbackFailure);
                    }
                }
                throw e;
            }
        });
    }

    void reserve(IngestJob job) {
        enqueue(job, () -> {});
    }

    public ParseJobStatus latest(String docId) {
        return cache.getJob(docId);
    }

    public void update(ParseJobStatus status) {
        lock.runWithLock(status.docId(), () -> {
            var current = latest(status.docId());
            if (sameJob(current, status) && !terminal(current)) cache.setJob(status);
        });
    }

    public void execute(IngestJob job, IngestJobHandler handler) {
        process(job, handler, true);
    }

    void executeForBroker(IngestJob job, IngestJobHandler handler) {
        process(job, handler, false);
    }

    private void process(IngestJob job, IngestJobHandler handler, boolean finalizeLocally) {
        lock.runWithLock(executionKey(job), () -> {
            var running = lock.runWithLock(job.status().docId(), () -> commitWork(job, handler, finalizeLocally));
            if (running != null) finishCommitted(job, handler, running, finalizeLocally);
        });
    }

    private static String executionKey(IngestJob job) {
        return "ingest-job:" + job.status().jobId();
    }

    private ParseJobStatus commitWork(IngestJob job, IngestJobHandler handler, boolean finalizeLocally) {
        var queued = job.status();
        var current = latestOrRecoverQueued(queued);
        if (!isCurrent(current, queued)) return null;
        var doc = repository.document(queued.docId()).orElse(null);
        if (doc == null) {
            fail(job, current, null, "找不到文档。");
            return null;
        }
        if (workCommitted(doc, current)) return current;
        // The repository write may have succeeded before the terminal Redis write failed.
        if (current.state() == JobState.RUNNING && doc.status() == failedState(queued.type())) {
            recordExhausted(job, current, doc,
                    doc.errorMsg() == null ? EXHAUSTED : sanitize(doc.errorMsg()), finalizeLocally);
            return null;
        }

        var active = activeState(queued.type());
        if (doc.status() != active) {
            try {
                repository.saveDocument(DocumentStateMachine.transition(doc, active, clock.millis(), null));
            } catch (RagException e) {
                if (!"INVALID_DOCUMENT_STATE".equals(e.detail().code())) throw e;
                fail(job, current, doc, e.getMessage());
                return null;
            }
        }

        int retry = Math.max(current.retryCount(), queued.retryCount());
        long started = current.startedAt() == null ? clock.millis() : current.startedAt();
        while (true) {
            var running = withStatus(current, JobState.RUNNING, current.stage(), current.progress(),
                    current.message(), retry, started, null);
            cache.setJob(running);
            Exception failure = invoke(() -> handler.handle(new IngestJob(running, job.work())));
            current = latestOrRestoreRunning(running);
            if (!isCurrent(current, queued)) return null;
            doc = repository.document(queued.docId()).orElse(null);
            if (doc != null && workCommitted(doc, current)) return current;
            int retriesUsed = retry - queued.retryCount();
            if (retriesUsed >= maxRetries) {
                recordExhausted(job, current, doc, failureReason(failure), finalizeLocally);
                return null;
            }

            var retrying = withStatus(current, JobState.RUNNING, current.stage(), current.progress(),
                    RETRYING, ++retry, started, null);
            cache.setJob(retrying);
            sleeper.accept(Math.min(5000L, 100L << Math.min(6, retriesUsed)));
            current = latestOrRestoreRunning(retrying);
            if (!isCurrent(current, queued)) return null;
        }
    }

    private void finishCommitted(IngestJob job, IngestJobHandler handler, ParseJobStatus running, boolean finalizeLocally) {
        var submitted = job.status();
        ParseJobStatus status = running;
        while (status != null) {
            var attempt = new IngestJob(status, job.work());
            Exception failure = invoke(() -> handler.afterCommit(attempt));
            status = lock.runWithLock(submitted.docId(), () -> {
                var current = latest(submitted.docId());
                if (current == null && repository.document(submitted.docId())
                        .filter(doc -> workCommitted(doc, attempt.status())).isPresent()) {
                    current = attempt.status();
                }
                // If afterCommit chained an auto-index job for a committed PARSE job, the latest job has
                // already atomically transitioned to the new INDEX job; do not overwrite it with PARSE DONE.
                if (!isCurrent(current, submitted)) return null;
                if (failure == null) {
                    cache.setJob(done(current));
                    return null;
                }
                if (current.retryCount() - submitted.retryCount() >= maxRetries) {
                    if (submitted.type() == JobType.PARSE) {
                        // Parse & APPROVED status are already durably committed in DB; mark PARSE DONE
                        // so recovery sweep or manual retry can enqueue INDEX without losing parsed state.
                        cache.setJob(done(current));
                        return null;
                    }
                    recordExhausted(job, current, repository.document(submitted.docId()).orElse(null),
                            failureReason(failure), finalizeLocally);
                    return null;
                }
                var retry = withStatus(current, JobState.RUNNING, current.stage(), current.progress(),
                        RETRYING, current.retryCount() + 1, current.startedAt(), null);
                cache.setJob(retry);
                return retry;
            });
            if (status != null) {
                int retriesUsed = Math.max(0, status.retryCount() - submitted.retryCount() - 1);
                sleeper.accept(Math.min(5000L, 100L << Math.min(6, retriesUsed)));
            }
        }
    }

    @FunctionalInterface
    private interface JobAction { void run() throws Exception; }

    private static Exception invoke(JobAction action) {
        try {
            action.run();
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ingest worker interrupted");
        } catch (Exception e) {
            return e;
        }
    }

    public void handleDeadLetter(IngestJob job, String reason) {
        handleDeadLetter(job, reason, null);
    }

    void handleDeadLetter(IngestJob job, String reason, IngestJobHandler handler) {
        var status = job.status();
        lock.runWithLock(executionKey(job), () -> {
            var committed = lock.runWithLock(status.docId(), () -> {
                var current = latestOrRecoverQueued(status);
                if (!isCurrent(current, status)) return null;
                var doc = repository.document(status.docId()).orElse(null);
                if (handler != null && doc != null && workCommitted(doc, current)) return current;
                fail(job, current, doc, reason == null ? DEAD_LETTER : sanitize(reason));
                return null;
            });
            if (committed != null) finishCommitted(job, handler, committed, true);
        });
    }

    private void recordExhausted(IngestJob job, ParseJobStatus current, DocumentItem doc, String reason,
                                 boolean finalizeLocally) {
        fail(job, current, doc, reason);
        // Persist the failure before handing the delivery back to RocketMQ for DLQ routing.
        if (!finalizeLocally) throw new IllegalStateException("Ingest retries exhausted");
    }

    private void fail(IngestJob job, ParseJobStatus current, DocumentItem doc, String reason) {
        long now = clock.millis();
        var type = job.status().type();
        if (doc != null && awaitingParse(doc, type)) {
            doc = DocumentStateMachine.transition(doc, DocumentStatus.PARSING, now, null);
        }
        var failed = failedState(type);
        if (doc != null && (doc.status() == activeState(type) || doc.status() == failed)) {
            repository.saveDocument(DocumentStateMachine.transition(doc, failed, now, reason));
        }
        cache.setJob(withStatus(current, JobState.FAILED, JobStage.FAILED, current.progress(),
                reason, current.retryCount(), current.startedAt(), now));
    }

    private ParseJobStatus done(ParseJobStatus current) {
        return withStatus(current, JobState.DONE, JobStage.DONE, 100, "已完成", current.retryCount(),
                current.startedAt(), clock.millis());
    }

    private static ParseJobStatus withStatus(ParseJobStatus source, JobState state, JobStage stage, int progress,
                                              String message, int retries, Long started, Long finished) {
        return new ParseJobStatus(source.jobId(), source.docId(), source.type(), state, stage, progress,
                message, retries, started, finished);
    }

    private static boolean workCommitted(DocumentItem doc, ParseJobStatus status) {
        if (status.state() != JobState.RUNNING) return false;
        return status.type() == JobType.INDEX
                ? doc.status() == DocumentStatus.INDEXED || doc.status() == DocumentStatus.ARCHIVED
                : doc.status() == DocumentStatus.PARSED || doc.status() == DocumentStatus.REVIEWING
                || doc.status() == DocumentStatus.APPROVED;
    }

    // Call while holding the document lock, so recovery cannot overwrite a newer job.
    private ParseJobStatus latestOrRecoverQueued(ParseJobStatus submitted) {
        var current = latest(submitted.docId());
        if (current != null || submitted.state() != JobState.QUEUED) return current;
        var doc = repository.document(submitted.docId()).orElse(null);
        if (doc == null || (doc.status() != activeState(submitted.type()) && !awaitingParse(doc, submitted.type()))) {
            return null;
        }
        cache.setJob(submitted);
        return submitted;
    }

    private ParseJobStatus latestOrRestoreRunning(ParseJobStatus running) {
        var current = latest(running.docId());
        if (current != null) return current;
        cache.setJob(running);
        return running;
    }

    private static boolean awaitingParse(DocumentItem doc, JobType type) {
        return type == JobType.PARSE && doc.status() == DocumentStatus.UPLOADED;
    }

    private static DocumentStatus activeState(JobType type) {
        return type == JobType.PARSE ? DocumentStatus.PARSING : DocumentStatus.INDEXING;
    }

    private static DocumentStatus failedState(JobType type) {
        return type == JobType.PARSE ? DocumentStatus.PARSE_FAILED : DocumentStatus.INDEX_FAILED;
    }

    private static boolean isCurrent(ParseJobStatus current, ParseJobStatus submitted) {
        return sameJob(current, submitted) && !terminal(current);
    }

    private static boolean sameJob(ParseJobStatus current, ParseJobStatus submitted) {
        return current != null && current.jobId().equals(submitted.jobId()) && current.type() == submitted.type();
    }

    private static boolean terminal(ParseJobStatus status) {
        return status.state() == JobState.DONE || status.state() == JobState.FAILED;
    }

    private static String failureReason(Exception failure) {
        if (failure instanceof RagException e && e.detail().code().matches("[A-Z][A-Z0-9_]{0,63}")) {
            return "任务执行失败（" + e.detail().code() + "）。";
        }
        return EXHAUSTED;
    }

    private static String sanitize(String reason) {
        String clean = SENSITIVE.matcher(reason.replaceAll("[\\p{Cntrl}\\p{Cf}]+", " ")).replaceAll("[已隐藏]").strip();
        if (clean.isBlank()) return DEAD_LETTER;
        int length = Math.min(240, clean.codePointCount(0, clean.length()));
        return clean.substring(0, clean.offsetByCodePoints(0, length));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ingest retry interrupted");
        }
    }
}
