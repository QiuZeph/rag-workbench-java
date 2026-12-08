package com.ragworkbench.storage.queue;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.JobStage;
import com.ragworkbench.contract.JobState;
import com.ragworkbench.contract.JobType;
import com.ragworkbench.contract.ParseJobStatus;
import com.ragworkbench.error.RagException;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ragworkbench.Phase1Fixtures.JSON;
import static com.ragworkbench.Phase1Fixtures.document;
import static com.ragworkbench.storage.queue.IngestExecutionCoordinatorTest.parseJob;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RocketMqIngestQueueTest {
    private final RocketMQTemplate template = mock(RocketMQTemplate.class);
    private final MockRepository repo = new MockRepository(JSON);
    private final MockCacheService cache = new MockCacheService(new SimpleMeterRegistry());
    private final IngestExecutionCoordinator coordinator =
            new IngestExecutionCoordinator(repo, cache, new MockDistributedLock(), 1, Clock.systemUTC(), ignored -> {});
    private final RocketMqIngestQueue queue = new RocketMqIngestQueue(template, JSON, coordinator, properties());

    @Test
    @SuppressWarnings("rawtypes")
    void sendsJsonWithExistingJobIdKeyToEachTopic() throws Exception {
        when(template.syncSend(anyString(), any(Message.class))).thenReturn(acknowledged());
        queue.enqueue(parseJob("p"));
        queue.enqueue(indexJob("i"));
        var messages = ArgumentCaptor.forClass(Message.class);
        verify(template).syncSend(eq("rag-ingest-parse"), messages.capture());
        verify(template).syncSend(eq("rag-ingest-index"), messages.capture());
        for (var message : messages.getAllValues()) {
            var job = JSON.readValue((String) message.getPayload(), IngestJob.class);
            assertThat(message.getHeaders().get(RocketMQHeaders.KEYS)).isEqualTo(job.status().jobId());
            assertThat(queue.latest(job.status().docId())).isEqualTo(job.status());
        }
        assertThat(JSON.readTree((String) messages.getValue().getPayload()).at("/work/type").asText()).isEqualTo("index");
    }

    @Test
    void restoresPreviousStatusIfPublishFails() {
        coordinator.reserve(parseJob("d"));
        when(template.syncSend(eq("rag-ingest-index"), any(Message.class))).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> queue.enqueue(indexJob("d"))).isInstanceOf(IllegalStateException.class);
        assertThat(queue.latest("d").type()).isEqualTo(JobType.PARSE);
    }

    @Test
    void registersBothConsumersAndDeadLetterListenersAndFinalizesIndexFailure() throws Exception {
        var calls = new AtomicInteger();
        repo.insertDocument(document(DocumentStatus.INDEXING));
        var job = indexJob("d");
        coordinator.reserve(job);
        try (var factory = mockConstruction(DefaultMQPushConsumer.class)) {
            queue.start(ignored -> {
                calls.incrementAndGet();
                throw new RagException("UPSTREAM_FAILED", "secret=synthetic");
            });
            var consumers = factory.constructed();
            assertThat(consumers).hasSize(4);
            verify(consumers.get(0)).subscribe("%DLQ%rag-ingest-parse-consumer", "*");
            verify(consumers.get(1)).subscribe("%DLQ%rag-ingest-index-consumer", "*");
            verify(consumers.get(2)).subscribe("rag-ingest-parse", "*");
            verify(consumers.get(3)).subscribe("rag-ingest-index", "*");
            verify(consumers.get(3)).setMaxReconsumeTimes(0);

            var main = listener(consumers.get(3));
            var dlq = listener(consumers.get(1));
            var delivery = new MessageExt();
            delivery.setBody(JSON.writeValueAsBytes(job));
            assertThat(main.consumeMessage(List.of(delivery), null)).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
            assertThat(calls).hasValue(2);
            assertThat(queue.latest("d").state()).isEqualTo(JobState.FAILED);
            assertThat(dlq.consumeMessage(List.of(delivery), null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            assertThat(main.consumeMessage(List.of(delivery), null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            assertThat(calls).hasValue(2);

            var failed = queue.latest("d");
            assertThat(failed.state()).isEqualTo(JobState.FAILED);
            assertThat(failed.stage()).isEqualTo(JobStage.FAILED);
            assertThat(failed.finishedAt()).isNotNull();
            assertThat(failed.message()).contains("UPSTREAM_FAILED").doesNotContain("synthetic");
            assertThat(repo.document("d").orElseThrow().status()).isEqualTo(DocumentStatus.INDEX_FAILED);
            assertThat(repo.document("d").orElseThrow().errorMsg()).isEqualTo(failed.message());
            queue.shutdown();
            consumers.forEach(consumer -> verify(consumer).shutdown());
        }
    }

    private static MessageListenerConcurrently listener(DefaultMQPushConsumer consumer) {
        var captor = ArgumentCaptor.forClass(MessageListenerConcurrently.class);
        verify(consumer).registerMessageListener(captor.capture());
        return captor.getValue();
    }

    private static SendResult acknowledged() {
        var result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        return result;
    }

    private static RagProperties properties() {
        var properties = mock(RagProperties.class);
        when(properties.rocketmq()).thenReturn(new RagProperties.Rocketmq("127.0.0.1:19876", 1));
        return properties;
    }

    static IngestJob indexJob(String docId) {
        return new IngestJob(new ParseJobStatus("job-index", docId, JobType.INDEX, JobState.QUEUED,
                JobStage.EMBEDDING, 0, "waiting", 0, null, null), new IndexWork(List.of("part"), true));
    }
}
