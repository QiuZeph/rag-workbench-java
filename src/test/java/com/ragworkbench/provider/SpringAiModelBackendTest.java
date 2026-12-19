package com.ragworkbench.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import static com.ragworkbench.Phase3Fixtures.properties;
import static com.ragworkbench.provider.LlmCompletionRequest.Tier.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class SpringAiModelBackendTest {
    private static final List<LlmCompletionRequest.Message> MESSAGES = List.of(
            new LlmCompletionRequest.Message("system", "JSON only"), new LlmCompletionRequest.Message("user", "请求"));

    @Test
    void realOpenAiAdapterUsesRequestOptionsStreamsUsageAndFallsBackOnHttp429() throws Exception {
        var received = new ConcurrentLinkedQueue<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var body = ProviderHttp.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                received.add(body);
                if (body.path("stream").asBoolean()) {
                    respond(exchange, 200, "text/event-stream; charset=utf-8", """
                            data: {"id":"stub","object":"chat.completion.chunk","created":1,"model":"qwen-fast","choices":[{"index":0,"delta":{"role":"assistant","content":"离线"}}]}

                            data: {"id":"stub","object":"chat.completion.chunk","created":1,"model":"qwen-fast","choices":[{"index":0,"delta":{"content":"测试"},"finish_reason":"stop"}]}

                            data: {"id":"stub","object":"chat.completion.chunk","created":1,"model":"qwen-fast","choices":[],"usage":{"prompt_tokens":11,"completion_tokens":4,"total_tokens":15}}

                            data: [DONE]

                            """);
                } else if ("qwen-premium".equals(body.path("model").asText())) {
                    respond(exchange, 429, "application/json", "{\"error\":{\"message\":\"stub limit\"}}");
                } else {
                    respond(exchange, 200, "application/json", """
                            {"id":"stub","object":"chat.completion","created":1,"model":"glm-5.4",
                            "choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}],
                            "usage":{"prompt_tokens":13,"completion_tokens":3,"total_tokens":16}}
                            """);
                }
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var config = properties(RagMode.LIVE, url);
            var backend = new SpringAiModelBackend(config.llm());
            var meters = new SimpleMeterRegistry();
            var gateway = new ModelGateway(config, ignored -> {}, meters, backend);
            var cancel = new CancellationToken();
            assertThat(gateway.complete(new GatewayRequest(PREMIUM, MESSAGES, true, 120, "", null, false, 5000), cancel))
                    .isEqualTo("OK");
            assertThat(meters.get("rag_model_fallback_total").tag("to_model", "glm-5.4").counter().count()).isEqualTo(1);
            assertThat(meters.get("rag_model_tokens_total").tags("model", "glm-5.4", "kind", "prompt").counter().count()).isEqualTo(13);

            // Use loopback to verify the same opt-in body extension selected for Bailian by the gateway.
            var invocation = new ModelBackend.Invocation(FAST, "qwen-fast", MESSAGES, 0, 120, true,
                    Map.of("enable_thinking", false), 5000);
            assertThat(backend.invoke(invocation, null, cancel).text()).isEqualTo("OK");
            var chunks = new ArrayList<String>();
            var streamed = backend.invoke(invocation, chunks::add, cancel);
            assertThat(streamed.text()).isEqualTo("离线测试");
            assertThat(streamed.promptTokens()).isEqualTo(11);
            assertThat(streamed.completionTokens()).isEqualTo(4);
            assertThat(chunks).containsExactly("离线", "测试");
            assertThat(received).hasSize(4);
            var requests = List.copyOf(received);
            assertThat(requests).extracting(node -> node.path("model").asText())
                    .containsExactly("qwen-premium", "glm-5.4", "qwen-fast", "qwen-fast");
            assertThat(requests).allSatisfy(data -> {
                assertThat(data.path("temperature").asDouble(-1)).isZero();
                assertThat(data.path("max_tokens").asInt()).isEqualTo(120);
                assertThat(data.path("response_format").path("type").asText()).isEqualTo("json_object");
            });
            assertThat(requests.get(0).has("enable_thinking")).isFalse();
            assertThat(requests.get(1).has("enable_thinking")).isFalse();
            assertThat(requests.get(2).path("enable_thinking").isBoolean()).isTrue();
            assertThat(requests.get(3).path("enable_thinking").booleanValue()).isFalse();
            assertThat(requests.get(3).path("stream_options").path("include_usage").asBoolean()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitNativeEndpointUsesDashScopeOptionsAndNativeUsageFields() throws Exception {
        String path = "/api/v1/services/aigc/text-generation/generation";
        var received = new ConcurrentLinkedQueue<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try (exchange) {
                received.add(ProviderHttp.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                respond(exchange, 200, "application/json", """
                        {"request_id":"stub","output":{"choices":[
                          {"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]},
                          "usage":{"input_tokens":8,"output_tokens":2,"total_tokens":10}}
                        """);
            }
        });
        server.start();
        try {
            var config = properties(RagMode.LIVE);
            when(config.llm()).thenReturn(new RagProperties.Llm("stub-key",
                    "http://127.0.0.1:" + server.getAddress().getPort() + path,
                    new RagProperties.LlmModels("qwen-fast", "glm-5.4", "qwen-premium")));
            var backend = new SpringAiModelBackend(config.llm());
            var result = backend.invoke(new ModelBackend.Invocation(FAST, "qwen-fast", MESSAGES, 0, 120, true,
                    Map.of("enable_thinking", false), 5000), null, new CancellationToken());
            assertThat(result).isEqualTo(new ModelBackend.Result("OK", 8, 2, "stop", null));
            var body = received.remove();
            assertThat(body.path("model").asText()).isEqualTo("qwen-fast");
            assertThat(body.path("parameters").path("enable_thinking").isBoolean()).isTrue();
            assertThat(body.path("parameters").path("enable_thinking").booleanValue()).isFalse();
            assertThat(body.path("parameters").path("temperature").asDouble(-1)).isZero();
            assertThat(body.path("parameters").path("max_tokens").asInt()).isEqualTo(120);
            assertThat(body.path("parameters").path("response_format").path("type").asText()).isEqualTo("json_object");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractsFinishReasonAndReasoningTokensWithoutRecordingReasoningText() throws Exception {
        var received = new ConcurrentLinkedQueue<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                received.add(ProviderHttp.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                respond(exchange, 200, "application/json", """
                        {"id":"stub","object":"chat.completion","created":1,"model":"deepseek-v4.1-flash-1214",
                        "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"ok\\":true}","reasoning_content":"SECRET_THOUGHT_NEVER_RECORD"},"finish_reason":"length"}],
                        "usage":{"prompt_tokens":20,"completion_tokens":500,"total_tokens":520,"completion_tokens_details":{"reasoning_tokens":420}}}
                        """);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var config = properties(RagMode.LIVE, url);
            var backend = new SpringAiModelBackend(config.llm());
            var result = backend.invoke(new ModelBackend.Invocation(BALANCED, "deepseek-v4.1-flash-1214", MESSAGES, 0, 500, true,
                    Map.of("enable_thinking", false), 5000), null, new CancellationToken());
            assertThat(result.text()).isEqualTo("{\"ok\":true}").doesNotContain("SECRET_THOUGHT_NEVER_RECORD");
            assertThat(result.finishReason()).isEqualToIgnoringCase("length");
            assertThat(result.reasoningTokens()).isEqualTo(420L);
            assertThat(result.completionTokens()).isEqualTo(500L);
            var reqBody = received.remove();
            assertThat(reqBody.path("enable_thinking").isBoolean()).isTrue();
            assertThat(reqBody.path("enable_thinking").booleanValue()).isFalse();
            assertThat(reqBody.has("stop")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] encoded = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, encoded.length);
        exchange.getResponseBody().write(encoded);
    }
}
