package com.ragworkbench.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.WebMvcSseServerTransportProvider;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import org.springframework.ai.mcp.server.autoconfigure.McpServerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "enabled", havingValue = "true", matchIfMissing = true)
class McpConfiguration {
    @Bean
    McpWireFormat mcpWireFormat(ObjectMapper mapper) {
        return new McpWireFormat(mapper);
    }

    @Bean
    List<SyncToolSpecification> ragMcpSyncTools(RagMcpToolset toolset) {
        return toolset.tools();
    }

    @Bean
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "stdio", havingValue = "true")
    McpServerTransportProvider mcpStdioServerTransportProvider(McpWireFormat wire, RagMcpToolset tools) {
        return new RagStdioTransportProvider(wire.mapper(), System.in, McpStdioStreams.protocolOut(), tools);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnExpression("${spring.ai.mcp.server.enabled:true} && !${spring.ai.mcp.server.stdio:false}")
    static class LegacySse {
        @Bean
        WebMvcSseServerTransportProvider webMvcSseServerTransportProvider(McpWireFormat wire, McpServerProperties properties) {
            return new WebMvcSseServerTransportProvider(wire.mapper(), properties.getBaseUrl(),
                    properties.getSseMessageEndpoint(), properties.getSseEndpoint());
        }

        @Bean
        RouterFunction<ServerResponse> mvcMcpRouterFunction(WebMvcSseServerTransportProvider transport) {
            return transport.getRouterFunction();
        }
    }
}
