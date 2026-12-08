package com.ragworkbench.storage.queue;

import com.ragworkbench.contract.ParseJobStatus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockIngestQueue implements IngestQueue {
    private static final Logger LOG = LoggerFactory.getLogger(MockIngestQueue.class);

    private final IngestExecutionCoordinator coordinator;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile IngestJobHandler handler;

    public MockIngestQueue(IngestExecutionCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    @Override
    public synchronized void start(IngestJobHandler handler) {
        if (this.handler == null) this.handler = Objects.requireNonNull(handler);
    }

    @Override
    public void enqueue(IngestJob job) {
        var worker = handler;
        if (worker == null) throw new IllegalStateException("Ingest worker has not started");
        coordinator.enqueue(job, () -> executor.execute(() -> {
            try {
                coordinator.execute(job, worker);
            } catch (RuntimeException e) {
                LOG.warn("Mock ingest worker could not finalize a job");
                coordinator.handleDeadLetter(job, null, worker);
            }
        }));
    }

    @Override
    public void update(ParseJobStatus status) {
        coordinator.update(status);
    }

    @Override
    public ParseJobStatus latest(String docId) {
        return coordinator.latest(docId);
    }

    @Override
    public boolean health() {
        return !executor.isShutdown();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
