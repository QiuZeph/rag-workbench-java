
package com.ragworkbench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "rag.mode=mock")
@AutoConfigureObservability
class MockStartupTest {
    private static final ObjectMapper JSON = new JsonMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    @Qualifier("applicationTaskExecutor")
    private Executor executor;

    @Test
    void exposesExactMockHealthContract() throws Exception {
        var response = get("/api/health");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
                {"status":"ready","mode":"mock","docStoreMode":"hybrid-dual","services":{"mysql":true,"redis":true,"elasticsearch":true,"milvus":true,"minio":true},"models":{"fast":"qwen4-35b-a3b","balanced":"glm-5.4","premium":"qwen4-max","embed":"qwen3.7-text-embedding-flash","rerank":"qwen3-rerank","vlmOcr":"qwen3.8-omni-flash"},"indexedChunks":0}
                """));
    }

    @Test
    void reportsActuatorUpWithoutExternalClients() throws Exception {
        var response = get("/actuator/health");
        assertThat(response.statusCode()).isEqualTo(200);
        var health = JSON.readTree(response.body());
        assertThat(health.path("status").asText()).isEqualTo("UP");
        assertThat(health.path("components").has("db")).isFalse();
        assertThat(health.path("components").has("redis")).isFalse();
        assertThat(health.path("components").has("elasticsearch")).isFalse();
        assertThat(context.getBeanNamesForType(javax.sql.DataSource.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.apache.ibatis.session.SqlSessionFactory.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.elasticsearch.client.RestClient.class)).isEmpty();
        assertThat(context.getBeanNamesForType(co.elastic.clients.elasticsearch.ElasticsearchClient.class)).isEmpty();
        assertThat(context.getBeanNamesForType(io.milvus.v2.client.MilvusClientV2.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.redisson.api.RedissonClient.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.springframework.data.redis.connection.RedisConnectionFactory.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.apache.rocketmq.spring.core.RocketMQTemplate.class)).isEmpty();
        assertThat(context.getBeanNamesForType(org.springframework.ai.chat.model.ChatModel.class)).isEmpty();
    }

    @Test
    void executesApplicationTasksOnVirtualThreads() throws Exception {
        var virtual = new java.util.concurrent.CompletableFuture<Boolean>();
        executor.execute(() -> virtual.complete(Thread.currentThread().isVirtual()));
        assertThat(virtual.get(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void exposesMetricsAndPrometheus() throws Exception {
        assertThat(get("/actuator/metrics").statusCode()).isEqualTo(200);
        var scrape = get("/actuator/prometheus");
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body()).contains("jvm_memory_used_bytes");
    }

    @Test
    void missingRouteUsesContractError() throws Exception {
        var response = get("/api/missing");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
                {"error":{"code":"NOT_FOUND","message":"找不到接口。","retryable":false,"details":{}}}
                """));
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
