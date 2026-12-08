package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.*;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import com.ragworkbench.shared.DocumentStateMachine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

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
        });
        coordinator.execute(job, ignored -> attempts.incrementAndGet());
        assertThat(attempts).hasValue(3);
        assertThat(sleeps).containsExactly(100L, 200L);
        assertThat(coordinator.latest(doc.id()).state()).isEqualTo(JobState.DONE);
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
