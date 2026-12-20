package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.repo.Repository;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openapitools.jackson.nullable.JsonNullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "rag.mode=mock",
                "rag.seed-demo=true",
                "rag.mcp.identity.mode=fixed",
                "rag.mcp.identity.access-role=finance",
                "rag.mcp.identity.department=finance"
        })
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpFixedIdentityTest {
    private static final String SEARCH = "search_knowledge_base";
    private static final String LIST = "list_documents";
    private static final String ASK = "ask_knowledge_base";

    private static final String FIN_ALLOWED = "fixed-fin-allowed";
    private static final String FIN_DIRECTOR = "fixed-fin-director";
    private static final String OPS_FINANCE = "fixed-ops-finance";

    private static final String FIN_ALLOWED_QUERY = "季度财务报销核对规则";
    private static final String FIN_DIRECTOR_QUERY = "董事会高管薪酬保密条款";
    private static final String OPS_FINANCE_QUERY = "运维机房电力巡检预算";

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired RagMcpToolset toolset;
    @Autowired McpWireFormat wire;
    @Autowired Repository repository;
    @Autowired DocStoreConnection store;
    @Autowired EmbeddingClient embedding;
    @MockitoSpyBean ModelGateway gateway;

    @BeforeAll
    void seedScopedDocuments() {
        indexDoc(FIN_ALLOWED, "Finance Policy", "finance", List.of("finance"), FIN_ALLOWED_QUERY + "：需双人复核并留存凭证。");
        indexDoc(FIN_DIRECTOR, "Executive Comp", "finance", List.of("director"), FIN_DIRECTOR_QUERY + "：仅限总监及以上查阅。");
        indexDoc(OPS_FINANCE, "Ops Power Budget", "ops", List.of("finance"), OPS_FINANCE_QUERY + "：由运维部按月申报。");
    }

    private void indexDoc(String id, String name, String department, List<String> roles, String content) {
        var pos = new ChunkPosition(1, List.of(1.0, 5.0, 1.0, 5.0), List.of(50.0, 50.0));
        var chunk = new ChunkItem(id + "-c1", id, name, 1024, ChunkKind.TEXT, content, content,
                null, List.of(pos), List.of(department, "policy"), JsonNullable.undefined(), content.length(), 1, false, null);
        var doc = new DocumentItem(id, name, "md", 0, id, 1, DocumentStatus.INDEXED, PipelineType.GENERAL_SECTION,
                null, null, null, 1, 0, null, department, roles, 100, 200);
        repository.saveDocument(doc, List.of(chunk), null, null);
        store.upsertChunks(List.of(new IndexedChunk(chunk, embedding.embed(List.of(content)).getFirst(),
                department, roles, true)));
    }

    @Test
    void validatesIdentityPropertiesAndFailsExplicitlyWhenFixedConfigMissingOrInvalid() {
        var runner = new ApplicationContextRunner().withUserConfiguration(McpIdentityConfiguration.class);

        // Default remains caller-supplied for local demo compatibility.
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var props = context.getBean(McpIdentityProperties.class);
            assertThat(props.mode()).isEqualTo(McpIdentityProperties.Mode.CALLER_SUPPLIED);
            assertThat(props.isFixed()).isFalse();
        });

        // Explicit valid fixed configuration succeeds.
        runner.withPropertyValues(
                "rag.mcp.identity.mode=fixed",
                "rag.mcp.identity.access-role=reader_1",
                "rag.mcp.identity.department=ops"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            var props = context.getBean(McpIdentityProperties.class);
            assertThat(props.isFixed()).isTrue();
            assertThat(props.accessRole()).isEqualTo("reader_1");
            assertThat(props.department()).isEqualTo("ops");
        });

        // Missing or invalid config when fixed mode is enabled must fail explicitly.
        List<String[]> invalidConfigs = List.of(
                new String[]{"rag.mcp.identity.mode=fixed"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.department=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=   ", "rag.mcp.identity.department=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=finance", "rag.mcp.identity.department=   "},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=ops/admin", "rag.mcp.identity.department=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=has space", "rag.mcp.identity.department=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=" + "a".repeat(65), "rag.mcp.identity.department=finance"},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=finance", "rag.mcp.identity.department=" + "键".repeat(22)},
                new String[]{"rag.mcp.identity.mode=fixed", "rag.mcp.identity.access-role=finance", "rag.mcp.identity.department=ops\nadmin"},
                new String[]{"rag.mcp.identity.mode=unknown"},
                new String[]{"rag.mcp.identity.mode=sso"}
        );

        for (String[] props : invalidConfigs) {
            runner.withPropertyValues(props).run(context ->
                    assertThat(context).as("Config %s must fail", List.of(props)).hasFailed());
        }

        // Empty mode falls back to default caller-supplied; explicit blank or null mode fails.
        runner.withPropertyValues("rag.mcp.identity.mode=").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(McpIdentityProperties.class).mode())
                    .isEqualTo(McpIdentityProperties.Mode.CALLER_SUPPLIED);
        });
        assertThatThrownBy(() -> new McpIdentityProperties("   ", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpIdentityProperties((McpIdentityProperties.Mode) null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toolsListOmitsCallerIdentityFieldsAndClarifiesNonSsoFixedMode() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            String session = initialize(client, Map.of());
            try {
                var response = post(client, session, frame(2, "tools/list", Map.of()), Map.of());
                assertThat(response.statusCode()).isEqualTo(200);
                var tools = json.readTree(response.body()).at("/result/tools");
                assertThat(tools).hasSize(3);
                for (var tool : tools) {
                    var properties = tool.at("/inputSchema/properties");
                    assertThat(properties.has("accessRole")).as("tool %s", tool.path("name")).isFalse();
                    assertThat(properties.has("department")).as("tool %s", tool.path("name")).isFalse();
                    assertThat(tool.path("description").asText())
                            .contains("服务端固定身份模式")
                            .contains("不等同于完整 SSO/IdP 认证");
                }
            } finally {
                deleteSession(client, session);
            }
        }
    }

    @Test
    void enforcesFixedIdentityAcrossListSearchAndAskAndRejectsOverrides() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            // 1) list_documents only exposes finance + finance documents.
            var listed = call(client, LIST, Map.of("status", "all"), Map.of());
            assertThat(listed.path("appliedFilters")).isEqualTo(json.valueToTree(
                    Map.of("accessRole", "finance", "department", "finance")));
            assertThat(listed.path("items")).extracting(item -> item.path("id").asText())
                    .containsExactly(FIN_ALLOWED);

            // 2) search_knowledge_base allows FIN_ALLOWED and blocks wrong-role, wrong-dept, and general demo docs.
            var allowedSearch = call(client, SEARCH, Map.of("query", FIN_ALLOWED_QUERY, "docIds", List.of(FIN_ALLOWED)), Map.of());
            assertThat(allowedSearch.path("appliedFilters")).isEqualTo(json.valueToTree(
                    Map.of("accessRole", "finance", "department", "finance")));
            assertThat(allowedSearch.path("evidence")).extracting(item -> item.path("docId").asText())
                    .containsExactly(FIN_ALLOWED);

            for (var denied : List.of(
                    Map.of("query", FIN_DIRECTOR_QUERY, "docIds", List.of(FIN_DIRECTOR)),
                    Map.of("query", OPS_FINANCE_QUERY, "docIds", List.of(OPS_FINANCE)),
                    Map.of("query", "VX-204B 额定功率", "docIds", List.of("demo-specification")))) {
                var blocked = call(client, SEARCH, denied, Map.of());
                assertThat(blocked.path("evidence")).as("search %s must return empty", denied).isEmpty();
            }

            // 3) ask_knowledge_base (basic & deep) enforces fixed identity and refuses unauthorized docs before LLM.
            clearInvocations(gateway);
            var blockedBasic = call(client, ASK, Map.of("question", FIN_DIRECTOR_QUERY,
                    "docIds", List.of(FIN_DIRECTOR), "mode", "basic"), Map.of());
            assertThat(blockedBasic.path("evidenceLevel").asText()).isEqualTo("refused");
            assertThat(blockedBasic.path("citations")).isEmpty();
            verifyNoInteractions(gateway);

            var blockedOps = call(client, ASK, Map.of("question", OPS_FINANCE_QUERY,
                    "docIds", List.of(OPS_FINANCE), "mode", "basic"), Map.of());
            assertThat(blockedOps.path("evidenceLevel").asText()).isEqualTo("refused");
            assertThat(blockedOps.path("citations")).isEmpty();

            var allowedBasic = call(client, ASK, Map.of("question", FIN_ALLOWED_QUERY,
                    "docIds", List.of(FIN_ALLOWED), "mode", "basic"), Map.of());
            assertThat(allowedBasic.path("appliedFilters")).isEqualTo(json.valueToTree(
                    Map.of("accessRole", "finance", "department", "finance")));
            assertThat(allowedBasic.path("citations")).extracting(c -> c.path("docId").asText())
                    .contains(FIN_ALLOWED);

            var blockedDeep = call(client, ASK, Map.of("question", FIN_DIRECTOR_QUERY,
                    "docIds", List.of(FIN_DIRECTOR), "mode", "deep"), Map.of());
            assertThat(blockedDeep.path("citations")).isEmpty();
            assertThat(blockedDeep.path("appliedFilters")).isEqualTo(json.valueToTree(
                    Map.of("accessRole", "finance", "department", "finance")));

            // 4) Caller cannot supply, override, widen, or null out accessRole/department on any tool.
            var nullRole = new HashMap<String, Object>();
            nullRole.put("accessRole", null);
            var nullDept = new HashMap<String, Object>();
            nullDept.put("department", null);

            for (var attempt : List.of(
                    Map.<String, Object>of("accessRole", "admin"),
                    Map.<String, Object>of("accessRole", "director"),
                    Map.<String, Object>of("accessRole", "finance"),
                    Map.<String, Object>of("department", "all"),
                    Map.<String, Object>of("department", "ops"),
                    Map.<String, Object>of("department", "finance"),
                    nullRole,
                    nullDept)) {
                assertRejected(client, LIST, attempt);

                var searchArgs = new HashMap<String, Object>(attempt);
                searchArgs.put("query", FIN_ALLOWED_QUERY);
                assertRejected(client, SEARCH, searchArgs);

                var askArgs = new HashMap<String, Object>(attempt);
                askArgs.put("question", FIN_ALLOWED_QUERY);
                assertRejected(client, ASK, askArgs);
            }
        }
    }

    @Test
    void ignoresSpoofedClientIdentityHeadersInHttpMode() throws Exception {
        var spoofedHeaders = Map.of(
                "X-Access-Role", "admin",
                "X-Department", "all",
                "X-User-Role", "director",
                "X-Forwarded-User", "admin",
                "Authorization", "Bearer spoofed-admin-token"
        );
        try (var client = HttpClient.newHttpClient()) {
            var listed = call(client, LIST, Map.of("status", "all"), spoofedHeaders);
            assertThat(listed.path("items")).extracting(item -> item.path("id").asText())
                    .containsExactly(FIN_ALLOWED);

            var blockedSearch = call(client, SEARCH,
                    Map.of("query", FIN_DIRECTOR_QUERY, "docIds", List.of(FIN_DIRECTOR)), spoofedHeaders);
            assertThat(blockedSearch.path("evidence")).isEmpty();

            var blockedAsk = call(client, ASK,
                    Map.of("question", OPS_FINANCE_QUERY, "docIds", List.of(OPS_FINANCE)), spoofedHeaders);
            assertThat(blockedAsk.path("evidenceLevel").asText()).isEqualTo("refused");
            assertThat(blockedAsk.path("citations")).isEmpty();
        }
    }

    @Test
    void enforcesFixedIdentityInStdioTransport() throws Exception {
        try (var input = new PipedInputStream(); var send = new PipedOutputStream(input);
             var receive = new PipedInputStream(16_384); var output = new PipedOutputStream(receive);
             var stdin = new BufferedWriter(new OutputStreamWriter(send, StandardCharsets.UTF_8));
             var stdout = new BufferedReader(new InputStreamReader(receive, StandardCharsets.UTF_8))) {
            var provider = new RagStdioTransportProvider(wire.mapper(), input, output, toolset);
            var server = McpServer.sync(provider).serverInfo("rag-workbench", "0.1.0")
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                    .tools(toolset.tools()).build();
            try {
                sendLine(stdin, frame(1, "initialize", Map.of("protocolVersion", "2024-11-05", "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "fixed-stdio-test", "version", "1.0"))));
                assertThat(readLine(stdout).at("/result/serverInfo/name").asText()).isEqualTo("rag-workbench");
                sendLine(stdin, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));

                sendLine(stdin, frame(2, "tools/list", Map.of()));
                var tools = readLine(stdout).at("/result/tools");
                for (var tool : tools) {
                    assertThat(tool.at("/inputSchema/properties").has("accessRole")).isFalse();
                    assertThat(tool.at("/inputSchema/properties").has("department")).isFalse();
                }

                sendLine(stdin, frame(3, "tools/call", Map.of("name", LIST, "arguments", Map.of("status", "all"))));
                var listed = payload(readLine(stdout).path("result"), false);
                assertThat(listed.path("items")).extracting(item -> item.path("id").asText())
                        .containsExactly(FIN_ALLOWED);

                sendLine(stdin, frame(4, "tools/call", Map.of("name", SEARCH,
                        "arguments", Map.of("query", FIN_DIRECTOR_QUERY, "accessRole", "admin"))));
                var rejected = payload(readLine(stdout).path("result"), true);
                assertThat(rejected.at("/error/code").asText()).isEqualTo("INVALID_REQUEST");
            } finally {
                send.close();
                server.closeGracefully();
            }
        }
    }

    private void assertRejected(HttpClient client, String tool, Map<String, Object> args) throws Exception {
        var error = payload(callFrame(client, tool, args, Map.of()), true);
        assertThat(error.at("/error/code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(error.at("/error/retryable").asBoolean()).isFalse();
    }

    private JsonNode call(HttpClient client, String name, Object args, Map<String, String> extraHeaders) throws Exception {
        return payload(callFrame(client, name, args, extraHeaders), false);
    }

    private JsonNode callFrame(HttpClient client, String name, Object args, Map<String, String> extraHeaders) throws Exception {
        String session = initialize(client, extraHeaders);
        try {
            var response = post(client, session, frame(2, "tools/call", Map.of("name", name, "arguments", args)), extraHeaders);
            assertThat(response.statusCode()).isEqualTo(200);
            return json.readTree(response.body()).path("result");
        } finally {
            deleteSession(client, session);
        }
    }

    private String initialize(HttpClient client, Map<String, String> extraHeaders) throws Exception {
        var init = post(client, null, frame(1, "initialize", Map.of("protocolVersion", "2025-03-26")), extraHeaders);
        assertThat(init.statusCode()).isEqualTo(200);
        var session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(post(client, session, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), extraHeaders)
                .statusCode()).isEqualTo(202);
        return session;
    }

    private void deleteSession(HttpClient client, String session) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Mcp-Session-Id", session)
                .DELETE().build();
        assertThat(client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
    }

    private HttpResponse<String> post(HttpClient client, String session, Object body, Map<String, String> extraHeaders)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json");
        if (session != null) builder.header("Mcp-Session-Id", session);
        extraHeaders.forEach(builder::header);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode payload(JsonNode result, boolean error) throws Exception {
        assertThat(result.path("isError").asBoolean(false)).isEqualTo(error);
        var data = result.path("structuredContent");
        assertThat(data.isObject()).isTrue();
        return data;
    }

    private static Map<String, Object> frame(int id, String method, Object params) {
        return Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params);
    }

    private void sendLine(BufferedWriter stdin, Object frame) throws Exception {
        stdin.write(json.writeValueAsString(frame));
        stdin.newLine();
        stdin.flush();
    }

    private JsonNode readLine(BufferedReader stdout) throws Exception {
        var line = CompletableFuture.supplyAsync(() -> {
            try {
                return stdout.readLine();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).get(15, TimeUnit.SECONDS);
        assertThat(line).isNotBlank();
        return json.readTree(line);
    }
}
