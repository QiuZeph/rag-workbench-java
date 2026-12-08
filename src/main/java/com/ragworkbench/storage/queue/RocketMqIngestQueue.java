package com.ragworkbench.storage.queue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.JobType;
import com.ragworkbench.contract.ParseJobStatus;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Objects;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
public class RocketMqIngestQueue implements IngestQueue {
    private static final Logger LOG = LoggerFactory.getLogger(RocketMqIngestQueue.class);

    private final RocketMQTemplate rocket;
    private final ObjectMapper json;
    private final IngestExecutionCoordinator coordinator;
    private final String nameServer;
    private final ArrayList<DefaultMQPushConsumer> consumers = new ArrayList<>();

    public RocketMqIngestQueue(RocketMQTemplate rocket, ObjectMapper json, IngestExecutionCoordinator coordinator,
                               RagProperties properties) {
        this.rocket = rocket;
        this.json = json;
        this.coordinator = coordinator;
        this.nameServer = properties.rocketmq().nameServer();
    }

    @Override
    public synchronized void start(IngestJobHandler handler) {
        Objects.requireNonNull(handler);
        if (!consumers.isEmpty()) return;
        try {
            subscribe(IngestTopics.PARSE_DLQ, IngestTopics.PARSE_GROUP + "-dlq", JobType.PARSE, true, handler);
            subscribe(IngestTopics.INDEX_DLQ, IngestTopics.INDEX_GROUP + "-dlq", JobType.INDEX, true, handler);
            subscribe(IngestTopics.PARSE, IngestTopics.PARSE_GROUP, JobType.PARSE, false, handler);
            subscribe(IngestTopics.INDEX, IngestTopics.INDEX_GROUP, JobType.INDEX, false, handler);
        } catch (MQClientException | RuntimeException e) {
            shutdown();
            throw new IllegalStateException("Could not start RocketMQ ingest consumers", e);
        }
    }

    private void subscribe(String topic, String group, JobType expected, boolean deadLetter,
                           IngestJobHandler handler) throws MQClientException {
        var consumer = new DefaultMQPushConsumer(group);
        consumers.add(consumer);
        consumer.setNamesrvAddr(nameServer);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        // The coordinator owns application retries. RocketMQ routes a failed delivery to the group's DLQ.
        consumer.setMaxReconsumeTimes(deadLetter ? 16 : 0);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.subscribe(topic, "*");
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            try {
                for (var message : messages) consume(message.getBody(), expected, deadLetter, handler);
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch (IOException | RuntimeException e) {
                LOG.warn("RocketMQ ingest delivery failed for {}", group);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
        consumer.start();
    }

    void consume(byte[] message, JobType expected, boolean deadLetter, IngestJobHandler handler) throws IOException {
        IngestJob job = json.readValue(message, IngestJob.class);
        if (job.status().type() != expected) throw new IOException("Job was delivered to the wrong ingest topic");
        if (deadLetter) coordinator.handleDeadLetter(job, null, handler);
        else coordinator.executeForBroker(job, handler);
    }

    @Override
    public void enqueue(IngestJob job) {
        final String payload;
        try {
            payload = json.writeValueAsString(job);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not encode ingest job");
        }
        var message = MessageBuilder.withPayload(payload).setHeader(RocketMQHeaders.KEYS, job.status().jobId()).build();
        coordinator.enqueue(job, () -> {
            var result = rocket.syncSend(IngestTopics.topic(job.status().type()), message);
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("RocketMQ did not acknowledge ingest job");
            }
        });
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
        try {
            var client = rocket.getProducer().getDefaultMQProducerImpl().getmQClientFactory().getMQClientAPIImpl();
            return !client.getBrokerClusterInfo(2000).getBrokerAddrTable().isEmpty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @PreDestroy
    synchronized void shutdown() {
        consumers.forEach(DefaultMQPushConsumer::shutdown);
        consumers.clear();
    }
}
