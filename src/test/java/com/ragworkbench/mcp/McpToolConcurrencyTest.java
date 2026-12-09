package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.storage.repo.Repository;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.server.autoconfigure.McpServerProperties;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpToolConcurrencyTest {
    @Test
    void sharesConcurrencyLimitBetweenStreamableHttpAndSdkTools() throws Exception {
        var json = new ObjectMapper();
        var repository = mock(Repository.class);
        var limits = new McpHttpProperties(4096, 3, 1, 10_000);
        var deadlines = new McpRequestDeadline(limits);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sdkEntered = new CountDownLatch(1);
        var sdkRelease = new CountDownLatch(1);
        try {
            when(repository.documents()).thenAnswer(call -> {
                entered.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                return List.of();
            }).thenAnswer(call -> {
                sdkEntered.countDown();
                assertThat(sdkRelease.await(5, TimeUnit.SECONDS)).isTrue();
                return List.of();
            }).thenReturn(List.of());
            var toolset = new RagMcpToolset(json, null, null, repository, deadlines, limits);
            var controller = new McpStreamableHttpController(new McpWireFormat(json), toolset,
                    new McpServerProperties(), limits, deadlines);
            var sdk = toolset.tools().stream().filter(tool -> tool.tool().name().equals("list_documents"))
                    .findFirst().orElseThrow().call();
            var initialized = controller.post(request("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize"}
                    """), null, null);
            String session = initialized.getHeaders().getFirst("Mcp-Session-Id");
            assertThat(session).isNotNull();
            controller.post(request("""
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    """), session, null);
            String toolCall = """
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_documents"}}
                    """;

            var httpCall = CompletableFuture.supplyAsync(() -> {
                try {
                    return controller.post(request(toolCall), session, null);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var busySdk = CompletableFuture.supplyAsync(() -> sdk.apply(null, Map.of())).get(2, TimeUnit.SECONDS);
            assertThat(busySdk.isError()).isTrue();
            var content = (TextContent) busySdk.content().getFirst();
            assertThat(json.readTree(content.text()).at("/error/code").asText()).isEqualTo("RATE_LIMIT_EXCEEDED");
            release.countDown();
            var first = httpCall.get(2, TimeUnit.SECONDS);
            assertThat(first.getStatusCode().value()).isEqualTo(200);
            assertThat(json.readTree(first.getBody()).at("/result/isError").asBoolean()).isFalse();

            var sdkCall = CompletableFuture.supplyAsync(() -> sdk.apply(null, Map.of()));
            assertThat(sdkEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var busyHttp = controller.post(request(toolCall), session, null);
            assertThat(busyHttp.getStatusCode().value()).isEqualTo(429);
            assertThat(busyHttp.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            sdkRelease.countDown();
            assertThat(sdkCall.get(2, TimeUnit.SECONDS).isError()).isNotEqualTo(true);

            var recovered = controller.post(request(toolCall), session, null);
            assertThat(recovered.getStatusCode().value()).isEqualTo(200);
            assertThat(json.readTree(recovered.getBody()).at("/result/isError").asBoolean()).isFalse();
            assertThat(sdk.apply(null, Map.of()).isError()).isNotEqualTo(true);
        } finally {
            release.countDown();
            sdkRelease.countDown();
            deadlines.shutDown();
        }
    }

    private static MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
