package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.JobState;
import com.ragworkbench.shared.DocumentStateMachine;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ragworkbench.Phase1Fixtures.*;
import static com.ragworkbench.storage.queue.IngestExecutionCoordinatorTest.parseJob;
import static org.assertj.core.api.Assertions.assertThat;

class MockIngestQueueTest {
    @Test
    void runsAsynchronouslyOnVirtualThreadsAndExecutesDuplicateOnlyOnce() throws Exception {
        var repo = new MockRepository(JSON);
        var doc = document(DocumentStatus.PARSING);
        repo.insertDocument(doc);
        var cache = new MockCacheService(new SimpleMeterRegistry());
        var coordinator = new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 0, Clock.systemUTC(), ignored -> {});
        var queue = new MockIngestQueue(coordinator);
        var completed = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var virtual = new AtomicBoolean();
        var job = parseJob("d");
        try {
            queue.start(ignored -> {
                calls.incrementAndGet();
                virtual.set(Thread.currentThread().isVirtual());
                repo.saveDocument(DocumentStateMachine.transition(doc, DocumentStatus.PARSED));
                completed.countDown();
            });
            queue.enqueue(job);
            queue.enqueue(job);
            assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3))
                    .until(() -> queue.latest("d").state() == JobState.DONE);
            assertThat(virtual).isTrue();
            assertThat(calls).hasValue(1);
        } finally {
            queue.shutdown();
        }
    }
}
