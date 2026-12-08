package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.*;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.shared.DocumentStateMachine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.time.Clock;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class IngestExecutionCoordinatorTest {
    @Test
    void retriesThenSkipsDuplicateDelivery() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var sleeps = new ArrayList<Long>();
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 3, Clock.systemUTC(), sleeps::add);
        var job = parseJob(doc.id());
        coordinator.reserve(job);
        var attempts = new AtomicInteger();
        coordinator.execute(job, ignored -> {
            if (attempts.incrementAndGet() < 3) throw new IllegalStateException("synthetic");
            repo.saveDocument(DocumentStateMachine.transition(doc, DocumentStatus.PARSED));
        });
        coordinator.execute(job, ignored -> attempts.incrementAndGet());
        assertThat(attempts).hasValue(3);
        assertThat(sleeps).containsExactly(100L, 200L);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
    }

    @Test
    void exhaustsRetriesWhenHandlerReturnsWithoutCommittingDocument() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry());
        var pauses = new ArrayList<Long>();
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 1,
                Clock.systemUTC(), pauses::add);
        var job = parseJob(doc.id());
        coordinator.reserve(job);
        var attempts = new ArrayList<Integer>();
        coordinator.execute(job, new IngestJobHandler() {
            @Override public void handle(IngestJob attempt) {
                attempts.add(attempt.status().retryCount());
            }

            @Override public void afterCommit(IngestJob ignored) {
                fail("Post-commit hook ran before the document was committed");
            }
        });

        assertThat(attempts).containsExactly(0, 1);
        assertThat(pauses).containsExactly(100L);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.FAILED);
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.PARSE_FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = DocumentStatus.class, names = {"UPLOADED", "PARSING", "INDEXING"})
    void restoresMissingJobAndProcessesMatchingActiveDocument(DocumentStatus initial) {
        var repo = new MockRepository(JSON);
        var doc = document(initial);
        repo.insertDocument(doc);
        boolean indexing = initial == DocumentStatus.INDEXING;
        var job = indexing ? RocketMqIngestQueueTest.indexJob(doc.id()) : parseJob(doc.id());
        var committed = indexing ? DocumentStatus.INDEXED : DocumentStatus.PARSED;
        var cache = new MockCacheService(new SimpleMeterRegistry());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0,
                Clock.systemUTC(), ignored -> {});

        coordinator.executeForBroker(job, attempt -> {
            assertThat(coordinator.latest(doc.id())).isEqualTo(attempt.status());
            assertThat(attempt.status().state()).isEqualTo(JobState.RUNNING);
            assertThat(attempt.work()).isEqualTo(job.work());
            var currentDoc = repo.document(doc.id()).orElseThrow();
            repo.saveDocument(DocumentStateMachine.transition(currentDoc, committed));
        });

        var finished = coordinator.latest(doc.id());
        assertThat(finished).isNotNull();
        assertThat(finished.jobId()).isEqualTo(job.status().jobId());
        assertThat(finished.state()).isEqualTo(JobState.DONE);
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(committed);
    }

    @ParameterizedTest
    @EnumSource(value = DocumentStatus.class, names = {"INDEXING", "PARSED"})
    void skipsMissingParseJobForUnrelatedOrCompletedDocument(DocumentStatus initial) {
        var repo = new MockRepository(JSON);
        var doc = document(initial);
        repo.insertDocument(doc);
        var coordinator = new IngestExecutionCoordinator(repo, new MockCacheService(new SimpleMeterRegistry()),
                new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});

        coordinator.executeForBroker(parseJob(doc.id()), ignored -> fail("Unrelated parse delivery ran"));

        assertThat(coordinator.latest(doc.id())).isNull();
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(initial);
    }

    @ParameterizedTest
    @EnumSource(value = DocumentStatus.class, names = {"UPLOADED", "PARSING"})
    void deadLetterFailsDocumentWhenJobRecordIsMissing(DocumentStatus initial) {
        var repo = new MockRepository(JSON);
        var doc = document(initial);
        repo.insertDocument(doc);
        var coordinator = new IngestExecutionCoordinator(repo, new MockCacheService(new SimpleMeterRegistry()),
                new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});
        var job = parseJob(doc.id());

        coordinator.handleDeadLetter(job, "broker retry exhausted");

        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.PARSE_FAILED);
        var finished = coordinator.latest(doc.id());
        assertThat(finished.jobId()).isEqualTo(job.status().jobId());
        assertThat(finished.state()).isEqualTo(JobState.FAILED);
        assertThat(finished.message()).isEqualTo("broker retry exhausted");
    }

    @Test
    void restoresMissingJobAfterHandlerCommitsDocument() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0,
                Clock.systemUTC(), ignored -> {});
        var job = parseJob(doc.id());
        coordinator.reserve(job);

        coordinator.execute(job, ignored -> {
            repo.saveDocument(DocumentStateMachine.transition(doc, DocumentStatus.PARSED));
            cache.deleteJob(doc.id());
        });

        assertThat(coordinator.latest(doc.id())).isNotNull();
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
    }

    @Test
    void restoresMissingJobAndRetriesFailedPostCommitHook() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.INDEXING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 1,
                Clock.systemUTC(), ignored -> {});
        var job = RocketMqIngestQueueTest.indexJob(doc.id());
        coordinator.reserve(job);
        var writes = new AtomicInteger();
        var hooks = new AtomicInteger();

        coordinator.execute(job, new IngestJobHandler() {
            @Override public void handle(IngestJob ignored) {
                writes.incrementAndGet();
                repo.saveDocument(DocumentStateMachine.transition(doc, DocumentStatus.INDEXED));
            }

            @Override public void afterCommit(IngestJob ignored) {
                cache.deleteJob(doc.id());
                if (hooks.incrementAndGet() == 1) throw new IllegalStateException("transient archive error");
            }
        });

        assertThat(writes).hasValue(1);
        assertThat(hooks).hasValue(2);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
        assertThat(coordinator.latest(doc.id()).retryCount()).isEqualTo(1);
    }

    @Test
    void skipsSupersededWorkBeforeCallingTheHandler() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});
        var old = parseJob(doc.id());
        var newer = RocketMqIngestQueueTest.indexJob(doc.id());
        coordinator.reserve(old);
        coordinator.reserve(newer);
        coordinator.execute(old, ignored -> org.junit.jupiter.api.Assertions.fail("Superseded handler ran"));
        coordinator.handleDeadLetter(old, "stale");
        assertThat(coordinator.latest(doc.id())).isEqualTo(newer.status());
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.PARSING);
    }

    @Test
    void usesDocumentStateToRecoverACompletedDeliveryAfterStatusWriteWasLost() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.ARCHIVED);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var job = RocketMqIngestQueueTest.indexJob(doc.id());
        cache.setJob(new ParseJobStatus(job.status().jobId(), doc.id(), JobType.INDEX, JobState.RUNNING,
                JobStage.MILVUS_WRITE, 90, "indexing", 1, 10L, null));
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});
        coordinator.execute(job, ignored -> org.junit.jupiter.api.Assertions.fail("Already committed work ran again"));
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.ARCHIVED);
    }

    @Test
    void deadLetterRecordsSafeStatusAndDocumentError() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});
        var job = parseJob(doc.id());
        coordinator.reserve(job);
        coordinator.handleDeadLetter(job, "broker retry exhausted\n");
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.PARSE_FAILED);
        assertThat(repo.document(doc.id()).orElseThrow().errorMsg()).isEqualTo("broker retry exhausted");
        assertThat(coordinator.latest(doc.id()).stage()).isEqualTo(JobStage.FAILED);
    }

    @Test
    void postCommitRunsOutsideTheDocumentLockAndRetriesWithoutReapplyingWork() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.INDEXING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var lock = new MockDistributedLock();
        var pauses = new ArrayList<Long>();
        var coordinator = new IngestExecutionCoordinator(repo, cache, lock, 2, Clock.systemUTC(), pauses::add);
        var job = RocketMqIngestQueueTest.indexJob(doc.id());
        coordinator.reserve(job);
        var writes = new AtomicInteger();
        var hooks = new AtomicInteger();
        coordinator.execute(job, new IngestJobHandler() {
            @Override public void handle(IngestJob job) {
                writes.incrementAndGet();
                repo.saveDocument(DocumentStateMachine.transition(doc, DocumentStatus.INDEXED));
            }

            @Override public void afterCommit(IngestJob job) throws Exception {
                var observed = new CompletableFuture<JobState>();
                Thread.startVirtualThread(() -> lock.runWithLock(doc.id(),
                        () -> observed.complete(coordinator.latest(doc.id()).state())));
                assertThat(observed.get(2, TimeUnit.SECONDS)).isEqualTo(JobState.RUNNING);
                if (hooks.incrementAndGet() == 1) throw new IllegalStateException("transient archive error");
            }
        });
        assertThat(writes).hasValue(1);
        assertThat(hooks).hasValue(2);
        assertThat(pauses).containsExactly(100L);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
    }

    @Test
    void replayRetriesTheHookAndReportsExhaustionWhilePreservingCommittedIndex() {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.INDEXED);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry(), Clock.systemUTC());
        var job = RocketMqIngestQueueTest.indexJob(doc.id());
        cache.setJob(new ParseJobStatus(job.status().jobId(), doc.id(), JobType.INDEX, JobState.RUNNING,
                JobStage.MILVUS_WRITE, 85, "indexing", 0, 10L, null));
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 1, Clock.systemUTC(), ignored -> {});
        var hooks = new AtomicInteger();
        coordinator.execute(job, new IngestJobHandler() {
            @Override public void handle(IngestJob ignored) {
                org.junit.jupiter.api.Assertions.fail("Committed work ran again");
            }

            @Override public void afterCommit(IngestJob ignored) {
                hooks.incrementAndGet();
                throw new IllegalStateException("persistent archive error");
            }
        });
        assertThat(hooks).hasValue(2);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.FAILED);
        assertThat(repo.document(doc.id()).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
    }

    static IngestJob parseJob(String docId) {
        return new IngestJob(new ParseJobStatus("job", docId, JobType.PARSE, JobState.QUEUED,
                JobStage.UPLOAD_CHECK, 0, "waiting", 0, null, null), new ParseWork(null, null, null));
    }
}
