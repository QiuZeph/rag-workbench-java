package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.RagWorkbenchApplication;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.provider.GatewayRequest;
import com.ragworkbench.provider.LlmCompletionRequest.Tier;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.repo.Repository;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openapitools.jackson.nullable.JsonNullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"rag.mode=mock", "rag.seed-demo=true", "rag.mcp.http.max-body-bytes=4096",
                "rag.mcp.http.max-batch-size=3", "rag.mcp.http.max-concurrent-calls=1",
                "rag.mcp.http.request-timeout-ms=2500", "spring.ai.mcp.server.sse-endpoint=/events",
                "spring.ai.mcp.server.sse-message-endpoint=/events/message"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpServerDualModeTest {
    private static final String SEARCH = "search_knowledge_base";
    private static final String LIST = "list_documents";
    private static final String ASK = "ask_knowledge_base";
    private static final String PRIVATE = "mcp-restricted";
    private static final String QUESTION = "VX-204B 的功率和检查周期？";
    private static final String PRIVATE_QUESTION = "季度应急储备金申请流程";
    private static final String IMAGE = "/api/assets/mcp-restricted/panel.png";

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired RagMcpToolset toolset;
    @Autowired McpWireFormat wire;
    @Autowired DocStoreConnection store;
    @Autowired EmbeddingClient embedding;
    @MockitoSpyBean Repository repository;
    @MockitoSpyBean ModelGateway gateway;

    @BeforeAll
    void addDocuments() {
        var a = new ChunkPosition(1, List.of(1.0, 5.0, 1.0, 5.0), List.of(50.0, 50.0));
        var b = new ChunkPosition(3, List.of(1.0, 5.0, 1.0, 5.0), List.of(50.0, 50.0));
        String content = PRIVATE_QUESTION + "：由财务专员填写审批单并提交复核。";
        var chunk = new ChunkItem("mcp-private-image", PRIVATE, "Reserve fund", 1024, ChunkKind.IMAGE,
                content, content, null, List.of(b, a, b), List.of("财务", "申请"), JsonNullable.of(IMAGE),
                content.length(), 1, false, null);
        var indexed = document(PRIVATE, "Reserve fund", DocumentStatus.INDEXED, PipelineType.SCAN_OCR, 2);
        repository.saveDocument(indexed, List.of(chunk), null, null);
        store.upsertChunks(List.of(new IndexedChunk(chunk, embedding.embed(List.of(content)).getFirst(),
                indexed.department(), indexed.accessRoles(), true)));
        repository.insertDocument(document("mcp-archived", "Reserve fund v1", DocumentStatus.ARCHIVED, PipelineType.SCAN_OCR, 1));
        repository.insertDocument(document("mcp-uploaded", "Draft reserve", DocumentStatus.UPLOADED, PipelineType.GENERAL_SECTION, 1));
    }

    private static DocumentItem document(String id, String name, DocumentStatus status, PipelineType pipeline, int version) {
        return new DocumentItem(id, name, "md", 0, id, version, status, pipeline, null, null, null,
                status == DocumentStatus.INDEXED ? 1 : 0, 0, null, "finance", List.of("finance"), 10, 20);
    }

    @Test
    void streamableHttpRegistersOnlyStrictReadOnlyTools() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var init = post(client, null, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                    "params", Map.of("protocolVersion", "2025-03-26")));
            assertThat(init.statusCode()).isEqualTo(200);
            var session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
            try {
                assertThat(json.readTree(init.body()).at("/result/protocolVersion").asText()).isEqualTo("2025-03-26");
                finishInitialization(client, session);
                var response = post(client, session, frame(2, "tools/list", Map.of()));
                assertThat(response.statusCode()).isEqualTo(200);
                assertTools(json.readTree(response.body()).at("/result/tools"));
            } finally {
                assertThat(send(client, session, "DELETE", null, null).statusCode()).isEqualTo(204);
            }
        }
    }

    @Test
    void streamableHttpNegotiatesBatchesNotificationsErrorsAndSessionLifecycle() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var initialized = post(client, null, frame(1, "initialize", Map.of("protocolVersion", "2024-11-05")));
            var session = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow();
            assertThat(session).matches("[0-9a-f-]{36}");
            assertThat(json.readTree(initialized.body()).path("result")).isEqualTo(json.valueToTree(Map.of(
                    "protocolVersion", "2024-11-05", "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", "rag-workbench", "version", "0.1.0"))));
            var notification = Map.of("jsonrpc", "2.0", "method", "notifications/initialized");
            assertThat(post(client, session, frame(1, "ping", Map.of())).statusCode()).isEqualTo(200);
            for (var toolRequest : List.of(frame(2, "tools/list", Map.of()), frame(3, "tools/call", Map.of("name", LIST)))) {
                var premature = post(client, session, toolRequest);
                assertThat(premature.statusCode()).isEqualTo(400);
                assertThat(json.readTree(premature.body()).at("/error/message").asText()).isEqualTo("Session not initialized");
                assertThat(post(client, null, toolRequest).statusCode()).isEqualTo(400);
            }
            var initFrame = frame(4, "initialize", Map.of());
            assertThat(post(client, session, initFrame).statusCode()).isEqualTo(400);
            assertThat(post(client, session, List.of(initFrame)).statusCode()).isEqualTo(400);
            assertThat(post(client, "unknown", initFrame).statusCode()).isEqualTo(404);
            assertThat(post(client, null, notification).statusCode()).isEqualTo(400);
            assertThat(json.readTree(post(client, null, List.of()).body()).at("/error/code").asInt()).isEqualTo(-32600);
            assertThat(post(client, session, notification).statusCode()).isEqualTo(202);
            assertThat(post(client, session, List.of(notification)).statusCode()).isEqualTo(202);
            var batch = post(client, session, List.of(notification, frame(2, "ping", Map.of()), frame(3, "missing", Map.of())));
            assertThat(batch.statusCode()).isEqualTo(200);
            assertThat(json.readTree(batch.body()).at("/0/result")).isEqualTo(json.createObjectNode());
            assertThat(json.readTree(batch.body()).at("/1/error/code").asInt()).isEqualTo(-32601);
            var bad = send(client, session, "POST", "{", null);
            assertThat(bad.statusCode()).isEqualTo(400);
            assertThat(json.readTree(bad.body()).at("/error/code").asInt()).isEqualTo(-32700);
            var envelope = post(client, session, Map.of("id", 1, "method", "ping"));
            assertThat(envelope.statusCode()).isEqualTo(400);
            assertThat(json.readTree(envelope.body()).at("/error/code").asInt()).isEqualTo(-32600);

            var events = send(client, session, "POST", json.writeValueAsString(frame(4, "ping", Map.of())),
                    "text/event-stream");
            assertThat(events.statusCode()).isEqualTo(200);
            assertThat(events.headers().firstValue("Content-Type")).hasValueSatisfying(
                    value -> assertThat(value).startsWith("text/event-stream").containsIgnoringCase("utf-8"));
            assertThat(events.headers().firstValue("X-Accel-Buffering")).contains("no");
            assertThat(events.body()).startsWith("event: message\ndata: ").endsWith("\n\n");
            String frame = events.body().substring("event: message\ndata: ".length()).strip();
            assertThat(json.readTree(frame)).isEqualTo(json.valueToTree(Map.of("jsonrpc", "2.0", "id", 4, "result", Map.of())));
            var mixed = send(client, session, "POST", json.writeValueAsString(frame(5, "ping", Map.of())),
                    "text/event-stream, application/json");
            assertThat(mixed.headers().firstValue("Content-Type")).contains("application/json");
            var get = send(client, session, "GET", null, null);
            assertThat(get.statusCode()).isEqualTo(405);
            assertThat(get.headers().firstValue("Allow")).contains("POST, DELETE");
            assertThat(send(client, null, "DELETE", null, null).statusCode()).isEqualTo(404);
            assertThat(send(client, session, "DELETE", null, null).statusCode()).isEqualTo(204);
            assertThat(post(client, session, frame(7, "ping", Map.of())).statusCode()).isEqualTo(404);
            assertThat(post(client, null, frame(7, "ping", Map.of())).statusCode()).isEqualTo(400);
            assertThat(send(client, session, "DELETE", null, null).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void protectsDefaultAndConfiguredHttpEndpointsWithoutAffectingApi() throws Exception {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            for (String endpoint : List.of("/mcp", "/sse", "/mcp/message", "/events", "/events/message")) {
                var origins = List.of("https://example.test", "http://localhost.example.test",
                        "http://user@localhost", "http://[::1]/extra", "null", "", "not a URI");
                for (String origin : origins) {
                    var request = request(endpoint).header("Origin", origin).DELETE().build();
                    assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode())
                            .as("%s Origin %s", endpoint, origin).isEqualTo(403);
                }
                for (String contentType : List.of("text/plain", "application/x-www-form-urlencoded",
                        "multipart/form-data", "application/json; broken")) {
                    assertThat(client.send(request(endpoint).header("Content-Type", contentType)
                                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(415);
                }
                assertThat(client.send(request(endpoint).POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(415);
            }
            for (String origin : List.of("http://127.0.0.1:12345", "https://LOCALHOST", "http://[::1]:12345")) {
                var request = request("/mcp").header("Origin", origin).header("Content-Type", "application/json; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
                assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
            }
            for (String endpoint : List.of("/api/health", "/actuator/health")) {
                var request = request(endpoint).header("Origin", "https://example.test").GET().build();
                assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            }
        }
    }

    @Test
    void registersTheSecurityFilterOnlyForActiveHttpTransports() {
        var runner = new WebApplicationContextRunner().withUserConfiguration(McpConfiguration.HttpTransports.class);
        for (String property : List.of("spring.ai.mcp.server.enabled=false", "spring.ai.mcp.server.stdio=true")) {
            runner.withPropertyValues(property).run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean("mcpHttpSecurity");
            });
        }
    }

    @Test
    void requiresAnUnambiguousLoopbackHost() throws Exception {
        var filter = new McpHttpSecurityFilter();
        var headers = List.of(List.<String>of(), List.of(""), List.of("example.test"),
                List.of("127.0.0.1.example.test"), List.of("localhost.example.test"), List.of("192.168.1.5"),
                List.of("localhost:"), List.of("localhost:65536"), List.of("::1"),
                List.of("127.0.0.1", "localhost"));
        for (var values : headers) {
            var request = new MockHttpServletRequest("DELETE", "/mcp");
            values.forEach(value -> request.addHeader("Host", value));
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> { throw new AssertionError("Rejected request reached MCP"); });
            assertThat(response.getStatus()).as("Host %s", values).isEqualTo(403);
        }
        for (String host : List.of("127.0.0.1", "LOCALHOST:8080", "[::1]", "[::1]:8080")) {
            var request = new MockHttpServletRequest("DELETE", "/mcp");
            request.addHeader("Host", host);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> response.setStatus(204));
            assertThat(response.getStatus()).as("Host %s", host).isEqualTo(204);
        }
    }

    @Test
    void rejectsOversizedFixedLengthAndChunkedBodiesAndBatches() throws Exception {
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var bytes = " ".repeat(4097).getBytes(StandardCharsets.UTF_8);
            for (var body : List.of(HttpRequest.BodyPublishers.ofByteArray(bytes),
                    HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))) {
                var request = request("/mcp").header("Content-Type", "application/json").POST(body).build();
                assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(413);
            }
            var batch = post(client, null, List.of(Map.of(), Map.of(), Map.of(), Map.of()));
            assertThat(batch.statusCode()).isEqualTo(400);
            assertThat(json.readTree(batch.body()).at("/error/message").asText()).isEqualTo("Batch size limit exceeded");
        }
    }

    @Test
    void sdkSynchronousToolsUseTheSameDeadline() throws Exception {
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            release.await(7, TimeUnit.SECONDS);
            return List.of();
        }).when(repository).documents();
        var specification = toolset.tools().stream().filter(tool -> LIST.equals(tool.tool().name())).findFirst().orElseThrow();
        try {
            var result = CompletableFuture.supplyAsync(() -> specification.call().apply(null, Map.of()))
                    .get(5, TimeUnit.SECONDS);
            assertThat(result.isError()).isTrue();
            var content = (McpSchema.TextContent) result.content().getFirst();
            assertThat(json.readTree(content.text()).at("/error/code").asText()).isEqualTo("REQUEST_TIMEOUT");
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"notification", "delete", "deadline"})
    void boundsConcurrencyAndPropagatesCancellation(String reason) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            String session = initialize(client);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(call -> {
                entered.countDown();
                release.await(7, TimeUnit.SECONDS);
                return List.of();
            }).doCallRealMethod().when(repository).documents();
            var first = client.sendAsync(request("/mcp").header("Content-Type", "application/json")
                            .header("Mcp-Session-Id", session).POST(HttpRequest.BodyPublishers.ofString(
                                    json.writeValueAsString(frame(11, "tools/call", Map.of("name", LIST))))).build(),
                    HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var busy = post(client, session, frame(12, "tools/call", Map.of("name", LIST)));
                assertThat(busy.statusCode()).isEqualTo(429);
                assertThat(busy.headers().firstValue("Retry-After")).contains("1");
                if (reason.equals("notification")) {
                    var cancel = Map.of("jsonrpc", "2.0", "method", "notifications/cancelled",
                            "params", Map.of("requestId", 11));
                    assertThat(post(client, session, cancel).statusCode()).isEqualTo(202);
                } else if (reason.equals("delete")) {
                    assertThat(send(client, session, "DELETE", null, null).statusCode()).isEqualTo(204);
                }
                var response = first.get(5, TimeUnit.SECONDS);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(payload(json.readTree(response.body()).path("result"), true).at("/error/code").asText())
                        .isEqualTo(reason.equals("deadline") ? "REQUEST_TIMEOUT" : "REQUEST_CANCELLED");
                if (!reason.equals("delete")) {
                    assertThat(post(client, session, frame(13, "tools/call", Map.of("name", LIST))).statusCode()).isEqualTo(200);
                }
            } finally {
                release.countDown();
                send(client, session, "DELETE", null, null);
            }
        }
    }

    @Test
    void searchPreservesProvenanceAndIsolatesCacheByAclAndHeading() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var args = Map.of("query", QUESTION, "docIds", List.of("demo-specification"),
                    "headingPath", List.of(" VX-204 ", "intervals"), "topK", 4);
            var first = call(client, SEARCH, args);
            var evidence = first.path("evidence").get(0);
            assertThat(evidence.path("pages")).isEqualTo(json.valueToTree(List.of(1, 2)));
            assertThat(evidence.path("positions")).hasSize(2);
            assertThat(evidence.path("scores").path("final").isNumber()).isTrue();
            assertThat(first.path("cacheHit").asBoolean()).isFalse();
            assertThat(call(client, SEARCH, args).path("cacheHit").asBoolean()).isTrue();
            var bypass = new HashMap<String, Object>(args);
            bypass.put("bypassCache", true);
            assertThat(call(client, SEARCH, bypass).path("cacheHit").asBoolean()).isFalse();
            assertThat(call(client, SEARCH, Map.of("query", QUESTION, "docIds", List.of("demo-specification"),
                    "headingPath", List.of("不存在"))).path("evidence")).isEmpty();

            var allowed = Map.of("query", PRIVATE_QUESTION, "docIds", List.of(PRIVATE), "accessRole", "finance");
            var hit = call(client, SEARCH, allowed).path("evidence").get(0);
            assertThat(hit.path("positions")).hasSize(3);
            assertThat(hit.path("pages")).isEqualTo(json.valueToTree(List.of(1, 3)));
            assertThat(call(client, SEARCH, allowed).path("cacheHit").asBoolean()).isTrue();
            var blocked = call(client, SEARCH, Map.of("query", PRIVATE_QUESTION, "docIds", List.of(PRIVATE), "accessRole", "guest"));
            assertThat(blocked.path("cacheHit").asBoolean()).isFalse();
            assertThat(blocked.path("evidence")).isEmpty();
        }
    }

    @Test
    void inventoryFiltersStatusesPipelineNameAndAccess() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var defaults = call(client, LIST, Map.of());
            assertThat(defaults.at("/appliedFilters/status").asText()).isEqualTo("indexed");
            assertThat(defaults.path("items")).extracting(item -> item.path("status").asText()).containsOnly("indexed");
            var all = call(client, LIST, Map.of("status", "all", "department", " finance ", "accessRole", "finance", "q", " ReSeRvE "));
            assertThat(all.path("appliedFilters")).isEqualTo(json.valueToTree(
                    Map.of("department", "finance", "accessRole", "finance", "q", "reserve")));
            assertThat(all.path("items")).extracting(item -> item.path("id").asText())
                    .containsExactly(PRIVATE, "mcp-archived", "mcp-uploaded");
            assertThat(all.at("/items/0/parser").isNull()).isTrue();
            assertThat(all.at("/items/0/pageCount").isNull()).isTrue();
            assertThat(call(client, LIST, Map.of("status", "archived", "pipelineType", "scan_ocr")).at("/items/0/id").asText())
                    .isEqualTo("mcp-archived");
            assertThat(call(client, LIST, Map.of("status", "uploaded", "pipelineType", "general_section", "q", "  "))
                    .at("/items/0/id").asText()).isEqualTo("mcp-uploaded");
            assertThat(call(client, LIST, Map.of("status", "all", "department", "finance", "accessRole", "guest")).path("items"))
                    .isEmpty();
            assertThat(call(client, LIST, Map.of("department", "finance", "accessRole", "admin")).path("total").asInt()).isEqualTo(1);
        }
    }

    @Test
    void askIsStatelessRefusesBeforeModelsAndReturnsImageCitation() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            clearInvocations(repository, gateway);
            var blocked = call(client, ASK, Map.of("question", PRIVATE_QUESTION, "docIds", List.of(PRIVATE), "accessRole", "guest"));
            assertThat(blocked.path("evidenceLevel").asText()).isEqualTo("refused");
            assertThat(blocked.path("citations")).isEmpty();
            verifyNoInteractions(gateway);

            var allowed = call(client, ASK, Map.of("question", PRIVATE_QUESTION, "docIds", List.of(PRIVATE),
                    "accessRole", "finance", "fastMode", true));
            var citation = allowed.path("citations").get(0);
            assertThat(citation.path("pages")).isEqualTo(json.valueToTree(List.of(1, 3)));
            assertThat(citation.path("imageUrl").asText()).isEqualTo(IMAGE);
            verify(gateway).complete(argThat((GatewayRequest request) -> request.tier() == Tier.FAST), any());
            verify(repository, never()).sessions();
            verify(repository, never()).session(any());
            verify(repository, never()).saveSession(any());
            verify(repository, never()).deleteSession(any());
        }
    }

    @Test
    void validatesArgumentsBeforeDispatchAndSanitizesFailures() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (var invalid : List.of(Map.of(), Map.of("query", "  "), Map.of("query", 22), Map.of("query", "x", "topK", 1.5),
                    Map.of("query", "x", "topK", 51), Map.of("query", "x", "bypassCache", "true"),
                    Map.of("query", "x", "enableHyde", 1), Map.of("query", "x", "docIds", List.of("")),
                    Map.of("query", "x", "docIds", List.of("a".repeat(129))), Map.of("query", "x", "headingPath", List.of(" ")),
                    Map.of("query", "x", "accessRole", "ops/guest"), Map.of("query", "x", "department", "键".repeat(22)),
                    Map.of("query", "x", "extra", true))) {
                assertToolError(client, SEARCH, invalid, "INVALID_REQUEST", "请求参数格式不正确。", false);
            }
            assertToolError(client, ASK, Map.of("question", "x", "sessionId", "secret"),
                    "INVALID_REQUEST", "请求参数格式不正确。", false);
            assertToolError(client, LIST, Map.of("status", "pending"), "INVALID_REQUEST", "请求参数格式不正确。", false);
            assertToolError(client, LIST, List.of(), "INVALID_REQUEST", "请求参数格式不正确。", false);
            assertToolError(client, "missing", Map.of(), "NOT_FOUND", "找不到工具。", false);

            doThrow(new RagException("BUSINESS", "安全的业务错误", HttpStatus.CONFLICT, true, Map.of("token", "hidden")))
                    .when(repository).documents();
            assertToolError(client, LIST, Map.of(), "BUSINESS", "安全的业务错误", true);
            doThrow(new IllegalStateException("secret-from-provider")).when(repository).documents();
            assertToolError(client, LIST, Map.of(), "INTERNAL_ERROR", "服务处理失败。", true);
        }
    }

    @Test
    void pipedStdioUsesTheSdkAndSerializesBothResultForms() throws Exception {
        try (var input = new PipedInputStream(); var send = new PipedOutputStream(input);
             var receive = new PipedInputStream(16_384); var output = new PipedOutputStream(receive);
             var stdin = new BufferedWriter(new OutputStreamWriter(send, StandardCharsets.UTF_8));
             var stdout = new BufferedReader(new InputStreamReader(receive, StandardCharsets.UTF_8))) {
            var provider = new RagStdioTransportProvider(wire.mapper(), input, output, toolset);
            var server = McpServer.sync(provider).serverInfo("rag-workbench", "0.1.0")
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                    .tools(toolset.tools()).build();
            try {
                exerciseStdio(stdin, stdout);
                doThrow(new IllegalStateException("private payload")).when(repository).documents();
                send(stdin, frame(7, "tools/call", Map.of("name", LIST)));
                assertThat(payload(readFrame(stdout).path("result"), true).at("/error/code").asText()).isEqualTo("INTERNAL_ERROR");
                assertThat(stdout.ready()).isFalse();
            } finally {
                send.close();
                server.closeGracefully();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"profile", "environment", "argument", "external-yaml", "profile-group"})
    void stdioProcessStaysAliveWithOpenStdinAndExitsCleanlyOnEof(String mode, @TempDir Path temp) throws Exception {
        var launcher = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new java.util.ArrayList<>(List.of(launcher.toString(), "-cp", launchClasspath(temp).toString(),
                RagWorkbenchApplication.class.getName(), "--rag.mode=mock", "--rag.seed-demo=true"));
        if (mode.equals("profile")) command.add("--spring.profiles.active=mcp-stdio");
        if (mode.equals("argument")) command.add("--spring.ai.mcp.server.stdio=true");
        if (mode.equals("external-yaml")) {
            var config = Files.writeString(temp.resolve("stdio.yml"), """
                    spring:
                      ai:
                        mcp:
                          server:
                            stdio: true
                    """);
            command.add("--spring.config.additional-location=" + config.toUri().toASCIIString());
        }
        if (mode.equals("profile-group")) {
            command.add("--spring.profiles.group.ops=mcp-stdio");
            command.add("--spring.profiles.active=ops");
        }
        var builder = new ProcessBuilder(command);
        builder.environment().remove("RAG_CONSOLE_TARGET");
        builder.environment().remove("RAG_LOG_TARGET");
        builder.environment().remove("SPRING_PROFILES_ACTIVE");
        builder.environment().remove("SPRING_AI_MCP_SERVER_STDIO");
        if (mode.equals("environment")) {
            builder.environment().put("SPRING_AI_MCP_SERVER_STDIO", "true");
            builder.environment().put("RAG_LOG_TARGET", "stderr");
        }
        var process = builder.start();
        var stderr = CompletableFuture.supplyAsync(() -> {
            try (var stream = process.getErrorStream()) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        try (var stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
             var stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            exerciseStdio(stdin, stdout);
            assertThat(process.isAlive()).isTrue();
            stdin.close();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            assertThat(stdout.readLine()).isNull();
            assertThat(stderr.get(5, TimeUnit.SECONDS)).contains("Started RagWorkbenchApplication", "Registered tools: 3")
                    .doesNotContain("Tomcat started");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void exerciseStdio(BufferedWriter stdin, BufferedReader stdout) throws Exception {
        send(stdin, frame(1, "initialize", Map.of("protocolVersion", "2024-11-05", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "offline-test", "version", "1.0"))));
        assertThat(readFrame(stdout).at("/result/serverInfo/name").asText()).isEqualTo("rag-workbench");
        send(stdin, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        send(stdin, frame(2, "ping", Map.of()));
        assertThat(readFrame(stdout).path("id").asInt()).isEqualTo(2);
        send(stdin, frame(3, "tools/list", Map.of()));
        assertTools(readFrame(stdout).at("/result/tools"));
        send(stdin, frame(4, "tools/call", Map.of("name", LIST, "arguments", Map.of("pipelineType", "table_kv"))));
        assertThat(payload(readFrame(stdout).path("result"), false).at("/items/0/id").asText()).isEqualTo("demo-specification");
        send(stdin, frame(5, "tools/call", Map.of("name", ASK, "arguments", Map.of("question", "x", "sessionId", "hidden"))));
        assertThat(payload(readFrame(stdout).path("result"), true).at("/error/code").asText()).isEqualTo("INVALID_REQUEST");
        send(stdin, frame(6, "tools/call", Map.of("name", "missing")));
        assertThat(payload(readFrame(stdout).path("result"), true).at("/error/code").asText()).isEqualTo("NOT_FOUND");
    }

    private void send(BufferedWriter stdin, Object frame) throws Exception {
        stdin.write(json.writeValueAsString(frame));
        stdin.newLine();
        stdin.flush();
    }

    private JsonNode readFrame(BufferedReader stdout) throws Exception {
        var line = CompletableFuture.supplyAsync(() -> {
            try {
                return stdout.readLine();
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }).get(20, TimeUnit.SECONDS);
        assertThat(line).isNotBlank();
        var parsed = json.readTree(line);
        assertThat(parsed.path("jsonrpc").asText()).isEqualTo("2.0");
        return parsed;
    }

    private static Path launchClasspath(Path temp) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, Arrays.stream(cp.split(File.pathSeparator))
                .map(entry -> Path.of(entry).toUri().toASCIIString()).collect(Collectors.joining(" ")));
        Path jar = temp.resolve("test-classpath.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            output.finish();
        }
        return jar;
    }

    private JsonNode call(HttpClient client, String name, Object args) throws Exception {
        return payload(callFrame(client, name, args), false);
    }

    private void assertToolError(HttpClient client, String name, Object args, String code, String message, boolean retryable)
            throws Exception {
        assertThat(payload(callFrame(client, name, args), true)).isEqualTo(json.valueToTree(
                Map.of("error", Map.of("code", code, "message", message, "retryable", retryable))));
    }

    private JsonNode callFrame(HttpClient client, String name, Object args) throws Exception {
        String session = initialize(client);
        try {
            var response = post(client, session, frame(2, "tools/call", Map.of("name", name, "arguments", args)));
            assertThat(response.statusCode()).isEqualTo(200);
            return json.readTree(response.body()).path("result");
        } finally {
            assertThat(send(client, session, "DELETE", null, null).statusCode()).isEqualTo(204);
        }
    }

    private String initialize(HttpClient client) throws Exception {
        var response = post(client, null, frame(1, "initialize", Map.of()));
        assertThat(response.statusCode()).isEqualTo(200);
        var session = response.headers().firstValue("Mcp-Session-Id").orElseThrow();
        finishInitialization(client, session);
        return session;
    }

    private void finishInitialization(HttpClient client, String session) throws Exception {
        assertThat(post(client, session, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                .statusCode()).isEqualTo(202);
    }

    private JsonNode payload(JsonNode result, boolean error) throws Exception {
        assertThat(result.path("isError").asBoolean(false)).isEqualTo(error);
        assertThat(result.path("content")).hasSize(1);
        assertThat(result.at("/content/0/type").asText()).isEqualTo("text");
        var data = result.path("structuredContent");
        assertThat(data.isObject()).isTrue();
        assertThat(data).isEqualTo(json.readTree(result.at("/content/0/text").asText()));
        return data;
    }

    private static Map<String, Object> frame(int id, String method, Object params) {
        return Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params);
    }

    private HttpResponse<String> post(HttpClient client, String session, Object payload) throws Exception {
        return send(client, session, "POST", json.writeValueAsString(payload), null);
    }

    private HttpResponse<String> send(HttpClient client, String session, String method, String payload, String accept) throws Exception {
        var request = request("/mcp").header("Content-Type", "application/json");
        if (session != null) request.header("Mcp-Session-Id", session);
        if (accept != null) request.header("Accept", accept);
        return client.send(request.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(payload)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String endpoint) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + endpoint)).timeout(Duration.ofSeconds(10));
    }

    @Test
    void askKnowledgeBaseExposesStructuredClarificationAndRemainsBackwardCompatible() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            // 1) Normal basic ask: no top-level clarification field (backward compatible)
            var normal = call(client, ASK, Map.of("question", QUESTION, "mode", "basic"));
            assertThat(normal.has("clarification")).isFalse();
            assertThat(normal.path("answer").asText()).isNotBlank();

            // 2) Plan-stage direct clarification in deep mode: structured clarification exposed at top-level & agentic
            doAnswer(inv -> {
                GatewayRequest req = inv.getArgument(0);
                String sys = req.messages().getFirst().content();
                if (sys.contains("深度检索规划器")) {
                    return new com.ragworkbench.provider.ModelBackend.Result("""
                            {"needsClarification":true,"missingSubject":true,
                             "clarificationQuestion":"请问您想查询哪台设备或哪份文档？",
                             "missingParams":["设备型号"],
                             "subQuestions":[],"slots":[]}
                            """, 40, 30, "stop", null);
                }
                return inv.callRealMethod();
            }).when(gateway).completeDetailed(any(), any());
            try {
                var clarified = call(client, ASK, Map.of("question", "这个呢", "mode", "deep"));
                assertThat(clarified.path("clarification").path("required").asBoolean()).isTrue();
                assertThat(clarified.path("clarification").path("partialAnswerProvided").asBoolean()).isFalse();
                assertThat(clarified.path("clarification").path("missingParams").get(0).asText()).isEqualTo("设备型号");
                assertThat(clarified.path("clarification").path("clarificationQuestion").asText()).contains("哪台设备");
                assertThat(clarified.path("agentic").path("clarification")).isEqualTo(clarified.path("clarification"));
                assertThat(clarified.path("citations")).isEmpty();
            } finally {
                org.mockito.Mockito.reset(gateway);
            }
        }
    }

    private void assertTools(JsonNode tools) {
        assertThat(tools).hasSize(3);
        assertThat(tools).extracting(t -> t.path("name").asText()).containsExactlyInAnyOrder(
                "search_knowledge_base", "list_documents", "ask_knowledge_base");
        for (var tool : tools) {
            assertThat(tool.path("annotations")).isEqualTo(json.valueToTree(Map.of(
                    "readOnlyHint", true, "idempotentHint", true, "destructiveHint", false, "openWorldHint", false)));
            assertThat(tool.at("/inputSchema/additionalProperties").isBoolean()).isTrue();
            assertThat(tool.at("/inputSchema/additionalProperties").asBoolean()).isFalse();
        }
    }
}
